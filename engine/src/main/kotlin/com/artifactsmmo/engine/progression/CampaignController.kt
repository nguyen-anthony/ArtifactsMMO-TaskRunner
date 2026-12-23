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

    suspend fun approveMulti(request: MultiGoalStartRequest): CampaignExecutionState = mutex.withLock {
        require(request.acknowledgeExecution) { "Explicit whole-campaign acknowledgement is required" }
        require(request.slices.size in 2..5 && request.slices.map { it.goalId }.distinct().size == request.slices.size) {
            "Choose 2..5 distinct objectives, one bounded slice per objective"
        }
        require(request.maxActions in 1..1000 && request.maxActions <= request.slices.sumOf { it.maxActions.coerceIn(1, 200) }) {
            "Campaign budget must be 1..1000 and no larger than the sum of slice caps"
        }
        val previous = configs.campaignExecution()
        requireIdle(previous)
        val snapshot = capture()
        val id = UUID.randomUUID().toString()
        val expiry = clock() + 6 * 60 * 60_000L
        val runs = request.slices.map { prepareRun(it, snapshot).copy(campaignId = id, expiresAtMillis = expiry) }
        val campaign = MultiGoalCampaign(id, runs.map { it.id }, request.maxActions, clock(), expiry)
        // Future slices are frozen intent only. No queue rows or live material claims yet.
        val retained = previous.runs.takeLast(20 - runs.size) + runs
        previous.copy(runs = retained, campaigns = previous.campaigns.filter { old -> old.runIds.all { id -> retained.any { it.id == id } } } + campaign)
            .also { configs.putCampaignExecution(it) }
    }

    suspend fun controlMulti(id: String, operation: String): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        var campaign = requireNotNull(state.campaigns.singleOrNull { it.id == id }) { "Unknown campaign" }
        require(campaign.status == CampaignStatus.PAUSED || campaign.status == CampaignStatus.RUNNING ||
            (operation == "stop" && campaign.status == CampaignStatus.FAILED)) { "Campaign is terminal" }
        when (operation) {
            "stop" -> endCampaign(campaign, CampaignStatus.FAILED, "Stopped by user; no manual work changed.", cancel = true)
            "pause" -> {
                val paused = state.copy(campaigns = state.campaigns.map {
                    if (it.id == id) it.copy(status = CampaignStatus.PAUSED, message = "Paused; no further slice or action authorization.") else it
                }, runs = state.runs.map {
                    if (it.id == campaign.activeRunId && it.status == CampaignStatus.RUNNING) it.copy(status = CampaignStatus.PAUSED) else it
                })
                configs.putCampaignExecution(paused)
                paused.runs.filter { it.campaignId == id }.forEach { run ->
                    commitmentsChanged(run, null)
                    run.helpers.forEach { helperCommitmentsChanged(run, it, null) }
                }
            }
            "resume" -> {
                require(campaign.status == CampaignStatus.PAUSED && clock() < campaign.expiresAtMillis) { "Campaign is running or expired" }
                require(configs.progression().enabled) { "Enable progression previews first" }
                campaign.activeRunId?.let { runId ->
                    val run = state.runs.single { it.id == runId }
                    if (run.status == CampaignStatus.PAUSED || run.status == CampaignStatus.RUNNING) {
                        require(linksLive(run)) { "Missing/ended task links; stop and review, never regenerate" }
                        val fresh = capture()
                        try { restoreRunCommitments(run.copy(status = CampaignStatus.RUNNING), fresh) }
                        catch (e: IllegalArgumentException) {
                            save(configs.campaignExecution(), run.copy(status = CampaignStatus.PAUSED,
                                message = "Material claims changed; campaign remains paused for review."))
                            throw e
                        }
                    }
                }
                campaign = campaign.copy(status = CampaignStatus.RUNNING, message = "Scheduling only the frozen, approved objective slices.")
                putCampaign(campaign)
            }
            else -> error("Unknown campaign operation")
        }
        configs.campaignExecution()
    }

    /** One durable handoff at a time; polling never replenishes authority or retries enqueue. */
    suspend fun tick() = mutex.withLock {
        val campaign = configs.campaignExecution().campaigns.singleOrNull { it.status == CampaignStatus.RUNNING } ?: return@withLock
        try { advanceCampaign(campaign) }
        catch (e: CancellationException) { throw e }
        catch (e: IllegalArgumentException) {
            endCampaign(campaign, CampaignStatus.FAILED, "Campaign stopped for review: ${e.message}")
        }
        catch (_: Exception) {
            endCampaign(campaign, CampaignStatus.FAILED, "Scheduling/reconciliation failed; inspect persisted links and fresh progress before a new approval.")
        }
    }

    private suspend fun advanceCampaign(campaign: MultiGoalCampaign) {
        if (clock() >= campaign.expiresAtMillis) {
            endCampaign(campaign, CampaignStatus.FAILED, "Campaign approval expired; budgets and goals were not renewed.")
            return
        }
        if (!configs.progression().enabled) return
        var state = configs.campaignExecution()
        val runs = campaign.runIds.map { id -> state.runs.single { it.id == id } }
        val active = campaign.activeRunId?.let { id -> runs.single { it.id == id } }
        if (active != null) {
            if (active.status == CampaignStatus.FAILED) {
                endCampaign(campaign, CampaignStatus.FAILED, "Slice failed: ${active.message}; remaining slices will not start.")
                return
            }
            if (active.status == CampaignStatus.PAUSED && active.taskId != null) {
                putCampaign(campaign.copy(status = CampaignStatus.PAUSED, message = "Active slice paused, including material-priority yielding; review before Resume."))
                return
            }
            if (active.status != CampaignStatus.COMPLETED) {
                if (!linksLive(active)) endCampaign(campaign, CampaignStatus.FAILED, "Missing/ended task links; no automatic enqueue retry or replacement.")
                return
            }
            // Completion is durable before queue finalization. Wait for every old worker to leave.
            if (linkedRows(active).any { !it.status.isTerminal }) return
        }
        val snapshot = capture()
        require(runs.all { it.season == snapshot.status.season.number && it.gameVersion == snapshot.status.version }) { "Season/version changed" }
        val plan = ProgressionPlanner().plan(snapshot, configs.progression())
        require(plan.queueCoverageComplete && ProgressionWorkContext(snapshot).understood) { "Queue coverage incomplete" }
        val pending = runs.filter { it.status != CampaignStatus.COMPLETED }
        // Only fresh official objective progress may skip work. Never count future output or receipts.
        for (run in pending) {
            val goal = requireNotNull(plan.goals.singleOrNull { it.id == run.goalId }) { "Objective definition changed" }
            val progress = requireNotNull(goal.progress)
            if (progress >= run.targetProgress) {
                save(configs.campaignExecution(), run.copy(status = CampaignStatus.COMPLETED, lastProgress = progress,
                    message = "Fresh official progress already satisfies the frozen slice target; skipped without actions."))
            }
        }
        state = configs.campaignExecution()
        val remaining = campaign.runIds.map { id -> state.runs.single { it.id == id } }.filter { it.status != CampaignStatus.COMPLETED }
        if (remaining.isEmpty()) {
            endCampaign(campaign, CampaignStatus.COMPLETED, "Every approved slice target verified from official progress; no further work authorized.")
            return
        }
        if (campaign.actionAttempts >= campaign.maxActions) {
            endCampaign(campaign, CampaignStatus.FAILED, "Whole-campaign action budget exhausted; no new slice or budget renewal.")
            return
        }
        val work = ProgressionWorkContext(snapshot)
        val eligible = remaining.filter { run ->
            require(run.id !in campaign.startedRunIds) { "Previously started slice cannot be regenerated" }
            val goal = plan.goals.single { it.id == run.goalId }
            val items = run.allowedItems + run.helpers.flatMap { it.allowedItems }
            goal.existingTaskIds.isEmpty() && items.none { work.producing(it).isNotEmpty() || work.consuming(it).isNotEmpty() }
        }
        if (eligible.isEmpty()) {
            val checks = campaign.waitingChecks + 1
            if (checks >= 12) endCampaign(campaign, CampaignStatus.FAILED, "Existing related work still blocks every slice after 12 checks; manual tasks were left alone.")
            else putCampaign(campaign.copy(activeRunId = null, waitingChecks = checks, message = "Waiting for related existing work; check $checks/12. No output or achievement credit assumed."))
            return
        }
        val floors = com.artifactsmmo.core.task.ThresholdPlanner.reserves(configs.thresholds(), configs.thresholdSettings())
        val bank = snapshot.availableBank.mapValues { (code, n) -> (n - (floors[code] ?: 0)).coerceAtLeast(0) }
        val next = CampaignScheduling.choose(eligible, snapshot, bank)
        if (next.helpers.isNotEmpty()) {
            val c = snapshot.characters.single { it.name == next.character }
            val progress = requireNotNull(plan.goals.single { it.id == next.goalId }.progress)
            val bill = CampaignMaterials.plan(next, progress, next.training?.let { c.levels[it.skill] }, c.inventory, bank, c.levels)
            require(next.helpers.all { it.quantity == bill.shortages[it.itemCode] }) {
                "Frozen helper quotas no longer match current missing inputs; review instead of producing redundant material"
            }
        }
        // Durable intent first. A crash at any enqueue/link write fails closed on restart.
        putCampaign(campaign.copy(activeRunId = next.id, startedRunIds = campaign.startedRunIds + next.id,
            message = "Selected ${next.character}: ${next.objectiveType} ${next.target}; fixed slice and remaining shared budget only."))
        val bounded = next.copy(maxActions = minOf(next.maxActions, campaign.maxActions - campaign.actionAttempts))
        save(configs.campaignExecution(), bounded)
        enqueueRun(bounded)
        val linked = configs.campaignExecution().runs.single { it.id == next.id }
        restoreRunCommitments(linked.copy(status = CampaignStatus.RUNNING), snapshot)
    }

    private fun requireIdle(state: CampaignExecutionState) {
        require(state.runs.none { it.status == CampaignStatus.RUNNING || it.status == CampaignStatus.PAUSED } &&
            state.campaigns.none { it.status == CampaignStatus.RUNNING || it.status == CampaignStatus.PAUSED }) {
            "Finish or stop the existing campaign approval first"
        }
    }

    private fun campaignEnabled(state: CampaignExecutionState, run: CampaignRun): Boolean = run.campaignId?.let { id ->
        state.campaigns.singleOrNull { it.id == id }?.let { it.status == CampaignStatus.RUNNING && it.activeRunId == run.id && clock() < it.expiresAtMillis } == true
    } ?: true

    private fun campaignBudgetAvailable(state: CampaignExecutionState, run: CampaignRun): Boolean = run.campaignId?.let { id ->
        state.campaigns.singleOrNull { it.id == id }?.let { it.actionAttempts < it.maxActions } == true
    } ?: true

    private suspend fun linkedRows(run: CampaignRun): List<QueuedTask> =
        (listOfNotNull(run.taskId) + run.helpers.mapNotNull { it.taskId }).mapNotNull { queue.get(it) }

    private suspend fun linksLive(run: CampaignRun): Boolean = run.taskId?.let { queue.get(it)?.let { row -> owned(row, run) && !row.status.isTerminal } } == true &&
        run.helpers.all { h -> h.taskId?.let { queue.get(it)?.let { row -> owned(row, run) && (!row.status.isTerminal || h.status == CampaignHelperStatus.DELIVERED) } } == true }

    private suspend fun putCampaign(campaign: MultiGoalCampaign) {
        val state = configs.campaignExecution()
        configs.putCampaignExecution(state.copy(campaigns = state.campaigns.map { if (it.id == campaign.id) campaign else it }))
    }

    private suspend fun endCampaign(campaign: MultiGoalCampaign, status: CampaignStatus, message: String, cancel: Boolean = false) {
        // Read latest counters: an error after a write must not roll back durable debits/handoff markers.
        val state = configs.campaignExecution()
        // Revoke the group AND all unstarted/active slices in one write. A restart may not
        // strand paused child approvals behind an already-terminal parent.
        val ended = state.copy(campaigns = state.campaigns.map {
            if (it.id == campaign.id) it.copy(status = status, message = message) else it
        }, runs = state.runs.map {
            if (it.id in campaign.runIds && (it.status == CampaignStatus.PAUSED || it.status == CampaignStatus.RUNNING))
                it.copy(status = CampaignStatus.FAILED, message = message, reservedItems = emptyMap()) else it
        })
        configs.putCampaignExecution(ended)
        for (run in ended.runs.filter { it.id in campaign.runIds }) {
            commitmentsChanged(run, null)
            run.helpers.forEach { helperCommitmentsChanged(run, it, null) }
            if (cancel) linkedRows(run).filter { owned(it, run) && !it.status.isTerminal }.forEach { queue.cancel(it.id, "Campaign stopped") }
        }
    }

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
        val previous = configs.campaignExecution()
        requireIdle(previous)
        val run = prepareRun(request, capture())
        val retained = previous.runs.takeLast(19) + run
        configs.putCampaignExecution(previous.copy(runs = retained,
            campaigns = previous.campaigns.filter { old -> old.runIds.all { id -> retained.any { it.id == id } } }))
        enqueueRun(run)
        configs.campaignExecution()
    }

    private suspend fun prepareRun(request: CampaignStartRequest, snapshot: ProgressionSnapshot): CampaignRun {
        require(request.acknowledgeExecution) { "Explicit execution acknowledgement is required" }
        require(request.progressUnits in 1..25 && request.maxActions in 1..200) { "Progress must be 1..25 units and action budget 1..200" }
        require(clock() - request.previewCapturedAtMillis in 0..120_000L) { "Review a preview captured in the last two minutes" }
        val config = configs.progression()
        require(config.enabled) { "Enable and review progression previews first" }
        val plan = ProgressionPlanner().plan(snapshot, config)
        require(plan.queueCoverageComplete) { "Complete queue coverage is required" }
        val goal = requireNotNull(plan.goals.singleOrNull { it.id == request.goalId }) { "Goal changed; refresh the preview" }
        require(goal.type in setOf("gathering", "crafting") + COMBAT_TYPES && goal.remaining?.let { it > 0 } == true) {
            "Only known, incomplete gathering, crafting or solo combat objectives are supported"
        }
        require(goal.existingTaskIds.isEmpty()) { "Related work already exists; wait for it" }
        val character = requireNotNull(plan.characters.singleOrNull { it.name == request.character }) { "Unknown character" }
        require(character.enabled && character.name !in config.excludedCharacters) { "Character is disabled or excluded" }
        if (goal.type in COMBAT_TYPES) return prepareCombat(request, snapshot, config, goal, character)
        val target = requireNotNull(goal.target)
        val allowedItems = linkedSetOf<String>()
        val allowedResources = linkedSetOf<String>()
        val items = snapshot.items.associateBy { it.code }
        require(request.helpers.isEmpty() || goal.type == "crafting") { "Material helpers are supported for crafting objectives only" }
        val helperTargets = request.helpers.map { it.itemCode }.toSet()
        require(target !in helperTargets && request.trainingRecipeCode !in helperTargets) { "Helpers supply inputs, not the root achievement or training action" }
        val root = items[target]?.campaignRecipe()
        // Levels each skill is approved to reach, in order: prerequisite stages, then root training.
        val levels = character.levels.toMutableMap()
        val stageLevels = mutableListOf<Map<String, Int>>()
        val stages = CampaignLadders.validate(request.stages, snapshot, config, character, levels)
        require(stages.none { it.kind == "craft" && (it.code == target || it.code in helperTargets) }) {
            "Stages train skills; the achievement and helper outputs are separate actions"
        }
        run {
            val replay = character.levels.toMutableMap()
            stages.forEach { stageLevels += replay.toMap(); replay[it.skill] = it.targetLevel }
        }
        val training = request.trainingRecipeCode?.takeIf { it.isNotBlank() }?.let { code ->
            require(goal.type == "crafting" && root != null) { "Training requires a crafting objective" }
            val current = requireNotNull(levels[root.skill]) { "Unknown specialist level" }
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
        require(stages.size + (if (training != null) 1 else 0) <= CampaignLadders.MAX_STAGES) {
            "At most ${CampaignLadders.MAX_STAGES} training stages per slice, including root training"
        }
        require(training == null || stages.count { it.skill == training.skill } < CampaignLadders.MAX_PER_SKILL) {
            "At most ${CampaignLadders.MAX_PER_SKILL} training recipes per skill, including root training"
        }
        require(stages.sumOf { it.maxAttempts } + request.maxTrainingCrafts <= request.maxActions) {
            "Stage and training caps must fit within the slice action budget"
        }
        val trainingLevels = levels.toMap()
        training?.let { levels[it.skill] = it.targetLevel }
        // Highest level each skill must reach; stage targets beyond it are gratuitous leveling.
        val needed = mutableMapOf<String, Int>()
        fun needs(skill: String, level: Int) { needed[skill] = maxOf(needed[skill] ?: 0, level) }
        fun validateItem(code: String, path: Set<String>, at: Map<String, Int> = levels) {
            require(code !in path && path.size < 12) { "Recipe cycle/depth limit" }
            allowedItems += code
            val item = requireNotNull(items[code]) { "Missing item definition for $code" }
            require(item.conditions.isEmpty()) { "Conditional items require separate contract review" }
            if (code in helperTargets) return
            val craft = item.craft
            if (craft != null && craft.items.isNotEmpty()) {
                val skill = requireNotNull(craft.skill)
                needs(skill, craft.level ?: 1)
                require((at[skill] ?: 0) >= (craft.level ?: 1)) {
                    "$skill ${craft.level} needed for $code; add a bounded prerequisite stage that reaches it"
                }
                require(character.allowedTypes?.contains("craft") != false) { "Character disallows crafting" }
                if (skill in setOf("weaponcrafting", "gearcrafting", "jewelrycrafting"))
                    require(character.name == config.equipmentCrafter) { "Equipment crafts belong to the configured specialist" }
                craft.items.forEach { validateItem(it.code, path + code, at) }
            } else {
                val dropping = snapshot.resources.filter { r -> r.drops.any { it.code == code } && snapshot.events.none { it.content.code == r.code } }
                val sources = dropping.filter { r -> (at[r.skill] ?: 0) >= r.level }
                val owned = (snapshot.availableBank[code] ?: 0) + (character.inventory[code] ?: 0)
                if (sources.isEmpty()) dropping.minByOrNull { it.level }?.let { needs(it.skill, it.level) }
                require(sources.isNotEmpty() || (owned > 0 && goal.type != "gathering")) {
                    "No ordinary gathering source or owned stock for $code; add a gathering stage (combat/NPC/GE sourcing is disabled)"
                }
                allowedResources += sources.map { it.code }
            }
        }
        validateItem(target, emptySet())
        training?.let { needs(it.skill, it.targetLevel); validateItem(it.recipeCode, emptySet(), trainingLevels) }
        stages.forEachIndexed { i, stage ->
            val at = stageLevels[i]
            needs(stage.skill, CampaignLadders.requiredLevel(stage, snapshot))
            if (stage.kind == "craft") validateItem(stage.code, emptySet(), at)
            else snapshot.resources.single { it.code == stage.code }.let { node ->
                allowedResources += node.code
                allowedItems += node.drops.map { it.code }
            }
        }
        stages.forEachIndexed { i, stage ->
            // Stages may unlock what later stages need, the objective, or the root training recipe.
            val later = stages.drop(i + 1).filter { it.skill == stage.skill }.map { CampaignLadders.requiredLevel(it, snapshot) }
            val need = maxOf(needed[stage.skill] ?: 0, later.maxOrNull() ?: 0)
            require(need > stage.baselineLevel) { "Stage ${i + 1} (${stage.skill}) unlocks nothing this slice needs; remove it" }
            require(stage.targetLevel <= need) { "Stage ${i + 1}: ${stage.skill} target ${stage.targetLevel} exceeds the needed level $need" }
        }
        val helpers = CampaignHelperPlanning.validate(request.helpers, snapshot, config, character.name, allowedItems, request.maxActions)
        require(stages.sumOf { it.maxAttempts } + request.maxTrainingCrafts + helpers.sumOf { h -> h.stages.sumOf { it.maxAttempts } } <= request.maxActions) {
            "Specialist and supplier stage caps together must fit within the shared slice action budget"
        }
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
            helpers = helpers, phase = if (helpers.isEmpty()) CampaignPhase.SOURCING else CampaignPhase.WAITING_HELPERS,
            stages = stages)
        val floors = com.artifactsmmo.core.task.ThresholdPlanner.reserves(configs.thresholds(), configs.thresholdSettings())
        val bank = snapshot.availableBank.mapValues { (code, n) -> (n - (floors[code] ?: 0)).coerceAtLeast(0) }
        val bill = CampaignMaterials.plan(run, progress, training?.baselineLevel, character.inventory, bank, character.levels)
        require(bill.shortages.keys.all { code -> code in helperTargets || snapshot.resources.any { r -> r.code in allowedResources && r.drops.any { it.code == code } } }) {
            "Approved batch needs more non-gatherable stock; purchasing and combat fallback are disabled"
        }
        val pool = bank.mapValues { (code, n) -> (n - (bill.commitments[code] ?: 0)).coerceAtLeast(0) }.toMutableMap()
        val plannedHelpers = helpers.map { h ->
            require(h.quantity == bill.shortages[h.itemCode]) { "Helper ${h.character} quota must equal the bounded missing input bill (${bill.shortages[h.itemCode] ?: 0} ${h.itemCode}); reduce the batch if over 100 units" }
            val c = snapshot.characters.single { it.name == h.character }
            val helperBill = CampaignMaterials.plan(run.forHelper(h), 0, null, c.inventory - h.itemCode, pool, c.levels)
            require(helperBill.shortages.keys.all { code -> snapshot.resources.any { r -> r.code in h.allowedResources && r.drops.any { it.code == code } } }) {
                "Helper batch needs unavailable non-gatherable inputs"
            }
            helperBill.commitments.forEach { (code, n) -> pool[code] = (pool[code] ?: 0) - n }
            h.copy(materialCommitments = helperBill.commitments, materialShortages = helperBill.shortages)
        }
        run = run.copy(materialCommitments = bill.commitments, materialShortages = bill.shortages, helpers = plannedHelpers)
        return run
    }

    /** Solo fights against one ordinary monster; no helpers, training, purchases or consumables. */
    private fun prepareCombat(request: CampaignStartRequest, snapshot: ProgressionSnapshot, config: ProgressionConfig,
                              goal: ProgressionGoal, character: ProgressionCharacter): CampaignRun {
        require(request.helpers.isEmpty() && request.stages.isEmpty() && request.trainingRecipeCode.isNullOrBlank() && request.maxTrainingCrafts == 0) {
            "Combat plans have no helpers or training steps yet"
        }
        require(character.allowedTypes?.contains("fight") != false) { "Character disallows fighting" }
        val target = requireNotNull(goal.target)
        val monster = CampaignCombatPlanning.monsterFor(snapshot, goal.type, target)
        require(snapshot.events.none { it.content.code == monster.code }) { "Event-only monsters are not approved" }
        val work = ProgressionWorkContext(snapshot)
        require(work.understood && (monster.drops.map { it.code } + target).none { work.producing(it).isNotEmpty() || work.consuming(it).isNotEmpty() }) {
            "Related queued work exists; wait for it before approving"
        }
        val progress = requireNotNull(goal.progress)
        val rate = if (goal.type == "combat_drop") monster.drops.single { it.code == target }.rate.coerceAtLeast(1) else 1
        return CampaignRun(UUID.randomUUID().toString(), goal.id, snapshot.status.season.number, snapshot.status.version,
            goal.achievementCode, goal.type, target, goal.total, progress, minOf(goal.total, progress + request.progressUnits),
            character.name, request.maxActions, monster.drops.map { it.code }.toSet(), emptySet(), clock(), clock() + 6 * 60 * 60_000L,
            phase = CampaignPhase.EQUIPPING,
            combat = CampaignCombat(monster.code, config.minWinRate, maxFightsWithoutProgress = minOf(500, 3 * rate + 3)))
    }

    private suspend fun enqueueRun(run: CampaignRun) {
        // Approval precedes enqueue. A crash here leaves a paused orphan, never an auto-replayed action.
        val spec = TaskSpec.CampaignRun(run.id)
        val task = requireNotNull(queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.SYSTEM,
            priority = 25, assignedCharacter = run.character, requirements = TaskRequirements(allowedCharacters = setOf(run.character)),
            dedupeKey = "campaign:${run.id}", expiresAtMillis = run.expiresAtMillis))) { "Campaign task already exists; inspect approval before retrying" }
        val linkedHelpers = run.helpers.map { h ->
            val childSpec = TaskSpec.CampaignRun(run.id, h.id)
            val child = requireNotNull(queue.enqueue(NewTask(childSpec.typeName, childSpec.toJson(), TaskSource.SYSTEM,
                priority = 25, assignedCharacter = h.character, requirements = TaskRequirements(allowedCharacters = setOf(h.character)),
                dedupeKey = "campaign:${run.id}:${h.id}", expiresAtMillis = run.expiresAtMillis))) { "Helper task link failed; stop and review the paused approval" }
            h.copy(taskId = child.id)
        }
        val saved = configs.campaignExecution()
        val linked = saved.copy(runs = saved.runs.map { if (it.id == run.id) it.copy(taskId = task.id, helpers = linkedHelpers) else it })
        configs.putCampaignExecution(linked)
    }

    suspend fun pause(id: String): CampaignExecutionState = update(id) { it.copy(status = CampaignStatus.PAUSED, message = "Paused; no further campaign actions authorized.") }

    suspend fun resume(id: String): CampaignExecutionState = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        require(run.campaignId == null) { "Use whole-campaign controls for scheduler-owned slices" }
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
        require(run.campaignId == null) { "Use whole-campaign controls for scheduler-owned slices" }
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
                     (run.status == CampaignStatus.RUNNING && campaignEnabled(configs.campaignExecution(), run) && configs.progression().enabled &&
                        (spec.helperId != null || run.helpers.all { it.status == CampaignHelperStatus.DELIVERED } ||
                            // The specialist trains its own ladder in parallel while suppliers work.
                            run.stages.any { (it.lastLevel ?: Int.MIN_VALUE) < it.targetLevel })))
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
            materialCommitments = observation.bill.commitments, materialShortages = observation.bill.shortages,
            stages = h.stages.map { st ->
                val reading = observation.skillReadings[st.skill] ?: return@map st
                val changed = reading.level != st.lastLevel || reading.xp != st.lastXp
                st.copy(lastLevel = reading.level, lastXp = reading.xp, pending = false, noXpObservations = when {
                    st.pending && !changed -> st.noXpObservations + 1
                    changed -> 0
                    else -> st.noXpObservations
                })
            })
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
        if (!owned(task, run) || run.status != CampaignStatus.RUNNING || !campaignEnabled(state, run) || !configs.progression().enabled || clock() >= run.expiresAtMillis ||
            run.actionAttempts >= run.maxActions || !campaignBudgetAvailable(state, run) || h.actionAttempts >= h.maxActions || h.status == CampaignHelperStatus.DELIVERED || h.pendingDelivery != null) return@withLock null
        val craft = action.kind == "craft" && action.code == h.itemCode
        if (craft && h.craftAttempts >= rootCraftLimit(run.forHelper(h))) return@withLock null
        if (action.stageId != null && h.stages.singleOrNull { it.id == action.stageId }?.let { it.attempts < it.maxAttempts && it.noXpObservations < 3 } != true)
            return@withLock null
        val attempt = h.actionAttempts + 1
        val stash = action.kind == "deposit" && h.itemCode !in action.items.keys
        val receipt = if (action.kind == "deposit" && !stash) {
            require(action.items.keys == setOf(h.itemCode)) { "Helpers deposit only their assigned output" }
            val quantity = action.items.getValue(h.itemCode)
            require(quantity in 1..(h.quantity - h.deliveredUnits) && quantity <= observation.inventoryTarget - requireNotNull(h.baselineInventory))
            CampaignDelivery(quantity, observation.inventoryTarget, observation.bankTarget, attempt)
        } else null
        if (stash) {
            val stageOutputs = h.stages.flatMap { st -> if (st.kind == "craft") listOf(st.code) else h.allowedItems.toList() }.toSet()
            require(h.stages.isNotEmpty() && action.items.keys.all { it in h.allowedItems && it in stageOutputs }) { "Suppliers stash only approved stage drops" }
        }
        val updated = h.copy(actionAttempts = attempt, craftAttempts = h.craftAttempts + if (craft) 1 else 0,
            pendingAction = true, pendingDelivery = receipt,
            stages = h.stages.map { if (it.id == action.stageId) it.copy(attempts = it.attempts + 1, pending = true) else it })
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
        val stages = old.stages.map { st ->
            val reading = observation?.skillReadings?.get(st.skill) ?: return@map st
            val changed = reading.level != st.lastLevel || reading.xp != st.lastXp
            st.copy(lastLevel = reading.level, lastXp = reading.xp, pending = false, noXpObservations = when {
                st.pending && !changed -> st.noXpObservations + 1
                changed -> 0
                else -> st.noXpObservations
            })
        }
        val combat = old.combat?.let { c ->
            val progressed = progress > (old.lastProgress ?: old.baselineProgress)
            c.copy(pendingFight = false,
                fightsSinceProgress = if (progressed) 0 else if (c.pendingFight) c.fightsSinceProgress + 1 else c.fightsSinceProgress,
                loadout = c.loadout ?: observation?.combatLoadout?.gear,
                predictedWinRate = c.predictedWinRate ?: observation?.combatLoadout?.winRate)
        }
        val run = old.copy(lastProgress = progress, lastObservation = signature, pendingAction = false, reservedItems = emptyMap(),
            training = training, phase = observation?.phase ?: old.phase, stages = stages, combat = combat,
            materialCommitments = observation?.bill?.commitments ?: old.materialCommitments,
            materialShortages = observation?.bill?.shortages ?: old.materialShortages,
            noProgressObservations = if (unchanged) old.noProgressObservations + 1 else 0)
        save(state, run)
        if (observation?.bill != null) commitmentsChanged(run, observation.bankStock)
        run
    }

    suspend fun debit(id: String, task: QueuedTask, reserved: Map<String, Int>, rootCraft: Boolean = false, trainingCraft: Boolean = false,
                      stageId: String? = null, fight: Boolean = false): Boolean = mutex.withLock {
        val state = configs.campaignExecution()
        val run = requireNotNull(state.runs.find { it.id == id })
        if (run.status != CampaignStatus.RUNNING || !campaignEnabled(state, run) || !owned(task, run) || !configs.progression().enabled ||
            run.actionAttempts >= run.maxActions || !campaignBudgetAvailable(state, run) || clock() >= run.expiresAtMillis) return@withLock false
        if (rootCraft && run.rootCraftAttempts >= rootCraftLimit(run)) return@withLock false
        if (trainingCraft && run.training?.let { it.craftAttempts < it.maxCrafts && it.noXpObservations < 3 } != true) return@withLock false
        if (stageId != null && run.stages.singleOrNull { it.id == stageId }?.let { it.attempts < it.maxAttempts && it.noXpObservations < 3 } != true)
            return@withLock false
        save(state, run.copy(actionAttempts = run.actionAttempts + 1, pendingAction = true, reservedItems = reserved,
            training = run.training?.let { if (trainingCraft) it.copy(craftAttempts = it.craftAttempts + 1, pendingCraft = true) else it },
            stages = run.stages.map { if (it.id == stageId) it.copy(attempts = it.attempts + 1, pending = true) else it },
            combat = run.combat?.let { if (fight) it.copy(fights = it.fights + 1, pendingFight = true) else it },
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
        require(run.campaignId == null) { "Use whole-campaign controls for scheduler-owned slices" }
        require(run.status == CampaignStatus.RUNNING || run.status == CampaignStatus.PAUSED) { "Campaign approval is terminal" }
        save(state, change(run))
    }
    private suspend fun save(state: CampaignExecutionState, run: CampaignRun): CampaignExecutionState =
        state.copy(runs = state.runs.map { if (it.id == run.id) run else it }, campaigns = state.campaigns.map { campaign ->
            if (campaign.id != run.campaignId) campaign else campaign.copy(actionAttempts = campaign.actionAttempts +
                (run.actionAttempts - state.runs.single { it.id == run.id }.actionAttempts).coerceAtLeast(0))
        }).also {
            configs.putCampaignExecution(it)
            commitmentsChanged(run, null)
            run.helpers.forEach { helperCommitmentsChanged(run, it, null) }
        }

    /** Restore only bank-backed intent before producers/workers start; never dispatch actions. */
    suspend fun restoreCommitments() = mutex.withLock {
        val state = configs.campaignExecution()
        if (!configs.progression().enabled) return@withLock
        val active = state.runs.filter { run -> run.status == CampaignStatus.RUNNING && campaignEnabled(state, run) && clock() < run.expiresAtMillis &&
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
        val parentBill = if (run.recipes.isNotEmpty()) CampaignMaterials.plan(run, objective, run.training?.let { parent.levels[it.skill] }, parent.inventory, pool, parent.levels) else null
        val parentClaims = clamp(parentBill?.commitments ?: run.materialCommitments)
        val clamped = run.copy(materialCommitments = parentClaims, materialShortages = parentBill?.shortages ?: run.materialShortages,
            helpers = run.helpers.map { h ->
                if (h.status == CampaignHelperStatus.DELIVERED) h.copy(materialCommitments = emptyMap()) else {
                    val c = snapshot.characters.single { it.name == h.character }
                    val available = ((c.inventory[h.itemCode] ?: 0) - (h.baselineInventory ?: (c.inventory[h.itemCode] ?: 0))).coerceAtLeast(0)
                    val bill = CampaignMaterials.plan(run.forHelper(h), h.deliveredUnits + available, null, c.inventory, pool, c.levels)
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
        internal val COMBAT_TYPES = setOf("combat_kill", "combat_drop")
        internal fun rootCraftLimit(run: CampaignRun): Int =
            ((run.targetProgress - run.baselineProgress + run.rootYield - 1) / run.rootYield.coerceAtLeast(1)).coerceAtLeast(1)
    }
}
