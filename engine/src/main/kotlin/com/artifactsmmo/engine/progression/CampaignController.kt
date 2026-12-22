package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.queue.TaskQueue
import com.artifactsmmo.client.models.SimpleItem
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
    private val commitmentsChanged: (CampaignRun, Map<String, Int>?) -> Unit = { _, _ -> },
    private val helperCommitmentsChanged: (CampaignRun, CampaignHelper, Map<String, Int>?) -> Unit = { _, _, _ -> },
) {
    private val mutex = Mutex()
    suspend fun state(): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val reconciled = state.copy(runs = state.runs.map { run ->
            if (run.status == CampaignStatus.COMPLETED || run.status == CampaignStatus.FAILED) run else {
                val task = run.taskId?.let { queue.get(it) }
                if ((run.taskId != null && task?.status?.isTerminal != false) || helperEnded(run) || clock() >= run.expiresAtMillis)
                    run.copy(status = CampaignStatus.FAILED, reservedItems = emptyMap(),
                        message = "Linked work ended or approval expired; official progress must be reviewed before a new slice.")
                else run
            }
        })
        if (reconciled != state) configs.putCampaignExecution(reconciled)
        reconciled.runs.filter { it.status != CampaignStatus.RUNNING }.forEach { run ->
            commitmentsChanged(run, null)
            run.helpers.forEach { helperCommitmentsChanged(run, it, null) }
        }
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
        require(request.helpers.isEmpty() || goal.type == "crafting") { "Material helpers are supported for crafting objectives only" }
        val helperTargets = request.helpers.map { it.itemCode }.toSet()
        require(target !in helperTargets && request.trainingRecipeCode !in helperTargets) { "Helpers supply inputs, not the root achievement or training action" }
        val root = items[target]?.campaignRecipe()
        val training = request.trainingRecipeCode?.takeIf { it.isNotBlank() }?.let { code ->
            require(goal.type == "crafting" && root != null) { "Training requires a crafting objective" }
            val current = requireNotNull(character.levels[root.skill]) { "Unknown specialist level" }
            require(root.level > current && root.level - current <= 10) { "Approve only the next bounded unlock (at most ten levels); choose a nearer objective" }
            require(request.maxTrainingCrafts in 1..100 && request.maxTrainingCrafts <= request.maxActions) { "Training craft cap must be 1..100 and within the action budget" }
            val item = requireNotNull(items[code]) { "Unknown training recipe" }
            val recipe = requireNotNull(item.campaignRecipe()) { "Training item has no recipe" }
            require(code != target && recipe.skill == root.skill && recipe.level <= current && recipe.ingredients.isNotEmpty()) { "Choose an unlocked recipe in the objective's crafting skill" }
            require((current until root.level).all { ProgressionPlanner.craftXp(item, it) > 0 }) { "Training recipe stops giving XP before the required unlock" }
            require(character.xp[root.skill]?.let { it >= 0 } == true) { "Official skill XP is required for training" }
            CampaignTraining(code, root.skill, current, root.level, request.maxTrainingCrafts)
        }
        require(training != null || request.maxTrainingCrafts == 0) { "Select a training recipe for the training budget" }
        fun validateItem(code: String, path: Set<String>) {
            require(code !in path && path.size < 12) { "Recipe cycle/depth limit" }
            allowedItems += code
            val item = requireNotNull(items[code]) { "Missing item definition for $code" }
            require(item.conditions.isEmpty()) { "Conditional items require separate contract review" }
            if (code in helperTargets) return
            val craft = item.craft
            if (craft != null && craft.items.isNotEmpty()) {
                val skill = requireNotNull(craft.skill)
                require((character.levels[skill] ?: 0) >= (craft.level ?: 1) ||
                    (code == target && training?.skill == skill && training.targetLevel == craft.level)) {
                    "$skill unlock needed for $code; explicitly approve a bounded root-skill training recipe (intermediate/gathering skill training is not supported)"
                }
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
        training?.let { validateItem(it.recipeCode, emptySet()) }
        val helpers = CampaignHelperPlanning.validate(request.helpers, snapshot, config, character.name, allowedItems, request.maxActions)
        val work = ProgressionWorkContext(snapshot)
        val crewItems = allowedItems + helpers.flatMap { it.allowedItems }
        require(work.understood && crewItems.none { work.producing(it).isNotEmpty() || work.consuming(it).isNotEmpty() }) {
            "Related production or competing material consumer exists; wait for it before approving"
        }
        if (goal.type == "gathering") {
            val sources = snapshot.resources.filter { r -> r.drops.any { it.code == target } && r.code in allowedResources }
            require(sources.isNotEmpty()) { "No approved ordinary gathering source" }
        }
        val progress = requireNotNull(goal.progress)
        var run = CampaignRun(UUID.randomUUID().toString(), goal.id, snapshot.status.season.number, snapshot.status.version,
            goal.achievementCode, goal.type, target, goal.total, progress, minOf(goal.total, progress + request.progressUnits),
            character.name, request.maxActions, allowedItems, allowedResources, clock(), clock() + 6 * 60 * 60_000L,
            rootYield = (items[target]?.craft?.quantity ?: 1).coerceAtLeast(1), training = training,
            recipes = crewItems.mapNotNull { code -> items[code]?.campaignRecipe()?.let { code to it } }.toMap(),
            helpers = helpers, phase = if (helpers.isEmpty()) CampaignPhase.SOURCING else CampaignPhase.WAITING_HELPERS)
        val floors = com.artifactsmmo.core.task.ThresholdPlanner.reserves(configs.thresholds(), configs.thresholdSettings())
        val bank = snapshot.availableBank.mapValues { (code, n) -> (n - (floors[code] ?: 0)).coerceAtLeast(0) }
        val bill = CampaignMaterials.plan(run, progress, training?.baselineLevel, character.inventory, bank)
        require(bill.shortages.keys.all { code -> code in helperTargets || snapshot.resources.any { r -> r.code in allowedResources && r.drops.any { it.code == code } } }) {
            "Approved batch needs more non-gatherable stock; purchasing and combat fallback are disabled"
        }
        val pool = bank.mapValues { (code, n) -> (n - (bill.commitments[code] ?: 0)).coerceAtLeast(0) }.toMutableMap()
        val plannedHelpers = helpers.map { h ->
            require(h.quantity == bill.shortages[h.itemCode]) { "Helper ${h.character} quota must equal the bounded missing input bill (${bill.shortages[h.itemCode] ?: 0} ${h.itemCode}); reduce the batch if over 100 units" }
            val c = snapshot.characters.single { it.name == h.character }
            val helperBill = CampaignMaterials.plan(run.forHelper(h), 0, null, c.inventory - h.itemCode, pool)
            require(helperBill.shortages.keys.all { code -> snapshot.resources.any { r -> r.code in h.allowedResources && r.drops.any { it.code == code } } }) {
                "Helper batch needs unavailable non-gatherable inputs"
            }
            helperBill.commitments.forEach { (code, n) -> pool[code] = (pool[code] ?: 0) - n }
            h.copy(materialCommitments = helperBill.commitments, materialShortages = helperBill.shortages)
        }
        run = run.copy(materialCommitments = bill.commitments, materialShortages = bill.shortages, helpers = plannedHelpers)
        // Approval precedes enqueue. A crash here leaves a paused orphan, never an auto-replayed action.
        val saved = CampaignExecutionState(previous.runs.takeLast(19) + run)
        configs.putCampaignExecution(saved)
        val spec = TaskSpec.CampaignRun(run.id)
        val task = requireNotNull(queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.SYSTEM,
            priority = 25, assignedCharacter = character.name, requirements = TaskRequirements(allowedCharacters = setOf(character.name)),
            dedupeKey = "campaign:${run.id}", expiresAtMillis = run.expiresAtMillis))) { "Campaign task already exists; inspect approval before retrying" }
        val linkedHelpers = run.helpers.map { h ->
            val childSpec = TaskSpec.CampaignRun(run.id, h.id)
            val child = requireNotNull(queue.enqueue(NewTask(childSpec.typeName, childSpec.toJson(), TaskSource.SYSTEM,
                priority = 25, assignedCharacter = h.character, requirements = TaskRequirements(allowedCharacters = setOf(h.character)),
                dedupeKey = "campaign:${run.id}:${h.id}", expiresAtMillis = run.expiresAtMillis))) { "Helper task link failed; stop and review the paused approval" }
            h.copy(taskId = child.id)
        }
        val linked = saved.copy(runs = saved.runs.map { if (it.id == run.id) it.copy(taskId = task.id, helpers = linkedHelpers) else it })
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
        require(run.helpers.all { h -> h.taskId?.let { queue.get(it)?.let { row -> owned(row, run) && (!row.status.isTerminal || h.status == CampaignHelperStatus.DELIVERED) } } == true }) {
            "Helper linkage missing or work ended; no automatic child regeneration"
        }
        val enabled = run.copy(status = CampaignStatus.RUNNING, message = "Execution enabled for this bounded slice and its explicitly approved helpers only.")
        if (run.helpers.isNotEmpty()) {
            val fresh = capture() // Failed reads cannot silently enable paused work.
            try { restoreRunCommitments(enabled, fresh) }
            catch (e: IllegalArgumentException) {
                save(configs.campaignExecution(), enabled.copy(status = CampaignStatus.PAUSED, message = "Material claims changed; review before resuming."))
                throw e
            }
        } else save(state, enabled)
        configs.campaignExecution()
    }

    suspend fun stop(id: String): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        val saved = save(state, run.copy(status = CampaignStatus.FAILED, message = "Stopped by user; no manual work changed."))
        (listOfNotNull(run.taskId) + run.helpers.mapNotNull { it.taskId }).forEach { taskId ->
            queue.get(taskId)?.takeIf { owned(it, run) && !it.status.isTerminal }?.let { queue.cancel(taskId, "Campaign slice stopped") }
        }
        saved
    }

    /** A different character's higher-priority live work must not fail behind our material claim. */
    suspend fun yieldMaterials(character: String, items: List<SimpleItem>) = mutex.withLock {
        val state = configs.campaignExecution()
        val wanted = items.mapTo(mutableSetOf()) { it.code }
        val conflicts = state.runs.filter { run -> run.status == CampaignStatus.RUNNING && run.character != character &&
            (run.materialCommitments.keys + run.helpers.flatMap { it.materialCommitments.keys }).any { it in wanted } }
        if (conflicts.isEmpty()) return@withLock
        val higher = queue.list(TaskFilter(character = character, statuses = setOf(TaskStatus.CLAIMED, TaskStatus.RUNNING), limit = 10))
            .any { it.type != "campaign_run" && it.priority > 25 && (it.claimedBy == character || it.assignedCharacter == character) }
        if (!higher) return@withLock
        conflicts.forEach { run -> save(configs.campaignExecution(), run.copy(status = CampaignStatus.PAUSED,
            message = "Paused to release materials for $character's higher-priority work. Review fresh stock before resuming.")) }
    }

    /** Called at claim AND before each worker step. Manual work never depends on campaign state. */
    suspend fun allowed(task: QueuedTask): Boolean {
        if (task.type != "campaign_run") return true
        return try {
            val spec = TaskSpec.fromJson(task.spec) as? TaskSpec.CampaignRun ?: return false
            mutex.withLock {
                var run = configs.campaignExecution().runs.find { it.id == spec.runId } ?: return@withLock false
                if (run.status == CampaignStatus.RUNNING && (helperEnded(run) || run.taskId?.let { queue.get(it)?.status?.isTerminal != false } != false)) {
                    run = run.copy(status = CampaignStatus.FAILED, message = "Campaign-owned work ended without a confirmed handoff; review before a new approval.")
                    save(configs.campaignExecution(), run)
                }
                owned(task, run) && (run.status == CampaignStatus.COMPLETED || run.status == CampaignStatus.FAILED ||
                    spec.helperId?.let { id -> run.helpers.any { it.id == id && it.status == CampaignHelperStatus.DELIVERED } } == true ||
                    (run.status == CampaignStatus.RUNNING && configs.progression().enabled &&
                        (spec.helperId != null || run.helpers.all { it.status == CampaignHelperStatus.DELIVERED })))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    suspend fun run(id: String): CampaignRun = mutex.withLock { requireNotNull(configs.campaignExecution().runs.find { it.id == id }) }

    suspend fun observeHelper(id: String, helperId: String, observation: CampaignHelperInspection): CampaignRun = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        val h = run.helpers.single { it.id == helperId }
        if (run.status != CampaignStatus.RUNNING || h.status == CampaignHelperStatus.DELIVERED) return@withLock run
        var delivered = h.deliveredUnits
        h.pendingDelivery?.let { receipt ->
            require(observation.inventoryTarget == receipt.inventoryBefore - receipt.quantity &&
                observation.bankTarget >= receipt.bankBefore + receipt.quantity) {
                "Ambiguous helper deposit: fresh inventory/bank do not prove the handoff; review, never replay automatically"
            }
            delivered += receipt.quantity
        }
        val updated = h.copy(baselineInventory = h.baselineInventory ?: observation.inventoryTarget,
            deliveredUnits = delivered, status = if (delivered >= h.quantity) CampaignHelperStatus.DELIVERED else CampaignHelperStatus.PENDING,
            pendingAction = false, pendingDelivery = null, lastObservation = observation.signature,
            noProgressObservations = if (h.pendingAction && h.lastObservation == observation.signature) h.noProgressObservations + 1 else 0,
            materialCommitments = observation.bill.commitments, materialShortages = observation.bill.shortages)
        val helpers = run.helpers.map { if (it.id == helperId) updated else it }
        val next = run.copy(helpers = helpers, phase = if (helpers.all { it.status == CampaignHelperStatus.DELIVERED }) CampaignPhase.SOURCING else CampaignPhase.WAITING_HELPERS)
        save(state, next)
        helperCommitmentsChanged(next, updated, observation.bankStock)
        next
    }

    /** One account-wide debit, plus the helper's own cap. Never touches the parent's pending marker. */
    suspend fun debitHelper(id: String, helperId: String, task: QueuedTask, action: CampaignAction,
                            observation: CampaignHelperInspection): Int? = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        val h = run.helpers.single { it.id == helperId }
        if (!owned(task, run) || run.status != CampaignStatus.RUNNING || !configs.progression().enabled || clock() >= run.expiresAtMillis ||
            run.actionAttempts >= run.maxActions || h.actionAttempts >= h.maxActions || h.status == CampaignHelperStatus.DELIVERED || h.pendingDelivery != null) return@withLock null
        val craft = action.kind == "craft" && action.code == h.itemCode
        if (craft && h.craftAttempts >= rootCraftLimit(run.forHelper(h))) return@withLock null
        val attempt = h.actionAttempts + 1
        val receipt = if (action.kind == "deposit") {
            require(action.items.keys == setOf(h.itemCode)) { "Helpers deposit only their assigned output" }
            val quantity = action.items.getValue(h.itemCode)
            require(quantity in 1..(h.quantity - h.deliveredUnits) && quantity <= observation.inventoryTarget - requireNotNull(h.baselineInventory))
            CampaignDelivery(quantity, observation.inventoryTarget, observation.bankTarget, attempt)
        } else null
        val updated = h.copy(actionAttempts = attempt, craftAttempts = h.craftAttempts + if (craft) 1 else 0,
            pendingAction = true, pendingDelivery = receipt)
        save(state, run.copy(actionAttempts = run.actionAttempts + 1, helpers = run.helpers.map { if (it.id == helperId) updated else it },
            message = "Helper ${h.character}: action ${run.actionAttempts + 1}/${run.maxActions} authorized; shared budget debited."))
        attempt
    }

    suspend fun confirmDelivery(id: String, helperId: String, attempt: Int) = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        val h = run.helpers.single { it.id == helperId }
        val receipt = h.pendingDelivery?.takeIf { it.attempt == attempt } ?: return@withLock
        val delivered = h.deliveredUnits + receipt.quantity
        val updated = h.copy(deliveredUnits = delivered, pendingDelivery = null, pendingAction = false,
            status = if (delivered >= h.quantity) CampaignHelperStatus.DELIVERED else CampaignHelperStatus.PENDING)
        val helpers = run.helpers.map { if (it.id == helperId) updated else it }
        save(state, run.copy(helpers = helpers, phase = if (helpers.all { it.status == CampaignHelperStatus.DELIVERED }) CampaignPhase.SOURCING else CampaignPhase.WAITING_HELPERS))
    }

    /** Record observed truth after any ambiguous/restarted action, before deciding to retry. */
    suspend fun observe(id: String, progress: Int, signature: String, observation: CampaignInspection? = null): CampaignRun = mutex.withLock {
        val state = configs.campaignExecution()
        val old = requireNotNull(state.runs.find { it.id == id })
        val unchanged = old.pendingAction && old.lastObservation == signature
        val training = old.training?.let { t ->
            val noXp = t.pendingCraft && observation?.skillLevel == t.lastLevel && observation?.skillXp == t.lastXp
            t.copy(lastLevel = observation?.skillLevel ?: t.lastLevel, lastXp = observation?.skillXp ?: t.lastXp,
                pendingCraft = false, noXpObservations = when {
                    noXp -> t.noXpObservations + 1
                    observation?.skillLevel != t.lastLevel || observation?.skillXp != t.lastXp -> 0
                    else -> t.noXpObservations
                })
        }
        val run = old.copy(lastProgress = progress, lastObservation = signature, pendingAction = false, reservedItems = emptyMap(),
            training = training, phase = observation?.phase ?: old.phase,
            materialCommitments = observation?.bill?.commitments ?: old.materialCommitments,
            materialShortages = observation?.bill?.shortages ?: old.materialShortages,
            noProgressObservations = if (unchanged) old.noProgressObservations + 1 else 0)
        save(state, run)
        if (observation?.bill != null) commitmentsChanged(run, observation.bankStock)
        run
    }

    suspend fun debit(id: String, task: QueuedTask, reserved: Map<String, Int>, rootCraft: Boolean = false, trainingCraft: Boolean = false): Boolean = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        if (run.status != CampaignStatus.RUNNING || !owned(task, run) || !configs.progression().enabled ||
            run.actionAttempts >= run.maxActions || clock() >= run.expiresAtMillis) return@withLock false
        if (rootCraft && run.rootCraftAttempts >= rootCraftLimit(run)) return@withLock false
        if (trainingCraft && run.training?.let { it.craftAttempts < it.maxCrafts && it.noXpObservations < 3 } != true) return@withLock false
        save(state, run.copy(actionAttempts = run.actionAttempts + 1, pendingAction = true, reservedItems = reserved,
            training = run.training?.let { if (trainingCraft) it.copy(craftAttempts = it.craftAttempts + 1, pendingCraft = true) else it },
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
        state.copy(runs = state.runs.map { if (it.id == run.id) run else it }).also {
            configs.putCampaignExecution(it)
            commitmentsChanged(run, null)
            run.helpers.forEach { helperCommitmentsChanged(run, it, null) }
        }

    /** Restore only bank-backed intent before producers/workers start; never dispatch actions. */
    suspend fun restoreCommitments() = mutex.withLock {
        val state = configs.campaignExecution()
        if (!configs.progression().enabled) return@withLock
        val active = state.runs.filter { run -> run.status == CampaignStatus.RUNNING && clock() < run.expiresAtMillis &&
            run.taskId?.let { queue.get(it)?.status?.isTerminal == false } == true }
        if (active.isEmpty()) return@withLock
        val snapshot = try { capture() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            active.forEach { run -> save(configs.campaignExecution(), run.copy(status = CampaignStatus.FAILED,
                message = "Cannot reconcile material commitments after restart; review before a new approval.")) }
            return@withLock
        }
        active.forEach { run ->
            if (snapshot.status.season.number != run.season || snapshot.status.version != run.gameVersion) {
                save(configs.campaignExecution(), run.copy(status = CampaignStatus.FAILED, message = "Season/version changed; material commitments revoked."))
                return@forEach
            }
            try { restoreRunCommitments(run, snapshot) }
            catch (_: IllegalArgumentException) {
                save(configs.campaignExecution(), run.copy(status = CampaignStatus.FAILED,
                    message = "Material commitments conflict after restart; review before a new approval."))
            }
        }
    }

    private suspend fun restoreRunCommitments(run: CampaignRun, snapshot: ProgressionSnapshot) {
        require(snapshot.status.season.number == run.season && snapshot.status.version == run.gameVersion) { "Season/version changed" }
        val floors = com.artifactsmmo.core.task.ThresholdPlanner.reserves(configs.thresholds(), configs.thresholdSettings())
        val pool = snapshot.availableBank.mapValues { (code, n) -> (n - (floors[code] ?: 0)).coerceAtLeast(0) }.toMutableMap()
        fun clamp(items: Map<String, Int>) = items.mapValues { (code, n) -> minOf(n, pool[code] ?: 0).coerceAtLeast(0).also { pool[code] = (pool[code] ?: 0) - it } }.filterValues { it > 0 }
        val parent = snapshot.characters.single { it.name == run.character }
        val objective = snapshot.achievements.single { it.code == run.achievement }.let { a ->
            a.objectives.orEmpty().single { it.type == run.objectiveType && it.target == run.target && it.total == run.objectiveTotal }.let { o ->
                if (a.isCompleted) o.total else requireNotNull(o.progress)
            }
        }
        val parentBill = if (run.recipes.isNotEmpty()) CampaignMaterials.plan(run, objective, run.training?.let { parent.levels[it.skill] }, parent.inventory, pool) else null
        val parentClaims = clamp(parentBill?.commitments ?: run.materialCommitments)
        val clamped = run.copy(materialCommitments = parentClaims, materialShortages = parentBill?.shortages ?: run.materialShortages,
            helpers = run.helpers.map { h ->
                if (h.status == CampaignHelperStatus.DELIVERED) h.copy(materialCommitments = emptyMap()) else {
                    val c = snapshot.characters.single { it.name == h.character }
                    val available = ((c.inventory[h.itemCode] ?: 0) - (h.baselineInventory ?: (c.inventory[h.itemCode] ?: 0))).coerceAtLeast(0)
                    val bill = CampaignMaterials.plan(run.forHelper(h), h.deliveredUnits + available, null, c.inventory, pool)
                    h.copy(materialCommitments = clamp(bill.commitments), materialShortages = bill.shortages)
                }
            })
        save(configs.campaignExecution(), clamped)
        commitmentsChanged(clamped, snapshot.bankItems)
        clamped.helpers.forEach { helperCommitmentsChanged(clamped, it, snapshot.bankItems) }
    }

    private suspend fun helperEnded(run: CampaignRun): Boolean = run.helpers.any { h ->
        h.status != CampaignHelperStatus.DELIVERED && h.taskId?.let { queue.get(it)?.status?.isTerminal != false } == true
    }

    private fun owned(task: QueuedTask, run: CampaignRun): Boolean {
        val spec = TaskSpec.fromJson(task.spec) as? TaskSpec.CampaignRun ?: return false
        val h = spec.helperId?.let { id -> run.helpers.singleOrNull { it.id == id } ?: return false }
        return spec.runId == run.id && task.id == (h?.taskId ?: run.taskId) && task.source == TaskSource.SYSTEM &&
            task.assignedCharacter == (h?.character ?: run.character) && task.priority == 25 &&
            task.dedupeKey == "campaign:${run.id}${h?.let { ":${it.id}" } ?: ""}"
    }

    companion object {
        internal fun rootCraftLimit(run: CampaignRun): Int =
            ((run.targetProgress - run.baselineProgress + run.rootYield - 1) / run.rootYield.coerceAtLeast(1)).coerceAtLeast(1)
    }
}
