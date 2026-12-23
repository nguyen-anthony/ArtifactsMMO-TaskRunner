package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
import com.artifactsmmo.core.offering.*
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.engine.config.TypedConfigs

/** Helpers produce and hand off a fixed input quota. They never substitute stock for official credit. */
@OptIn(kotlin.time.ExperimentalTime::class)
internal class SafeCampaignHelperOps(
    private val client: ArtifactsMMOClient,
    private val safe: SafeCampaignOps,
    private val helper: ActionHelper,
    private val configs: TypedConfigs,
    private val capture: suspend () -> ProgressionSnapshot,
    private val clock: () -> Long,
) {
    suspend fun inspect(run: CampaignRun, job: CampaignHelper, taskId: Long): CampaignHelperInspection {
        safe.afterStep(taskId)
        require(clock() < run.expiresAtMillis) { "Approval expired" }
        val s = capture()
        require(s.status.season.number == run.season && s.status.version == run.gameVersion) { "Season/version changed" }
        val achievement = s.achievements.single { it.code == run.achievement }
        val objective = achievement.objectives.orEmpty().single { it.type == run.objectiveType && it.target == run.target && it.total == run.objectiveTotal }
        val official = if (achievement.isCompleted) objective.total else requireNotNull(objective.progress) { "Unknown official progress" }
        val config = configs.progression()
        val settings = s.characters.single { it.name == job.character }
        require(config.enabled && settings.enabled && job.character !in config.excludedCharacters) { "Helper disabled or excluded" }
        val char = helper.refreshCharacter(job.character)
        val inventory = char.inventory.filter { it.quantity > 0 && it.code.isNotEmpty() }.groupBy { it.code }.mapValues { (_, rows) -> rows.sumOf { it.quantity } }
        val officialXp = settings.xp
        val readings = job.stages.map { it.skill }.distinct().associateWith { skill ->
            SkillReading(requireNotNull(CharacterUtils.getSkillLevel(char, skill)) { "Unknown $skill level" },
                requireNotNull(officialXp[skill]) { "Unknown official $skill XP" }.also { require(it >= 0) { "Invalid skill XP" } })
        }
        // Supplier stages run in approved order; levels earned elsewhere skip them.
        val stage = job.stages.firstOrNull { readings.getValue(it.skill).level < it.targetLevel }
        val output = inventory[job.itemCode] ?: 0
        val baseline = job.baselineInventory ?: output
        val availableOutput = (output - baseline).coerceAtLeast(0)
        val signature = buildString {
            append("${char.x},${char.y},${char.layer}|$official")
            readings.toSortedMap().forEach { (skill, r) -> append("|$skill:${r.level}:${r.xp}") }
            job.allowedItems.sorted().forEach { append("|$it:${inventory[it] ?: 0}") }
        }
        fun result(action: CampaignAction? = null, blocker: String? = null, bill: CampaignMaterialBill = CampaignMaterialBill(emptyMap(), emptyMap())) =
            CampaignHelperInspection(official, output, s.bankItems[job.itemCode] ?: 0, signature, action, blocker, bill, s.bankItems, readings)
        if (official >= run.targetProgress || job.pendingDelivery != null) return result()
        require(s.queueCoverageComplete) { "Queue coverage incomplete" }
        val crew = run.helpers.mapNotNull { it.taskId }.toSet() + listOfNotNull(run.taskId)
        val work = ProgressionWorkContext(s.copy(queuedTasks = s.queuedTasks.filter { it.id !in crew }))
        require(work.understood && work.summaries.none { it.type == "campaign_run" } && job.allowedItems.none { work.producing(it).isNotEmpty() || work.consuming(it).isNotEmpty() }) {
            "Competing production/material work exists; do not duplicate or cancel it"
        }
        val actor = run.forHelper(job)
        val items = s.items.associateBy { it.code }
        actor.recipes.forEach { (code, approved) -> require(items[code]?.campaignRecipe() == approved) { "Helper recipe changed" } }
        val own = helper.bankState.reservations.all().find { it.owner == CampaignCommitments.owner(taskId) }?.items.orEmpty()
        val floors = ThresholdPlanner.reserves(configs.thresholds(), configs.thresholdSettings())
        val bank = s.bankItems.mapValues { (code, n) -> (minOf(n, (s.availableBank[code] ?: 0) + (own[code] ?: 0)) - (floors[code] ?: 0)).coerceAtLeast(0) }
        val bill = CampaignMaterials.plan(actor, job.deliveredUnits + availableOutput, null, inventory, bank, readings.mapValues { it.value.level })
        if (availableOutput > 0) {
            if (job.itemCode !in s.bankItems && s.bankItems.size >= s.bank.slots) return result(blocker = "No bank headroom for helper delivery", bill = bill)
            val tile = safe.walkingTarget(char, "bank") ?: return result(blocker = "No walking-only helper bank route", bill = bill)
            val quantity = minOf(availableOutput, job.quantity - job.deliveredUnits)
            return result(safe.atOrMove(char, tile, CampaignAction("deposit", items = mapOf(job.itemCode to quantity))), bill = bill)
        }
        if (job.actionAttempts >= job.maxActions || run.actionAttempts >= run.maxActions) return result(blocker = "Helper/shared action budget exhausted", bill = bill)
        if (actor.objectiveType == "crafting" && job.craftAttempts >= CampaignController.rootCraftLimit(actor))
            return result(blocker = "Helper output craft cap exhausted; never repeat an ambiguous craft", bill = bill)
        fun allowed(item: Item): Boolean = item.code in job.allowedItems && item.conditions.isEmpty() && item.craft?.let { c ->
            c.skill !in setOf("weaponcrafting", "gearcrafting", "jewelrycrafting") && settings.allowedTypes?.contains("craft") != false &&
                (CharacterUtils.getSkillLevel(char, requireNotNull(c.skill)) ?: 0) >= (c.level ?: 1)
        } == true
        if (stage != null) {
            val n = job.stages.indexOf(stage) + 1
            val now = readings.getValue(stage.skill).level
            if (stage.attempts >= stage.maxAttempts) return result(blocker = "Supplier stage $n (${stage.skill} → ${stage.targetLevel}) used all ${stage.maxAttempts} attempts before the official level; review instead of extending it", bill = bill)
            if (now < maxOf(stage.baselineLevel, stage.lastLevel ?: stage.baselineLevel)) return result(blocker = "Supplier stage $n: ${stage.skill} level regressed; review approval", bill = bill)
            // Gathering stages fill bags; stash only their own approved drops, never the hand-off output.
            val drops = (job.stages.filter { it.kind == "gather" }.flatMap { st -> s.resources.single { it.code == st.code }.drops.map { it.code } } +
                job.stages.filter { it.kind == "craft" }.map { it.code }).toSet() - job.itemCode
            if (char.inventory.sumOf { it.quantity } > char.inventoryMaxItems - 10) {
                val stash = inventory.filterKeys { it in drops }
                if (stash.isEmpty()) return result(blocker = "Supplier inventory full; no automatic cleanup", bill = bill)
                if (stash.keys.any { it !in s.bankItems } && s.bankItems.size + stash.keys.count { it !in s.bankItems } > s.bank.slots)
                    return result(blocker = "No bank headroom to stash supplier stage drops", bill = bill)
                val tile = safe.walkingTarget(char, "bank") ?: return result(blocker = "No walking-only supplier bank route", bill = bill)
                return result(safe.atOrMove(char, tile, CampaignAction("deposit", items = stash)), bill = bill)
            }
            if (stage.kind == "gather") {
                require(settings.allowedTypes?.contains("gather") != false) { "Supplier disallows gathering" }
                val node = requireNotNull(s.resources.singleOrNull { it.code == stage.code && it.code in job.allowedResources }) { "Supplier stage resource changed; review approval" }
                require(node.skill == stage.skill && s.events.none { it.content.code == node.code }) { "Supplier stage resource changed; review approval" }
                if (!CampaignLadders.gatherXp(node.level, now)) return result(blocker = "Supplier stage resource ${node.code} is outside its XP window at ${stage.skill} $now; review the ladder", bill = bill)
                val tile = safe.walkingTarget(char, "resource", node.code) ?: return result(blocker = "No supplier gathering route", bill = bill)
                return result(safe.atOrMove(char, tile, CampaignAction("gather", node.code, stageId = stage.id)), bill = bill)
            }
            val recipeItem = requireNotNull(items[stage.code]) { "Supplier stage recipe changed; review approval" }
            if (ProgressionPlanner.craftXp(recipeItem, now) <= 0) return result(blocker = "Supplier stage recipe ${stage.code} is outside its XP window; review the ladder", bill = bill)
        }
        val world = object : AcquisitionWorld {
            override suspend fun item(code: String) = items[code]?.takeIf { allowed(it) }
            override suspend fun resourcesDropping(code: String) = s.resources.filter { r -> r.code in job.allowedResources && r.drops.any { it.code == code } &&
                settings.allowedTypes?.contains("gather") != false && s.events.none { it.content.code == r.code } }
            override suspend fun monstersDropping(code: String) = emptyList<Monster>()
            override fun skillLevel(skill: String) = CharacterUtils.getSkillLevel(char, skill) ?: 0
            override fun canReach(contentType: String, code: String) = safe.walkingTarget(char, contentType, code) != null
            override suspend fun secondsPerKill(monsterCode: String): Double? = null
            override suspend fun owned(code: String) = when (code) {
                job.itemCode -> availableOutput
                stage?.takeIf { it.kind == "craft" }?.code -> 0
                else -> (inventory[code] ?: 0) + (bank[code] ?: 0)
            }
        }
        val production = if (stage != null) AcquisitionPlanner(world).plan(stage.code, 1)
            else AcquisitionPlanner(world).plan(job.itemCode, minOf(job.quantity - job.deliveredUnits, actor.rootYield))
        val next = (production as? AcquirePlan.Next)?.step ?: return result(blocker = (production as? AcquirePlan.Infeasible)?.reason ?: "No safe helper production step", bill = bill)
        val action = when (next) {
            is AcquireStep.Gather -> {
                require(next.resourceCode in job.allowedResources && settings.allowedTypes?.contains("gather") != false)
                if (char.inventory.sumOf { it.quantity } > char.inventoryMaxItems - 10) return result(blocker = "Helper inventory full; no automatic cleanup", bill = bill)
                val tile = safe.walkingTarget(char, "resource", next.resourceCode) ?: return result(blocker = "No helper gathering route", bill = bill)
                safe.atOrMove(char, tile, CampaignAction("gather", next.resourceCode))
            }
            is AcquireStep.Craft -> {
                val item = requireNotNull(items[next.itemCode])
                require(allowed(item)) { "Helper craft/skill not authorized" }
                val recipe = requireNotNull(item.campaignRecipe())
                val withdraw = recipe.ingredients.mapValues { (code, n) -> (n - (inventory[code] ?: 0)).coerceAtLeast(0) }.filterValues { it > 0 }
                require(withdraw.all { (code, n) -> n <= (bank[code] ?: 0) }) { "Helper inputs missing/reserved; no buying fallback" }
                val space = inventory.values.sum() + withdraw.values.sum()
                if (space > char.inventoryMaxItems - 4 || space - recipe.ingredients.values.sum() + recipe.yield > char.inventoryMaxItems - 4)
                    return result(blocker = "Helper inventory lacks headroom; clear it manually", bill = bill)
                val tile = if (withdraw.isEmpty()) safe.walkingTarget(char, "workshop", recipe.skill) else safe.walkingTarget(char, "bank")
                if (tile == null) return result(blocker = "No walking-only helper workshop/bank route", bill = bill)
                safe.atOrMove(char, tile, if (withdraw.isEmpty()) CampaignAction("craft", item.code,
                    stageId = stage?.takeIf { it.kind == "craft" && it.code == item.code }?.id) else CampaignAction("withdraw", items = withdraw, bankStock = s.bankItems))
            }
            is AcquireStep.Fight -> error("Combat is not approved for helpers")
        }
        return result(action, bill = bill)
    }
}
