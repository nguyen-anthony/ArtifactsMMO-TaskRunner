package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.queue.TaskQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** One durable approval at a time. No automatic task regeneration, buying or escalation. */
class CampaignController(
    private val configs: TypedConfigs,
    private val queue: TaskQueue,
    private val capture: suspend () -> ProgressionSnapshot,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    suspend fun state(): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val reconciled = state.copy(runs = state.runs.map { run ->
            if (run.status == CampaignStatus.COMPLETED || run.status == CampaignStatus.FAILED) run else {
                val task = run.taskId?.let { queue.get(it) }
                if (task?.status?.isTerminal == true || clock() >= run.expiresAtMillis)
                    run.copy(status = CampaignStatus.FAILED, reservedItems = emptyMap(),
                        message = "Linked work ended or approval expired; official progress must be reviewed before a new slice.")
                else run
            }
        })
        if (reconciled != state) configs.putCampaignExecution(reconciled)
        reconciled
    }

    suspend fun approve(request: CampaignStartRequest): CampaignExecutionState = mutex.withLock {
        require(request.acknowledgeExecution) { "Explicit execution acknowledgement is required" }
        require(request.progressUnits in 1..25 && request.maxActions in 1..200) { "Progress must be 1..25 units and action budget 1..200" }
        require(clock() - request.previewCapturedAtMillis in 0..120_000L) { "Review a preview captured in the last two minutes" }
        val previous = configs.campaignExecution()
        require(previous.runs.none { it.status == CampaignStatus.RUNNING || it.status == CampaignStatus.PAUSED }) { "Finish or stop the existing campaign slice first" }
        val config = configs.progression()
        require(config.enabled) { "Enable and review progression previews first" }
        val snapshot = capture()
        val plan = ProgressionPlanner().plan(snapshot, config)
        require(plan.queueCoverageComplete) { "Complete queue coverage is required" }
        val goal = requireNotNull(plan.goals.singleOrNull { it.id == request.goalId }) { "Goal changed; refresh the preview" }
        require(goal.type in setOf("gathering", "crafting") && goal.remaining?.let { it > 0 } == true) { "Only known, incomplete gathering/crafting objectives are supported" }
        require(goal.existingTaskIds.isEmpty()) { "Related work already exists; wait for it" }
        val character = requireNotNull(plan.characters.singleOrNull { it.name == request.character }) { "Unknown character" }
        require(character.enabled && character.name !in config.excludedCharacters) { "Character is disabled or excluded" }
        val target = requireNotNull(goal.target)
        val allowedItems = linkedSetOf<String>()
        val allowedResources = linkedSetOf<String>()
        val items = snapshot.items.associateBy { it.code }
        fun validateItem(code: String, path: Set<String>) {
            require(code !in path && path.size < 12) { "Recipe cycle/depth limit" }
            allowedItems += code
            val item = requireNotNull(items[code]) { "Missing item definition for $code" }
            require(item.conditions.isEmpty()) { "Conditional items require separate contract review" }
            val craft = item.craft
            if (craft != null && craft.items.isNotEmpty()) {
                val skill = requireNotNull(craft.skill)
                require((character.levels[skill] ?: 0) >= (craft.level ?: 1)) { "$skill unlock needed for $code; training is not in this execution slice" }
                require(character.allowedTypes?.contains("craft") != false) { "Character disallows crafting" }
                if (skill in setOf("weaponcrafting", "gearcrafting", "jewelrycrafting"))
                    require(character.name == config.equipmentCrafter) { "Equipment crafts belong to the configured specialist" }
                craft.items.forEach { validateItem(it.code, path + code) }
            } else {
                val sources = snapshot.resources.filter { r -> r.drops.any { it.code == code } &&
                    snapshot.events.none { it.content.code == r.code } && (character.levels[r.skill] ?: 0) >= r.level }
                val owned = (snapshot.availableBank[code] ?: 0) + (character.inventory[code] ?: 0)
                require(sources.isNotEmpty() || owned > 0) { "No ordinary gathering source or owned stock for $code; combat/NPC/GE sourcing is disabled" }
                allowedResources += sources.map { it.code }
            }
        }
        validateItem(target, emptySet())
        if (goal.type == "gathering") {
            val sources = snapshot.resources.filter { r -> r.drops.any { it.code == target } && r.code in allowedResources }
            require(sources.isNotEmpty()) { "No approved ordinary gathering source" }
        }
        val progress = requireNotNull(goal.progress)
        val run = CampaignRun(UUID.randomUUID().toString(), goal.id, snapshot.status.season.number, snapshot.status.version,
            goal.achievementCode, goal.type, target, goal.total, progress, minOf(goal.total, progress + request.progressUnits),
            character.name, request.maxActions, allowedItems, allowedResources, clock(), clock() + 6 * 60 * 60_000L,
            rootYield = (items[target]?.craft?.quantity ?: 1).coerceAtLeast(1))
        // Approval precedes enqueue. A crash here leaves a paused orphan, never an auto-replayed action.
        val saved = CampaignExecutionState(previous.runs.takeLast(19) + run)
        configs.putCampaignExecution(saved)
        val spec = TaskSpec.CampaignRun(run.id)
        val task = requireNotNull(queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.SYSTEM,
            priority = 25, assignedCharacter = character.name, requirements = TaskRequirements(allowedCharacters = setOf(character.name)),
            dedupeKey = "campaign:${run.id}", expiresAtMillis = run.expiresAtMillis))) { "Campaign task already exists; inspect approval before retrying" }
        val linked = saved.copy(runs = saved.runs.map { if (it.id == run.id) it.copy(taskId = task.id) else it })
        configs.putCampaignExecution(linked)
        linked
    }

    suspend fun pause(id: String): CampaignExecutionState = update(id) { it.copy(status = CampaignStatus.PAUSED, message = "Paused; no further campaign actions authorized.") }

    suspend fun resume(id: String): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        // Even with no budget left, resume may reconcile an ambiguous final response.
        // The executor must verify truth before failing; debit still forbids another action.
        require(run.status == CampaignStatus.PAUSED && clock() < run.expiresAtMillis) { "Approval is terminal or expired" }
        val task = run.taskId?.let { queue.get(it) }
        require(task != null && !task.status.isTerminal && task.dedupeKey == "campaign:$id") { "Approval has no live linked task; stop and approve a new slice" }
        save(state, run.copy(status = CampaignStatus.RUNNING, message = "Execution enabled for this bounded slice only."))
    }

    suspend fun stop(id: String): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        val saved = save(state, run.copy(status = CampaignStatus.FAILED, message = "Stopped by user; no manual work changed."))
        run.taskId?.let { taskId -> queue.get(taskId)?.takeIf { owned(it, run) && !it.status.isTerminal }?.let { queue.cancel(taskId, "Campaign slice stopped") } }
        saved
    }

    /** Called at claim AND before each worker step. Manual work never depends on campaign state. */
    suspend fun allowed(task: QueuedTask): Boolean {
        if (task.type != "campaign_run") return true
        return try {
            val spec = TaskSpec.fromJson(task.spec) as? TaskSpec.CampaignRun ?: return false
            mutex.withLock {
                val run = configs.campaignExecution().runs.find { it.id == spec.runId } ?: return@withLock false
                owned(task, run) && (run.status == CampaignStatus.COMPLETED || run.status == CampaignStatus.FAILED ||
                    (run.status == CampaignStatus.RUNNING && configs.progression().enabled))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    suspend fun run(id: String): CampaignRun = mutex.withLock { requireNotNull(configs.campaignExecution().runs.find { it.id == id }) }

    /** Record observed truth after any ambiguous/restarted action, before deciding to retry. */
    suspend fun observe(id: String, progress: Int, signature: String): CampaignRun = mutex.withLock {
        val state = configs.campaignExecution()
        val old = requireNotNull(state.runs.find { it.id == id })
        val unchanged = old.pendingAction && old.lastObservation == signature
        val run = old.copy(lastProgress = progress, lastObservation = signature, pendingAction = false, reservedItems = emptyMap(),
            noProgressObservations = if (unchanged) old.noProgressObservations + 1 else 0)
        save(state, run)
        run
    }

    suspend fun debit(id: String, task: QueuedTask, reserved: Map<String, Int>, rootCraft: Boolean = false): Boolean = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        if (run.status != CampaignStatus.RUNNING || !owned(task, run) || !configs.progression().enabled ||
            run.actionAttempts >= run.maxActions || clock() >= run.expiresAtMillis) return@withLock false
        if (rootCraft && run.rootCraftAttempts >= rootCraftLimit(run)) return@withLock false
        save(state, run.copy(actionAttempts = run.actionAttempts + 1, pendingAction = true, reservedItems = reserved,
            rootCraftAttempts = run.rootCraftAttempts + if (rootCraft) 1 else 0,
            message = "Action attempt ${run.actionAttempts + 1}/${run.maxActions} authorized; results must be reconciled."))
        true
    }

    suspend fun finish(id: String, complete: Boolean, message: String): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        if (run.status == CampaignStatus.FAILED || run.status == CampaignStatus.COMPLETED) state else
            save(state, run.copy(status = if (complete) CampaignStatus.COMPLETED else CampaignStatus.FAILED, message = message, reservedItems = emptyMap()))
    }

    private suspend fun update(id: String, change: (CampaignRun) -> CampaignRun): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        require(run.status == CampaignStatus.RUNNING || run.status == CampaignStatus.PAUSED) { "Campaign approval is terminal" }
        save(state, change(run))
    }
    private suspend fun save(state: CampaignExecutionState, run: CampaignRun): CampaignExecutionState =
        state.copy(runs = state.runs.map { if (it.id == run.id) run else it }).also { configs.putCampaignExecution(it) }

    private fun owned(task: QueuedTask, run: CampaignRun) = task.id == run.taskId && task.source == TaskSource.SYSTEM &&
        task.assignedCharacter == run.character && task.priority == 25 && task.dedupeKey == "campaign:${run.id}" &&
        (TaskSpec.fromJson(task.spec) as? TaskSpec.CampaignRun)?.runId == run.id

    companion object {
        internal fun rootCraftLimit(run: CampaignRun): Int =
            ((run.targetProgress - run.baselineProgress + run.rootYield - 1) / run.rootYield.coerceAtLeast(1)).coerceAtLeast(1)
    }
}
