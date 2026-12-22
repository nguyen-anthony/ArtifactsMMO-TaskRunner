package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.QueuedTask
import kotlin.math.ceil
import kotlin.math.sqrt

/** Captured input only. Planning has no client, queue, config store, or action callback. */
data class ProgressionSnapshot(
    val capturedAtMillis: Long,
    val status: GameStatus,
    val achievements: List<Achievement>,
    val characters: List<ProgressionCharacter>,
    val items: List<Item>,
    val resources: List<Resource>,
    val monsters: List<Monster>,
    val events: List<EventDefinition>,
    val npcItems: List<NPCItem>,
    val bank: Bank,
    val bankItems: Map<String, Int>,
    val availableBank: Map<String, Int>,
    val activeEventCodes: Set<String> = emptySet(),
    val pendingItems: Map<String, Int> = emptyMap(),
    val queuedTasks: List<QueuedTask> = emptyList(),
    val queueCoverageComplete: Boolean = true,
    val offerings: Map<String, CharacterSeasonalOfferings> = emptyMap(),
    val activeEvents: List<ProgressionEventWindow> = emptyList(),
    val captureWarnings: List<String> = emptyList(),
    val campaignRuns: List<com.artifactsmmo.domain.progression.CampaignRun> = emptyList(),
)

/** Conservative first milestone: bounded next-work proposals, not an executable season plan. */
class ProgressionPlanner {
    fun plan(s: ProgressionSnapshot, config: ProgressionConfig): ProgressionPlan {
        config.validate()
        require(s.achievements.isNotEmpty()) { "achievement catalog is empty" }
        require(s.achievements.map { it.code }.distinct().size == s.achievements.size) { "duplicate achievements" }
        require(s.achievements.all { it.points?.let { p -> p >= 0 } == true && !it.objectives.isNullOrEmpty() }) {
            "achievement definitions are incomplete"
        }
        val roster = s.characters.map { it.name }.toSet()
        require(listOfNotNull(config.equipmentCrafter, config.leadCook, config.leadAlchemist).all { it in roster }) {
            "a configured role holder is not in the current roster"
        }
        require(config.excludedCharacters.all { it in roster }) { "an excluded character is not in the current roster" }
        val items = s.items.associateBy { it.code }
        val work = ProgressionWorkContext(s)
        val workers = s.characters.filter { it.enabled && it.name !in config.excludedCharacters }
        val warnings = mutableListOf(
            "Dry run only: no tasks, purchases, transfers, reservations, or game actions are created.",
            "Combat safety, route/item gates, daily feasibility and raid credit still require validation.",
            "Stock excludes pending rewards and other characters' equipment. Proposals are bounded next steps, not a complete material bill.",
            "Account reads are sequential, not atomic; running workers may change stock/progress during capture. Revalidate before any future execution.",
        )
        warnings += s.captureWarnings
        if (!s.queueCoverageComplete || !work.understood) warnings +=
            "Queue coverage is incomplete or contains unreadable task specifications. Unmatched work is review-only; existing output is never counted as stock."
        if (config.equipmentCrafter == null) warnings += "Select an equipment crafter to plan equipment crafting and training."
        if (workers.isEmpty()) warnings += "No enabled, non-excluded characters are available."
        if (s.pendingItems.isNotEmpty()) warnings += "Pending items must be claimed before use; they are not counted as available stock."
        if (s.achievements.any { a -> !a.isCompleted && a.objectives.orEmpty().any { it.progress == null } }) {
            warnings += "Some objective progress is unknown. Unknown progress is never treated as zero."
        }

        fun owned(code: String): Int = (s.bankItems[code] ?: 0) + s.characters.sumOf {
            (it.inventory[code] ?: 0) + (it.equipped[code] ?: 0)
        }
        val proposals = mutableListOf<ProgressionRecommendation>()
        fun add(r: ProgressionRecommendation) { proposals += r }
        fun allows(c: ProgressionCharacter, type: String) = c.allowedTypes?.contains(type) != false
        fun candidates(skill: String, level: Int, type: String): List<ProgressionCharacter> {
            val eligible = workers.filter { (it.levels[skill] ?: 0) >= level && allows(it, type) }
            return if (skill in EQUIPMENT_SKILLS) eligible.filter { it.name == config.equipmentCrafter } else eligible
        }
        fun actor(skill: String, level: Int, type: String): ProgressionCharacter? = candidates(skill, level, type)
            .minWithOrNull(compareBy<ProgressionCharacter> { it.levels[skill] ?: 0 }.thenBy { it.name })
        fun sourceState(code: String): GoalStatus {
            val event = s.events.firstOrNull { it.content.code == code }
            return if (event != null && event.code !in s.activeEventCodes) GoalStatus.WAITING_EVENT else GoalStatus.PROPOSED
        }
        fun eventPrerequisites(code: String): List<String> = s.events.firstOrNull { it.content.code == code }
            ?.let { listOf("Event ${it.code} must be active with enough time for preparation and travel.") }.orEmpty()

        fun train(skill: String, required: Int, ids: List<String>): ProgressionRecommendation? {
            val learner = if (skill in EQUIPMENT_SKILLS) workers.firstOrNull { it.name == config.equipmentCrafter }
                else workers.filter { allows(it, "craft") || allows(it, "gather") }
                    .maxWithOrNull(compareBy<ProgressionCharacter> { it.levels[skill] ?: 0 }.thenBy { it.name })
            learner ?: return null
            val current = learner.levels[skill] ?: return null
            if (current >= required) return null
            val next = s.items.mapNotNull { it.craft?.takeIf { c -> c.skill == skill }?.level }
                .plus(s.resources.filter { it.skill == skill }.map { it.level })
                .filter { it in (current + 1)..required }.minOrNull() ?: required
            val recipe = s.items.filter { i -> i.craft?.let { c ->
                c.skill == skill && c.level?.let { l -> l <= current && current - l <= 10 } == true &&
                    c.items.isNotEmpty() && c.items.none { it.code == "wooden_stick" }
            } == true }.maxWithOrNull(compareBy<Item> { i ->
                val c = i.craft!!
                if (c.items.all { (s.availableBank[it.code] ?: 0) + (learner.inventory[it.code] ?: 0) >= it.quantity }) 1 else 0
            }.thenBy { craftXp(it, current).toDouble() / it.craft!!.items.sumOf { ingredient -> ingredient.quantity }.coerceAtLeast(1) }
                .thenBy { it.code })
            val resource = s.resources.filter { it.skill == skill && it.level <= current && current - it.level <= 10 && sourceState(it.code) != GoalStatus.WAITING_EVENT }
                .maxByOrNull { it.level }
            val canCraft = allows(learner, "craft")
            val canGather = allows(learner, "gather")
            if (recipe != null && canCraft && (skill !in GATHERING_SKILLS || skill == "alchemy" || resource == null)) {
                return ProgressionRecommendation(learner.name, "train_craft", recipe.code, skill,
                    quantity = 25 * (recipe.craft?.quantity ?: 1).coerceAtLeast(1), targetLevel = next, goalIds = ids, priority = 45,
                    reason = "Raise $skill from $current toward the next unlock at $next (needed up to $required). Use bounded training batches and re-evaluate XP and inputs.",
                    prerequisites = listOf("Source recipe inputs; protect useful outputs before recycling.", "XP estimate: ${craftXp(recipe, current)} per craft without wisdom or favor; not a fixed leveling bill."))
            }
            if (resource != null && canGather) return ProgressionRecommendation(learner.name, "train_gather", resource.code, skill,
                quantity = 100, targetLevel = next, goalIds = ids, priority = 45,
                quantityTarget = "gathering actions",
                reason = "Raise $skill from $current toward $next to unlock required content (needed up to $required).",
                prerequisites = listOf("Validate route, tool availability, and XP window."))
            return null
        }

        // Recursively find one leaf of a material shortage. Root achievement crafts never
        // disappear because a finished item happens to be owned (provenance matters).
        fun acquire(code: String, quantity: Int, ids: List<String>, path: Set<String> = emptySet()): ProgressionRecommendation? {
            if (code in path || path.size >= 12) return null
            val item = items[code]
            val craft = item?.craft
            val craftSkill = craft?.skill
            val craftLevel = craft?.level
            if (craft != null && craftSkill != null && craftLevel != null && craft.items.isNotEmpty()) {
                val c = actor(craftSkill, craftLevel, "craft")
                if (c == null) return train(craftSkill, craftLevel, ids)
                // quantity is the deficit already computed by the parent; don't subtract stock twice.
                val need = quantity
                val batches = ceil(need.toDouble() / (craft.quantity ?: 1).coerceAtLeast(1)).toInt().coerceAtMost(25)
                for (ingredient in craft.items) {
                    val shortage = ingredient.quantity * batches - (s.availableBank[ingredient.code] ?: 0) - (c.inventory[ingredient.code] ?: 0)
                    if (shortage > 0) return acquire(ingredient.code, shortage, ids, path + code)
                }
                return ProgressionRecommendation(action = "craft", code = code, skill = craft.skill,
                    quantity = batches * (craft.quantity ?: 1).coerceAtLeast(1), goalIds = ids,
                    reason = "Produce $code for a required material/consumable shortage.",
                    prerequisites = listOf("Validate workshop route, inventory capacity, and input reservations."))
            }
            val resource = s.resources.filter { r -> r.drops.any { it.code == code } }
                .sortedWith(compareBy<Resource> { sourceState(it.code) == GoalStatus.WAITING_EVENT }
                    .thenBy { r -> r.drops.first { it.code == code }.rate }.thenBy { it.level })
                .firstOrNull { candidates(it.skill, it.level, "gather").isNotEmpty() }
            if (resource != null) return ProgressionRecommendation(action = "gather", code = resource.code, skill = resource.skill,
                quantity = quantity.coerceAtMost(1_000), goalIds = ids, status = sourceState(resource.code),
                reason = "Acquire $quantity more $code; stop on available stock, not estimated action count.",
                quantityTarget = code,
                prerequisites = eventPrerequisites(resource.code) + "Validate route and tool; random yield is not guaranteed.")
            val node = s.resources.firstOrNull { r -> r.drops.any { it.code == code } }
            if (node != null) return train(node.skill, node.level, ids)
            val monster = s.monsters.filter { m -> m.drops.any { it.code == code } }
                .minWithOrNull(compareBy<Monster> { sourceState(it.code) == GoalStatus.WAITING_EVENT }
                    .thenBy { it.drops.first { drop -> drop.code == code }.rate }.thenBy { it.level })
            if (monster != null) return ProgressionRecommendation(action = "fight", code = monster.code, skill = "combat",
                quantity = quantity.coerceAtMost(1_000), goalIds = ids,
                status = if (sourceState(monster.code) == GoalStatus.WAITING_EVENT) GoalStatus.WAITING_EVENT else GoalStatus.NEEDS_REVIEW,
                reason = "Acquire $code from ${monster.code}; choose a safe loadout/party before execution.",
                quantityTarget = code,
                prerequisites = eventPrerequisites(monster.code) + "Combat simulation, party allocation, route and consumable validation required.")
            return if (s.npcItems.any { it.code == code && it.buyPrice != null } || item?.tradeable == true)
                ProgressionRecommendation(action = "purchase_review", code = code, quantity = quantity, goalIds = ids,
                    status = GoalStatus.NEEDS_REVIEW, reason = "Review NPC/GE sourcing for $code. Campaign spending is disabled.",
                    prerequisites = listOf("An approved price cap, shared gold/currency budget and accessible seller are required.")) else null
        }

        val goals = s.achievements.flatMap { achievement -> achievement.objectives.orEmpty().map { o ->
            val id = goalId(s.status.season.number, achievement.code, o)
            require(o.total > 0 && o.progress?.let { it >= 0 } != false) { "invalid objective $id" }
            val progress = if (achievement.isCompleted) o.total else o.progress
            val remaining = progress?.let { (o.total - it).coerceAtLeast(0) }
            val goalWork = when (o.type) {
                "crafting", "gathering", "combat_kill" -> {
                    val source = when (o.type) {
                        "gathering" -> s.resources.filter { r -> r.drops.any { it.code == o.target } }.map { it.code }
                        else -> listOfNotNull(o.target)
                    }
                    source.flatMap { code -> work.matching(ProgressionRecommendation(action = when (o.type) {
                        "crafting" -> "craft"; "gathering" -> "gather"; else -> "fight"
                    }, code = code, reason = "Existing achievement work", requiresActionCredit = true)) }.distinct()
                }
                else -> emptyList()
            }
            val before = proposals.size
            var detail = ""
            var state = GoalStatus.BLOCKED
            when {
                remaining == 0 -> { state = GoalStatus.COMPLETE; detail = "Official objective satisfied; no work proposed." }
                remaining == null -> { state = GoalStatus.UNKNOWN; detail = "Official progress missing; refresh before planning work." }
                goalWork.isNotEmpty() -> {
                    state = GoalStatus.WAITING_WORK
                    detail = "Related work ${goalWork.joinToString { "#$it" }} already exists. Wait and recheck official progress; no output or credit is promised."
                }
                else -> {
                    val target = o.target
                    val ids = listOf(id)
                    when (o.type) {
                        "gathering" -> {
                            val resource = s.resources.filter { r -> r.drops.any { it.code == target } }
                                .sortedWith(compareBy<Resource> { sourceState(it.code) == GoalStatus.WAITING_EVENT }
                                    .thenBy { r -> r.drops.first { it.code == target }.rate }.thenBy { it.level })
                                .firstOrNull { candidates(it.skill, it.level, "gather").isNotEmpty() }
                            if (resource != null) add(ProgressionRecommendation(action = "gather", code = resource.code, skill = resource.skill,
                                quantity = remaining.coerceAtMost(1_000), goalIds = ids, status = sourceState(resource.code),
                                reason = "Gather $remaining more $target for lifetime achievement progress; owning or buying it does not count.",
                                quantityTarget = target,
                                requiresActionCredit = true,
                                prerequisites = eventPrerequisites(resource.code) + "Validate route, capacity and tool availability."))
                            else s.resources.firstOrNull { r -> r.drops.any { it.code == target } }?.let { train(it.skill, it.level, ids)?.let(::add) }
                        }
                        "crafting" -> {
                            val item = items[target]
                            val c = item?.craft
                            val craftSkill = c?.skill
                            val craftLevel = c?.level
                            if (c != null && craftSkill != null && craftLevel != null && c.items.isNotEmpty()) {
                                val crafter = actor(craftSkill, craftLevel, "craft")
                                if (crafter == null) train(craftSkill, craftLevel, ids)?.let(::add)
                                else {
                                    val batches = ceil(remaining.toDouble() / (c.quantity ?: 1).coerceAtLeast(1)).toInt().coerceAtMost(25)
                                    val missing = c.items.firstOrNull { (s.availableBank[it.code] ?: 0) + (crafter.inventory[it.code] ?: 0) < it.quantity * batches }
                                    if (missing != null) acquire(missing.code, missing.quantity * batches - (s.availableBank[missing.code] ?: 0) - (crafter.inventory[missing.code] ?: 0), ids)?.let(::add)
                                    else add(ProgressionRecommendation(action = "craft", code = item.code, skill = c.skill,
                                        quantity = batches * (c.quantity ?: 1).coerceAtLeast(1), goalIds = ids, priority = 40,
                                        reason = "Craft $remaining more ${item.code}; already-owned output does not satisfy the crafting objective.",
                                        requiresActionCredit = true,
                                        prerequisites = listOf("Validate workshop, input reservations, and inventory capacity.")))
                                }
                            }
                        }
                        "combat_kill", "combat_drop" -> {
                            val m = if (o.type == "combat_kill") monstersByCode(s)[target] else s.monsters
                                .filter { monster -> monster.drops.any { it.code == target } }
                                .minWithOrNull(compareBy<Monster> { sourceState(it.code) == GoalStatus.WAITING_EVENT }
                                    .thenBy { monster -> monster.drops.first { it.code == target }.rate }.thenBy { it.level })
                            if (m != null) add(ProgressionRecommendation(action = if (m.type == "raid_boss") "raid_review" else "fight", code = m.code,
                                skill = "combat", quantity = remaining.coerceAtMost(1_000), goalIds = ids, priority = 35,
                                status = if (sourceState(m.code) == GoalStatus.WAITING_EVENT) GoalStatus.WAITING_EVENT else GoalStatus.NEEDS_REVIEW,
                                reason = "Advance ${o.type} for ${target ?: "account"}; expected drops are not stop conditions.",
                                quantityTarget = if (o.type == "combat_kill") "kills" else target,
                                requiresActionCredit = true,
                                prerequisites = eventPrerequisites(m.code) + "Validate combat safety, party/raid rules, route, food and potions."))
                        }
                        "favor", "task", "recycling", "combat_level" -> add(ProgressionRecommendation(
                            action = when (o.type) { "favor" -> "offering_review"; "task" -> "task_master"; "recycling" -> "recycle_review"; else -> "combat_training_review" },
                            code = target ?: "account", quantity = remaining, goalIds = ids, priority = if (o.type == "favor") 60 else 30,
                            status = GoalStatus.NEEDS_REVIEW,
                            reason = "${o.type}: $remaining remaining on official account progress.",
                            prerequisites = listOf(when (o.type) {
                                "favor" -> "Choose feasible daily brackets; at most three completions per character per UTC day."
                                "task" -> "Choose task type and protect completion/cancellation materials."
                                "recycling" -> "Protect useful gear and use approved surplus; no permanent deletion."
                                else -> "Choose safe XP-eligible fights, not a level-only monster assumption."
                            })))
                        "use" -> if (target != null) {
                            val qty = (s.availableBank[target] ?: 0) + workers.sumOf { it.inventory[target] ?: 0 }
                            if (qty <= 0) acquire(target, remaining.coerceAtMost(100), ids)?.let(::add)
                            else add(ProgressionRecommendation(action = "use_review", code = target, quantity = minOf(qty, remaining), goalIds = ids,
                                status = GoalStatus.NEEDS_REVIEW, reason = "Use $target on useful healing/travel actions; owning it does not advance use progress.",
                                prerequisites = listOf("Validate item conditions and choose a useful recipient/trip.")))
                        }
                        "npc_buy", "npc_sell" -> add(ProgressionRecommendation(action = "${o.type}_review", code = target ?: "unknown", quantity = remaining,
                            goalIds = ids, status = GoalStatus.NEEDS_REVIEW,
                            reason = "Perform the required NPC transaction; a GE transaction does not count. Spending requires approval.",
                            prerequisites = s.npcItems.filter { it.code == target }.map { "${it.npc}: currency ${it.currency}, buy ${it.buyPrice ?: "—"}, sell ${it.sellPrice ?: "—"}; verify stock, access and event window." }))
                        else -> { state = GoalStatus.UNKNOWN; detail = "Unsupported objective type '${o.type}'; no automatic completion assumption." }
                    }
                    if (proposals.size > before) {
                        val proposal = proposals.last()
                        state = proposal.status
                        detail = proposal.reason
                    } else if (detail.isEmpty()) detail = "No qualified source/role or XP-eligible training recipe is available in this snapshot."
                }
            }
            ProgressionGoal(id, achievement.code, achievement.name, achievement.points!!, o.type, o.target,
                o.total, progress, remaining, o.target?.let(::owned) ?: 0, state, detail,
                existingTaskIds = if (state == GoalStatus.WAITING_WORK) goalWork else emptyList())
        } }
        require(goals.map { it.id }.distinct().size == goals.size) { "duplicate objective identities" }

        // Coalesce overlapping objectives (100/1000 tasks, repeated boss kills, shared leaves).
        // This is a next-batch preview, not an aggregate full-campaign reservation ledger.
        val merged = proposals.groupBy { listOf(it.action, it.code, it.character, it.quantityTarget, it.requiresActionCredit) }.values.map { group ->
            val first = group.maxBy { it.priority }
            first.copy(goalIds = group.flatMap { it.goalIds }.distinct(), quantity = group.mapNotNull { it.quantity }.maxOrNull(),
                targetLevel = group.mapNotNull { it.targetLevel }.maxOrNull(), prerequisites = group.flatMap { it.prerequisites }.distinct())
        }.sortedWith(compareByDescending<ProgressionRecommendation> { it.priority }.thenBy { it.code })
        val used = mutableSetOf<String>()
        val bankLeft = s.availableBank.toMutableMap()
        val assigned = merged.map { r ->
            val existing = work.matching(r)
            if (existing.isNotEmpty()) return@map r.copy(character = null, status = GoalStatus.WAITING_WORK,
                existingTaskIds = existing, blockers = listOf(ProgressionBlocker.EXISTING_WORK),
                prerequisites = r.prerequisites + "Related work already exists: ${existing.joinToString { "#$it" }}. Wait and re-evaluate actual progress; completion/output is not guaranteed.")
            if (!s.queueCoverageComplete || !work.understood) return@map r.copy(character = null, status = GoalStatus.NEEDS_REVIEW,
                blockers = listOf(ProgressionBlocker.UNKNOWN_DATA),
                prerequisites = r.prerequisites + "Reconcile complete queue coverage before proposing additional work.")
            if (r.status == GoalStatus.WAITING_EVENT || r.status == GoalStatus.NEEDS_REVIEW) return@map r
            val type = when (r.action) { "train_craft" -> "craft"; "train_gather" -> "gather"; else -> r.action }
            val skill = r.skill
            val required = when (type) { "craft" -> items[r.code]?.craft?.level ?: 1; "gather" -> s.resources.firstOrNull { it.code == r.code }?.level ?: 1; else -> 1 }
            val eligible = if (r.character != null) workers.filter { it.name == r.character }
                else if (skill != null) candidates(skill, required, type) else workers.filter { allows(it, type) }
            val minimum = eligible.minOfOrNull { it.levels[skill] ?: 1 } ?: 1
            val lead = when (skill) { "cooking" -> config.leadCook; "alchemy" -> config.leadAlchemist; else -> null }
            val chosen = eligible.filter { it.name !in used }.minWithOrNull(compareBy<ProgressionCharacter> {
                ((it.levels[skill] ?: 1) - minimum - config.levelSpread).coerceAtLeast(0)
            }.thenBy { if (it.name == lead) 0 else 1 }.thenBy { it.levels[skill] ?: 1 }.thenBy { it.name })
            if (chosen == null) return@map r.copy(character = null, status = GoalStatus.BLOCKED,
                prerequisites = r.prerequisites + "No unused qualified character in this preview; revisit after other proposed work.")
            if (type == "craft" && r.action == "craft") {
                val craft = items[r.code]?.craft!!
                val batches = ceil((r.quantity ?: 1).toDouble() / (craft.quantity ?: 1).coerceAtLeast(1)).toInt()
                if (craft.items.any { (bankLeft[it.code] ?: 0) + (chosen.inventory[it.code] ?: 0) < it.quantity * batches }) {
                    return@map r.copy(status = GoalStatus.BLOCKED, prerequisites = r.prerequisites + "Inputs are unavailable or already allocated to another proposal in this preview.")
                }
                craft.items.forEach { ingredient ->
                    val fromBank = (ingredient.quantity * batches - (chosen.inventory[ingredient.code] ?: 0)).coerceAtLeast(0)
                    bankLeft[ingredient.code] = (bankLeft[ingredient.code] ?: 0) - fromBank
                }
            }
            used += chosen.name
            r.copy(character = chosen.name, prerequisites = r.prerequisites + listOfNotNull(chosen.currentTaskId?.let {
                "Existing task $it (${chosen.currentTaskType}, priority ${chosen.currentTaskPriority}) stays unchanged; proposal priority ${r.priority}."
            }))
        }
        val completed = s.achievements.filter { it.isCompleted }
        val points = completed.sumOf { it.points!! }
        val reconciledGoals = goals.map { goal ->
            val linked = assigned.filter { goal.id in it.goalIds }
            if (linked.isEmpty() || goal.status == GoalStatus.COMPLETE || goal.status == GoalStatus.UNKNOWN) goal
            else {
                val next = linked.firstOrNull { it.status == GoalStatus.PROPOSED } ?: linked.first()
                goal.copy(status = next.status, detail = next.reason +
                    if (next.status == GoalStatus.BLOCKED) " ${next.prerequisites.lastOrNull().orEmpty()}" else "")
            }
        }
        val plan = ProgressionPlan(s.capturedAtMillis, s.status.season.number, s.status.season.name, s.status.version,
            points, s.achievements.sumOf { it.points!! }, completed.size, s.achievements.size,
            completed.size == s.achievements.size, s.characters, reconciledGoals, if (completed.size == s.achievements.size) emptyList() else assigned,
            s.bank.slots, s.bankItems.count { it.value > 0 }, s.bank.gold, s.bank.nextExpansionCost,
            warnings + if (s.bank.slots - s.bankItems.count { it.value > 0 } < 10) listOf("Bank headroom is below ten item codes. Review expansion/cleanup; no gold is spent by this planner.") else emptyList(),
            existingWork = work.summaries, queueCoverageComplete = s.queueCoverageComplete && work.understood,
            activeEvents = s.activeEvents)
        return ProgressionPlanDetails(s, config, work).enrich(plan)
    }

    private fun monstersByCode(s: ProgressionSnapshot) = s.monsters.associateBy { it.code }

    companion object {
        /** Definition identity survives ordering/progress changes but never crosses seasons. */
        internal fun goalId(season: Int, achievement: String, objective: AchievementObjective): String =
            listOf("season:$season", achievement, objective.type, objective.target ?: "", objective.total.toString())
                .joinToString("/") { "${it.length}:$it" }
        private val EQUIPMENT_SKILLS = setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")
        private val GATHERING_SKILLS = setOf("mining", "woodcutting", "fishing", "alchemy")

        /** Current documented Season 9 per-craft XP, without wisdom/favor. */
        fun craftXp(item: Item, level: Int): Int {
            val c = item.craft ?: return 0
            val required = c.level ?: return 0
            if (level < required || level - required > 10 || level <= 0) return 0
            val (base, coefficient) = when {
                required < 5 -> 50 to 25; required < 10 -> 100 to 30; required < 15 -> 200 to 35
                required < 20 -> 325 to 40; required < 25 -> 450 to 45; required < 30 -> 550 to 50
                required < 35 -> 650 to 55; required < 40 -> 750 to 60; required < 45 -> 850 to 65
                else -> 1000 to 70
            }
            val multiplier = if (c.skill in setOf("mining", "woodcutting")) 0.1
                else (0.2832 + 0.2171 * sqrt(c.items.sumOf { it.quantity }.coerceAtLeast(1).toDouble())).coerceIn(0.50, 1.55)
            return kotlin.math.floor((base + required.toDouble() / level * coefficient) * multiplier + 0.5).toInt()
        }
    }
}
