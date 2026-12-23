package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
import com.artifactsmmo.core.offering.*
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.CampaignRun
import com.artifactsmmo.domain.progression.CampaignPhase
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.TypedConfigs

/** No legacy crafting fallback: that executor can auto-buy missing NPC ingredients. */
@OptIn(kotlin.time.ExperimentalTime::class)
class SafeCampaignOps(
    private val client: com.artifactsmmo.client.ArtifactsMMOClient,
    private val helper: ActionHelper,
    private val configs: TypedConfigs,
    private val capture: suspend () -> ProgressionSnapshot,
    private val clock: () -> Long = System::currentTimeMillis,
    advisor: CombatAdvisor? = null,
) : CampaignOps {
    private val advisor: CombatAdvisor = advisor ?: DefaultCombatAdvisor(helper)

    override suspend fun inspectHelper(run: CampaignRun, helper: com.artifactsmmo.domain.progression.CampaignHelper, taskId: Long) =
        SafeCampaignHelperOps(client, this, this.helper, configs, capture, clock).inspect(run, helper, taskId)

    override suspend fun inspect(run: CampaignRun, taskId: Long): CampaignInspection {
        afterStep(taskId)
        require(clock() < run.expiresAtMillis) { "Approval expired" }
        val s = capture()
        require(s.status.season.number == run.season && s.status.version == run.gameVersion) { "Season/version changed; reapprove after review" }
        val config = configs.progression()
        val floors = ThresholdPlanner.reserves(configs.thresholds(), configs.thresholdSettings())
        val own = helper.bankState.reservations.all().filter { it.owner == CampaignCommitments.owner(taskId) }
            .flatMap { it.items.entries }.groupBy { it.key }.mapValues { (_, rows) -> rows.sumOf { it.value } }
        val usableBank = s.bankItems.mapValues { (code, n) ->
            (minOf(n, (s.availableBank[code] ?: 0) + (own[code] ?: 0)) - (floors[code] ?: 0)).coerceAtLeast(0)
        }
        require(config.enabled && run.character !in config.excludedCharacters) { "Campaign preview disabled or character excluded" }
        val settings = s.characters.single { it.name == run.character }
        require(settings.enabled) { "Character disabled" }
        val achievement = s.achievements.single { it.code == run.achievement }
        val objective = achievement.objectives.orEmpty().single {
            it.type == run.objectiveType && it.target == run.target && it.total == run.objectiveTotal
        }
        val progress = if (achievement.isCompleted) objective.total else requireNotNull(objective.progress) { "Unknown official progress" }
        if (run.combat != null) return inspectCombat(run, s, settings, progress, usableBank, taskId)
        val char = helper.refreshCharacter(run.character)
        val training = run.training
        val officialXp = s.characters.single { c -> c.name == run.character }.xp
        val readings = (run.stages.map { it.skill } + listOfNotNull(training?.skill)).distinct().associateWith { skill ->
            SkillReading(requireNotNull(CharacterUtils.getSkillLevel(char, skill)) { "Unknown $skill level" },
                requireNotNull(officialXp[skill]) { "Unknown official $skill XP" }.also { require(it >= 0) { "Invalid skill XP" } })
        }
        val level = training?.let { readings.getValue(it.skill).level }
        val xp = training?.let { readings.getValue(it.skill).xp }
        // Stages run in approved order; any already satisfied by official levels are skipped.
        val stage = run.stages.firstOrNull { readings.getValue(it.skill).level < it.targetLevel }
        val isTraining = stage == null && training != null && requireNotNull(level) < training.targetLevel
        val inventory = char.inventory.filter { it.quantity > 0 && it.code.isNotEmpty() }.associate { it.code to it.quantity }
        val signature = buildString {
            append(progress); append("@${char.x},${char.y},${char.layer}")
            readings.toSortedMap().forEach { (skill, r) -> append("|$skill:${r.level}:${r.xp}") }
            run.allowedItems.sorted().forEach { append("|$it:${s.bankItems[it] ?: 0}:${inventory[it] ?: 0}") }
        }
        var bill: CampaignMaterialBill? = null
        fun result(action: CampaignAction? = null, blocker: String? = null) = CampaignInspection(progress, signature, action, blocker,
            phase = when {
                progress >= run.targetProgress -> CampaignPhase.VERIFYING
                stage != null -> CampaignPhase.PREREQUISITES
                action?.kind == "craft" && action.trainingCraft -> CampaignPhase.TRAINING
                action?.kind == "craft" && action.code == run.target -> CampaignPhase.OBJECTIVE
                else -> CampaignPhase.SOURCING
            }, skillLevel = level, skillXp = xp, bill = bill, bankStock = s.bankItems, skillReadings = readings)
        if (progress >= run.targetProgress) return result()
        if (run.objectiveType == "crafting" && run.rootCraftAttempts >= CampaignController.rootCraftLimit(run))
            return result(blocker = "Approved root-craft attempts exhausted without confirmed official credit; reconcile before sourcing or crafting again")
        if (stage != null) {
            val now = readings.getValue(stage.skill).level
            val n = run.stages.indexOf(stage) + 1
            if (stage.attempts >= stage.maxAttempts) return result(blocker = "Stage $n (${stage.skill} → ${stage.targetLevel}) used all ${stage.maxAttempts} attempts before the official level; review instead of extending it")
            if (now < maxOf(stage.baselineLevel, stage.lastLevel ?: stage.baselineLevel)) return result(blocker = "Stage $n: ${stage.skill} level regressed; review approval")
        }
        if (stage == null && run.helpers.any { it.status != com.artifactsmmo.domain.progression.CampaignHelperStatus.DELIVERED })
            return CampaignInspection(progress, signature, phase = CampaignPhase.WAITING_HELPERS, skillLevel = level, skillXp = xp,
                bankStock = s.bankItems, skillReadings = readings, waitingForHelpers = true)
        if (isTraining && training.craftAttempts >= training.maxCrafts) return result(blocker = "Training craft budget exhausted before the official unlock; review instead of extending it")
        if (stage == null && training != null && level!! < maxOf(training.baselineLevel, training.lastLevel ?: training.baselineLevel))
            return result(blocker = "Specialist level regressed; review approval")
        require(s.queueCoverageComplete) { "Queue coverage incomplete" }
        val crewTasks = run.helpers.mapNotNull { it.taskId }.toSet() + taskId
        val other = s.copy(queuedTasks = s.queuedTasks.filter { it.id !in crewTasks })
        val work = ProgressionWorkContext(other)
        require(work.understood) { "Unreadable queued work" }
        val crewItems = run.allowedItems + run.helpers.flatMap { it.allowedItems }
        val conflict = work.summaries.any { it.type == "campaign_run" } || crewItems.any { work.consuming(it).isNotEmpty() || work.producing(it).isNotEmpty() }
        require(!conflict) { "Related production or competing material consumer exists; review instead of duplicating it" }
        fun stock(code: String) = (usableBank[code] ?: 0) + (inventory[code] ?: 0)
        val items = s.items.associateBy { it.code }
        run.recipes.forEach { (code, approved) ->
            require(items[code]?.campaignRecipe() == approved) { "Recipe $code changed; review approval" }
        }
        if (run.recipes.isNotEmpty()) bill = CampaignMaterials.plan(run, progress, level, inventory, usableBank, readings.mapValues { it.value.level })
        fun craftAllowed(item: Item): Boolean {
            val craft = item.craft ?: return false
            val skill = craft.skill ?: return false
            return item.code in run.allowedItems && item.conditions.isEmpty() && settings.allowedTypes?.contains("craft") != false &&
                (CharacterUtils.getSkillLevel(char, skill) ?: 0) >= (craft.level ?: 1) &&
                (skill !in setOf("weaponcrafting", "gearcrafting", "jewelrycrafting") || config.equipmentCrafter == run.character)
        }
        val world = object : AcquisitionWorld {
            override suspend fun item(code: String): Item? = items[code]?.takeIf { craftAllowed(it) && run.helpers.none { h -> h.itemCode == code } }
            override suspend fun resourcesDropping(code: String): List<Resource> = s.resources.filter { r ->
                run.helpers.none { it.itemCode == code } && r.code in run.allowedResources && r.drops.any { it.code == code } && s.events.none { it.content.code == r.code }
            }
            override suspend fun monstersDropping(code: String): List<Monster> = emptyList()
            override fun skillLevel(skill: String) = CharacterUtils.getSkillLevel(char, skill) ?: 0
            override fun canReach(contentType: String, code: String) = walkingTarget(char, contentType, code) != null
            override suspend fun secondsPerKill(monsterCode: String): Double? = null
            override suspend fun owned(code: String) = stock(code)
        }
        val stageCraft = stage?.takeIf { it.kind == "craft" }
        val craftTarget = stageCraft?.code ?: if (isTraining) requireNotNull(training).recipeCode else run.target
        val next: AcquireStep = if (stage != null && stage.kind == "gather") {
            require(settings.allowedTypes?.contains("gather") != false) { "Character disallows gathering" }
            val node = requireNotNull(s.resources.singleOrNull { it.code == stage.code && it.code in run.allowedResources }) { "Stage resource changed; review approval" }
            require(node.skill == stage.skill && s.events.none { it.content.code == node.code }) { "Stage resource changed; review approval" }
            val now = readings.getValue(stage.skill).level
            if (!CampaignLadders.gatherXp(node.level, now)) return result(blocker = "Stage resource ${node.code} is outside its XP window at ${stage.skill} $now; review the ladder")
            AcquireStep.Gather(node.code, node.skill, node.drops.first().code)
        } else if (stageCraft == null && run.objectiveType == "gathering") {
            require(settings.allowedTypes?.contains("gather") != false) { "Character disallows gathering" }
            val resource = s.resources.filter { r -> r.code in run.allowedResources && r.drops.any { it.code == run.target } &&
                s.events.none { it.content.code == r.code } &&
                (CharacterUtils.getSkillLevel(char, r.skill) ?: 0) >= r.level && walkingTarget(char, "resource", r.code) != null }
                .minByOrNull { it.drops.first { it.code == run.target }.rate }
                ?: return result(blocker = "No safe walking-only ordinary gathering source")
            AcquireStep.Gather(resource.code, resource.skill, run.target)
        } else {
            val item = requireNotNull(items[craftTarget])
            require(craftAllowed(item)) { "Craft skill, role or item conditions changed" }
            if (isTraining) require(ProgressionPlanner.craftXp(item, requireNotNull(level)) > 0) { "Training recipe is outside its XP window" }
            if (stageCraft != null && ProgressionPlanner.craftXp(item, readings.getValue(stageCraft.skill).level) <= 0)
                return result(blocker = "Stage recipe ${item.code} is outside its XP window; review the ladder")
            val craft = requireNotNull(item.craft)
            if (!isTraining && stageCraft == null) require((craft.quantity ?: 1).coerceAtLeast(1) == run.rootYield) { "Recipe yield changed; review approval" }
            var missing: AcquireStep? = null
            for (ingredient in craft.items) {
                if (stock(ingredient.code) >= ingredient.quantity) continue
                when (val acquisition = AcquisitionPlanner(world).plan(ingredient.code, ingredient.quantity)) {
                    is AcquirePlan.Infeasible -> return result(blocker = acquisition.reason)
                    is AcquirePlan.Next -> { missing = acquisition.step; break }
                    AcquirePlan.Ready -> Unit
                }
            }
            missing ?: AcquireStep.Craft(craftTarget, requireNotNull(craft.skill), 1)
        }
        require(next !is AcquireStep.Fight) { "Combat is not approved" }
        val relevant = inventory.filterKeys { it in run.allowedItems }
        fun deposit(): CampaignInspection {
            if (relevant.isEmpty()) return result(blocker = "Inventory is occupied by non-campaign items; clear it manually")
            if (s.bankItems.size + relevant.keys.count { it !in s.bankItems } > s.bank.slots)
                return result(blocker = "Bank lacks headroom; expansion/deletion is not approved")
            val bank = walkingTarget(char, "bank") ?: return result(blocker = "No walking-only bank route")
            return result(atOrMove(char, bank, CampaignAction("deposit", items = relevant)))
        }
        when (next) {
            is AcquireStep.Gather -> {
                require(next.resourceCode in run.allowedResources && settings.allowedTypes?.contains("gather") != false)
                if (char.inventory.sumOf { it.quantity } > char.inventoryMaxItems - 10) return deposit()
                val tile = walkingTarget(char, "resource", next.resourceCode) ?: return result(blocker = "Gathering requires an unapproved route")
                return result(atOrMove(char, tile, CampaignAction("gather", next.resourceCode,
                    stageId = stage?.takeIf { it.kind == "gather" && it.code == next.resourceCode }?.id)))
            }
            is AcquireStep.Craft -> {
                val item = requireNotNull(items[next.itemCode])
                require(craftAllowed(item)) { "Intermediate recipe is not authorized" }
                val craft = requireNotNull(item.craft)
                // One craft action per step. Replan from stock after every result/ambiguous response.
                val needed = craft.items.groupBy { it.code }.mapValues { (_, rows) -> rows.sumOf { it.quantity } }
                val withdraw = needed.mapValues { (code, n) -> (n - (inventory[code] ?: 0)).coerceAtLeast(0) }.filterValues { it > 0 }
                if (withdraw.any { (code, n) -> (usableBank[code] ?: 0) < n }) return result(blocker = "Reserved, protected or missing inputs; NPC fallback is disabled")
                val space = char.inventory.sumOf { it.quantity } + withdraw.values.sum()
                if (space > char.inventoryMaxItems - 4 || space - needed.values.sum() + (craft.quantity ?: 1) > char.inventoryMaxItems - 4) return deposit()
                if (withdraw.isNotEmpty()) {
                    val bank = walkingTarget(char, "bank") ?: return result(blocker = "No walking-only bank route")
                    return result(atOrMove(char, bank, CampaignAction("withdraw", items = withdraw, bankStock = s.bankItems)))
                }
                val tile = walkingTarget(char, "workshop", next.skill) ?: return result(blocker = "No walking-only workshop route")
                return result(atOrMove(char, tile, CampaignAction("craft", item.code,
                    trainingCraft = isTraining && item.code == craftTarget,
                    stageId = stageCraft?.takeIf { item.code == craftTarget }?.id)))
            }
            is AcquireStep.Fight -> error("Combat is not approved")
        }
    }

    /**
     * Solo combat: freeze an owned-gear loadout once, equip it, rest to full HP, re-check the
     * predicted win rate, then fight. Never consumes food/potions, buys, crafts gear or changes monster.
     */
    private suspend fun inspectCombat(run: CampaignRun, s: ProgressionSnapshot, settings: com.artifactsmmo.domain.progression.ProgressionCharacter,
                                      progress: Int, usableBank: Map<String, Int>, taskId: Long): CampaignInspection {
        val combat = requireNotNull(run.combat)
        val char = helper.refreshCharacter(run.character)
        val inventory = char.inventory.filter { it.quantity > 0 && it.code.isNotEmpty() }.groupBy { it.code }.mapValues { (_, r) -> r.sumOf { it.quantity } }
        val slots = CampaignCombatPlanning.SLOTS.associateWith { CampaignCombatPlanning.equipped(char, it) }
        val signature = buildString {
            append(progress); append("@${char.x},${char.y},${char.layer}|hp:${char.hp}/${char.maxHp}|xp:${char.level}:${char.xp}|gold:${char.gold}")
            slots.forEach { (slot, code) -> append("|$slot=$code") }
            run.allowedItems.sorted().forEach { append("|$it:${s.bankItems[it] ?: 0}:${inventory[it] ?: 0}") }
        }
        fun result(action: CampaignAction? = null, blocker: String? = null, phase: CampaignPhase = CampaignPhase.FIGHTING, loadout: CombatLoadout? = null) =
            CampaignInspection(progress, signature, action, blocker, phase = if (progress >= run.targetProgress) CampaignPhase.VERIFYING else phase,
                bankStock = s.bankItems, combatLoadout = loadout)
        if (progress >= run.targetProgress) return result()
        val pct = { r: Double -> "${(r * 100).toInt()}%" }
        require(settings.allowedTypes?.contains("fight") != false) { "Character disallows fighting" }
        require(s.queueCoverageComplete) { "Queue coverage incomplete" }
        val work = ProgressionWorkContext(s.copy(queuedTasks = s.queuedTasks.filter { it.id != taskId }))
        require(work.understood && work.summaries.none { it.type == "campaign_run" } &&
            (run.allowedItems + run.target).none { work.producing(it).isNotEmpty() || work.consuming(it).isNotEmpty() }) {
            "Related queued work exists; review instead of duplicating it"
        }
        val monster = requireNotNull(s.monsters.singleOrNull { it.code == combat.monster }) { "Monster changed; review approval" }
        require(monster.type in CampaignCombatPlanning.SOLO_TYPES && s.events.none { it.content.code == monster.code }) { "Monster changed; review approval" }
        if (combat.fightsSinceProgress >= combat.maxFightsWithoutProgress)
            return result(blocker = "${combat.fightsSinceProgress} won fights without official progress; drop luck exceeded the approved bound")
        val loadout = combat.loadout ?: run {
            val plan = advisor.loadout(char, monster, usableBank) ?: return result(blocker = "No owned loadout found for ${monster.code}")
            if (plan.winRate < combat.minWinRate)
                return result(blocker = "Best owned gear wins ${pct(plan.winRate)} against ${monster.code}; plans need ${pct(combat.minWinRate)}. Level combat or make better gear first.")
            return result(phase = CampaignPhase.EQUIPPING, loadout = plan)
        }
        val full = char.inventory.sumOf { it.quantity } > char.inventoryMaxItems - 5
        for ((slot, want) in loadout) {
            val have = slots.getValue(slot)
            if (want == have) continue
            if (want.isEmpty()) return result(CampaignAction("unequip", slot = slot), phase = CampaignPhase.EQUIPPING)
            if ((inventory[want] ?: 0) > 0) {
                if (full && have.isNotEmpty()) return result(blocker = "Inventory too full to swap gear; clear it manually")
                return result(CampaignAction("equip", want, slot = slot), phase = CampaignPhase.EQUIPPING)
            }
            if ((usableBank[want] ?: 0) < 1) return result(blocker = "Approved gear $want for $slot is no longer available; review instead of substituting")
            if (full) return result(blocker = "Inventory too full to withdraw gear; clear it manually")
            val bank = walkingTarget(char, "bank") ?: return result(blocker = "No walking-only bank route")
            return result(atOrMove(char, bank, CampaignAction("withdraw", items = mapOf(want to 1), bankStock = s.bankItems)), phase = CampaignPhase.EQUIPPING)
        }
        if (full) {
            val stash = inventory.filterKeys { it in run.allowedItems }
            if (stash.isEmpty()) return result(blocker = "Inventory full; no automatic cleanup")
            if (stash.keys.count { it !in s.bankItems } + s.bankItems.size > s.bank.slots) return result(blocker = "No bank headroom for drops")
            val bank = walkingTarget(char, "bank") ?: return result(blocker = "No walking-only bank route")
            return result(atOrMove(char, bank, CampaignAction("deposit", items = stash)))
        }
        if (char.hp < char.maxHp) return result(CampaignAction("rest"), phase = CampaignPhase.RESTING)
        val rate = advisor.winRate(char, monster)
        if (rate < combat.minWinRate) return result(blocker = "Predicted win rate is ${pct(rate)} against ${monster.code}; plans need ${pct(combat.minWinRate)}")
        val tile = walkingTarget(char, "monster", monster.code) ?: return result(blocker = "No walking-only route to ${monster.code}")
        return result(atOrMove(char, tile, CampaignAction("fight", monster.code)))
    }

    /** Re-check destination/action identity. No teleport, transition, purchase, consumable or cleanup fallback. */
    override suspend fun perform(run: CampaignRun, action: CampaignAction) {
        val char = helper.refreshCharacter(run.character)
        when (action.kind) {
            "move" -> {
                val graph = requireNotNull(helper.contentCache.regionGraph)
                require(char.layer == action.layer && graph.walkDistance(TilePos(char.x, char.y, char.layer), TilePos(action.x, action.y, action.layer)) != null)
                val response = client.actions.move(run.character, action.x, action.y)
                helper.waitForCooldown(response.cooldown.expiration)
            }
            "gather" -> {
                require(action.code in run.allowedResources)
                require(atContent(char, "resource", action.code))
                helper.gather(run.character)
            }
            "craft" -> {
                require(action.code in run.allowedItems)
                val item = helper.contentCache.getItem(action.code)
                run.recipes[action.code]?.let { require(item.campaignRecipe() == it) { "Recipe changed before dispatch; review approval" } }
                require(item.conditions.isEmpty() && atContent(char, "workshop", requireNotNull(item.craft?.skill)))
                helper.craft(run.character, action.code, 1)
            }
            "equip", "unequip" -> {
                val loadout = requireNotNull(run.combat?.loadout) { "No approved loadout" }
                require(loadout[action.slot] == (if (action.kind == "equip") action.code else "")) { "Gear change outside the frozen loadout" }
                if (action.kind == "equip") helper.equip(run.character, action.code, action.slot) else helper.unequip(run.character, action.slot)
            }
            "rest" -> {
                require(run.combat != null)
                helper.rest(run.character)
            }
            "fight" -> {
                val combat = requireNotNull(run.combat)
                require(action.code == combat.monster && atContent(char, "monster", combat.monster) && char.hp >= char.maxHp) { "Fight preconditions changed" }
                val outcome = helper.fight(run.character).fight
                check(outcome.result == "win") { "Lost a fight against ${combat.monster}; stopped for review" }
            }
            "withdraw", "deposit" -> {
                val gear = run.combat?.loadout?.values.orEmpty().filter { it.isNotEmpty() }.toSet()
                require(atContent(char, "bank", null) && action.items.isNotEmpty() && action.items.all {
                    it.value > 0 && (it.key in run.allowedItems || (action.kind == "withdraw" && it.key in gear && it.value == 1))
                })
                val rows = action.items.map { SimpleItem(it.key, it.value) }
                if (action.kind == "withdraw") {
                    val id = requireNotNull(run.taskId)
                    val billClaim = helper.bankState.reservations.all().find { it.owner == CampaignCommitments.owner(id) }
                    if (billClaim != null) {
                        require(action.items.all { (code, n) -> (billClaim.items[code] ?: 0) >= n }) { "Withdrawal is outside the material commitment" }
                    } else {
                        val granted = helper.bankState.reservations.reserve("campaign:$id", setOf(run.character), action.items, action.bankStock)
                        require(granted == action.items) { "Another plan reserved these inputs" }
                    }
                    val response = client.bank.withdrawItems(run.character, rows)
                    helper.waitForCooldown(response.cooldown.expiration)
                } else {
                    val response = client.bank.depositItems(run.character, rows)
                    helper.waitForCooldown(response.cooldown.expiration)
                }
            }
            else -> error("Unapproved campaign action")
        }
    }

    override fun afterStep(taskId: Long) { helper.bankState.release("campaign:$taskId") }
    override fun release(taskId: Long) {
        afterStep(taskId)
        helper.bankState.release(CampaignCommitments.owner(taskId))
    }

    internal fun walkingTarget(char: Character, type: String, code: String? = null): MapInfo? {
        val graph = helper.contentCache.regionGraph ?: return null
        val from = TilePos(char.x, char.y, char.layer)
        return graph.walkDistances(from).entries.mapNotNull { (pos, distance) ->
            graph.tile(pos)?.takeIf { it.interactions.content?.let { c -> c.type == type && (code == null || c.code == code) } == true &&
                it.interactions.transition == null && it.access.type == "standard" && it.access.conditions.isNullOrEmpty() }?.let { it to distance }
        }.minByOrNull { it.second }?.first
    }

    private fun atContent(char: Character, type: String, code: String?): Boolean =
        helper.contentCache.regionGraph?.tile(TilePos(char.x, char.y, char.layer))?.let { tile ->
            tile.interactions.transition == null && tile.access.type == "standard" && tile.access.conditions.isNullOrEmpty() &&
                tile.interactions.content?.let { it.type == type && (code == null || it.code == code) } == true
        } == true

    internal fun atOrMove(char: Character, tile: MapInfo, action: CampaignAction) =
        if (char.x == tile.x && char.y == tile.y && char.layer == tile.layer) action
        else CampaignAction("move", x = tile.x, y = tile.y, layer = tile.layer)
}
