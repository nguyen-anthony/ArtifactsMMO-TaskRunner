package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.models.Resource
import com.artifactsmmo.domain.progression.*

/**
 * Bounded prerequisite ladders: fixed, ordered training stages for ONE character.
 * Validation simulates only the approved target levels; actual levels are re-read before every action.
 */
internal object CampaignLadders {
    const val MAX_STAGES = 4
    const val MAX_PER_SKILL = 3
    private const val MAX_STEP = 10
    private val EQUIPMENT = setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")
    private val GATHERING = setOf("mining", "woodcutting", "fishing", "alchemy")

    /** Conservative window: no XP is assumed more than ten levels above the node. */
    fun gatherXp(resourceLevel: Int, level: Int): Boolean = level >= resourceLevel && level - resourceLevel <= MAX_STEP

    /** Returns frozen stages; [levels] is updated to the level each skill reaches after them. */
    fun validate(requests: List<CampaignStageRequest>, s: ProgressionSnapshot, config: ProgressionConfig,
                 c: ProgressionCharacter, levels: MutableMap<String, Int>): List<CampaignStage> {
        require(requests.size <= MAX_STAGES) { "At most $MAX_STAGES prerequisite stages per slice" }
        val items = s.items.associateBy { it.code }
        val stages = requests.mapIndexed { i, r ->
            require(r.maxAttempts in 1..100) { "Stage ${i + 1}: attempt cap must be 1..100" }
            val (skill, required) = when (r.kind) {
                "craft" -> {
                    val item = requireNotNull(items[r.code]) { "Stage ${i + 1}: unknown recipe ${r.code}" }
                    val recipe = requireNotNull(item.campaignRecipe()) { "Stage ${i + 1}: ${r.code} has no recipe" }
                    require(item.conditions.isEmpty()) { "Stage ${i + 1}: conditional recipes require separate review" }
                    require(c.allowedTypes?.contains("craft") != false) { "Character disallows crafting" }
                    require(recipe.skill !in EQUIPMENT || c.name == config.equipmentCrafter) { "Equipment training belongs to the configured specialist" }
                    recipe.skill to recipe.level
                }
                "gather" -> {
                    val node = requireNotNull(s.resources.singleOrNull { it.code == r.code }) { "Stage ${i + 1}: unknown resource ${r.code}" }
                    require(s.events.none { it.content.code == node.code }) { "Stage ${i + 1}: event-only resources are not approved" }
                    require(c.allowedTypes?.contains("gather") != false) { "Character disallows gathering" }
                    require(node.drops.isNotEmpty()) { "Stage ${i + 1}: resource has no drops" }
                    node.skill to node.level
                }
                else -> throw IllegalArgumentException("Stage ${i + 1}: kind must be craft or gather")
            }
            val from = requireNotNull(levels[skill]) { "Unknown $skill level" }
            require(c.xp[skill]?.let { it >= 0 } == true) { "Official $skill XP is required for a training stage" }
            require(required <= from) { "Stage ${i + 1}: ${r.code} needs $skill $required; an earlier stage must unlock it" }
            require(r.targetLevel in (from + 1)..(from + MAX_STEP)) { "Stage ${i + 1}: target must be 1..$MAX_STEP levels above $skill $from" }
            val item = items[r.code]
            require((from until r.targetLevel).all { lvl ->
                if (r.kind == "craft") ProgressionPlanner.craftXp(requireNotNull(item), lvl) > 0 else gatherXp(required, lvl)
            }) { "Stage ${i + 1}: ${r.code} stops giving XP before $skill ${r.targetLevel}" }
            levels[skill] = r.targetLevel
            CampaignStage("stage-${i + 1}", r.kind, r.code, skill, from, r.targetLevel, r.maxAttempts)
        }
        require(stages.groupBy { it.skill }.values.all { it.size <= MAX_PER_SKILL }) { "At most $MAX_PER_SKILL stages per skill" }
        return stages
    }

    /** The level each stage's own recipe/resource requires; later stages count as needs for earlier ones. */
    fun requiredLevel(stage: CampaignStage, s: ProgressionSnapshot): Int =
        if (stage.kind == "craft") s.items.single { it.code == stage.code }.craft?.level ?: 1
        else s.resources.single { it.code == stage.code }.level

    /**
     * Suggests an editable ladder for [c] to reach every skill unlock that [target]'s chain needs.
     * Returns null when nothing needs training. Estimates are conservative defaults, not XP bills.
     */
    fun suggest(s: ProgressionSnapshot, config: ProgressionConfig, type: String, target: String,
                c: ProgressionCharacter, supplied: Set<String> = emptySet()): ProgressionLadder? {
        val items = s.items.associateBy { it.code }
        val needs = mutableMapOf<String, Pair<Int, Int>>() // skill -> (level, depth)
        fun need(skill: String, level: Int, depth: Int) {
            if ((c.levels[skill] ?: 0) >= level) return
            val old = needs[skill]
            needs[skill] = (maxOf(old?.first ?: 0, level)) to maxOf(old?.second ?: 0, depth)
        }
        fun leaf(code: String, depth: Int) {
            val sources = s.resources.filter { r -> r.drops.any { it.code == code } && s.events.none { it.content.code == r.code } }
            if (sources.isEmpty() || sources.any { (c.levels[it.skill] ?: 0) >= it.level }) return
            if ((s.availableBank[code] ?: 0) + (c.inventory[code] ?: 0) > 0 && type != "gathering") return
            sources.minBy { it.level }.let { need(it.skill, it.level, depth) }
        }
        fun visit(code: String, depth: Int, path: Set<String>) {
            if (code in path || path.size >= 12 || code in supplied) return
            val craft = items[code]?.craft
            if (craft != null && craft.items.isNotEmpty() && craft.skill != null) {
                need(craft.skill!!, craft.level ?: 1, depth)
                craft.items.forEach { visit(it.code, depth + 1, path + code) }
            } else leaf(code, depth)
        }
        if (type == "gathering") leaf(target, 0) else visit(target, 0, emptySet())
        if (needs.isEmpty()) return null
        val notes = mutableListOf<String>()
        val stages = mutableListOf<ProgressionLadderStage>()
        // Deepest prerequisites first: gathering/intermediate unlocks before the specialist craft.
        for ((skill, req) in needs.entries.sortedByDescending { it.value.second }) {
            var level = c.levels[skill] ?: 0
            val goal = req.first
            var perSkill = 0
            while (level < goal) {
                if (perSkill == MAX_PER_SKILL) { notes += "$skill needs more than $MAX_PER_SKILL stages; approve a partial slice first."; break }
                val stage = nextStage(s, config, c, items, skill, level, goal)
                if (stage == null) { notes += "No XP-eligible ordinary recipe/resource for $skill at $level; review manually."; break }
                stages += stage
                level = stage.targetLevel
                perSkill++
            }
        }
        if (stages.size > MAX_STAGES) notes += "Chain needs ${stages.size} stages; one slice approves at most $MAX_STAGES."
        if (stages.take(MAX_STAGES).sumOf { it.maxAttempts } > 180) notes += "Suggested stage caps leave little of the 200-action slice for sourcing and the achievement; reduce caps or split the ladder."
        if (stages.any { it.skill in EQUIPMENT } && c.name != config.equipmentCrafter) notes += "Equipment training belongs to the configured specialist."
        return ProgressionLadder(c.name, stages.take(MAX_STAGES), notes.isEmpty(), notes +
            "Attempt caps are editable conservative defaults, not XP guarantees. Actual official levels are re-read before every action.")
    }

    /**
     * Shared ladder for a crafting goal: the specialist keeps the root craft, and up to two suppliers
     * train and hand off inputs the specialist lacks. The first supplier is always suggested when it
     * removes specialist training; a second only when an idle qualified character exists. The user
     * chooses among [ProgressionSupplierCandidate]s; approval re-validates everything.
     */
    fun suggestShared(s: ProgressionSnapshot, config: ProgressionConfig, target: String,
                      specialist: ProgressionCharacter, workers: List<ProgressionCharacter>): ProgressionLadder? {
        val items = s.items.associateBy { it.code }
        val busy = s.queuedTasks.filter { !it.status.isTerminal }.flatMap { listOfNotNull(it.assignedCharacter, it.claimedBy) }.toSet()
        // Top-most non-equipment inputs the specialist cannot produce yet, with per-unit quantities.
        val supply = linkedMapOf<String, Int>()
        fun walk(code: String, qty: Int, path: Set<String>) {
            if (code in path || path.size >= 12) return
            val craft = items[code]?.craft
            val root = code == target
            if (!root && craft?.skill !in EQUIPMENT && suggest(s, config, "crafting", code, specialist) != null) {
                supply[code] = (supply[code] ?: 0) + qty; return
            }
            if (craft != null && craft.items.isNotEmpty()) {
                val batches = (qty + (craft.quantity ?: 1).coerceAtLeast(1) - 1) / (craft.quantity ?: 1).coerceAtLeast(1)
                craft.items.forEach { walk(it.code, it.quantity * batches, path + code) }
            }
        }
        walk(target, 1, emptySet())
        val suppliers = mutableListOf<ProgressionSupplierLadder>()
        val taken = mutableSetOf(specialist.name)
        for ((code, perUnit) in supply.entries.sortedByDescending { (code, _) -> trainingLevels(suggest(s, config, "crafting", code, specialist)) }) {
            if (suppliers.size == 2) break
            val quantity = perUnit - (s.availableBank[code] ?: 0) - (specialist.inventory[code] ?: 0)
            if (quantity <= 0) continue
            val candidates = workers.filter { it.name !in taken && it.enabled && it.name !in config.excludedCharacters }.mapNotNull { w ->
                val ladder = suggest(s, config, "crafting", code, w)
                if (ladder != null && (!ladder.complete || ladder.stages.any { it.skill in EQUIPMENT })) return@mapNotNull null
                if (items[code]?.craft?.let { w.allowedTypes?.contains("craft") == false } == true) return@mapNotNull null
                ProgressionSupplierCandidate(w.name, ladder?.stages.orEmpty(), trainingLevels(ladder), w.name !in busy)
            }.sortedWith(compareBy<ProgressionSupplierCandidate> { it.trainingLevels }.thenBy { !it.idle }.thenBy { spread(workers, it.character) }.thenBy { it.character })
            // The second supplier is only pulled in when someone is free; otherwise the specialist keeps it.
            val pick = (if (suppliers.isEmpty()) candidates.firstOrNull() else candidates.firstOrNull { it.idle }) ?: continue
            taken += pick.character
            val steps = (items[code]?.craft?.items?.sumOf { it.quantity } ?: 1) * quantity + quantity + 10
            suppliers += ProgressionSupplierLadder(pick.character, code, quantity,
                minOf(200, pick.stages.sumOf { it.maxAttempts } + steps), pick.stages, candidates,
                if (pick.trainingLevels == 0) "${pick.character} already qualifies; no training needed"
                else "${pick.character} needs the fewest training levels (${pick.trainingLevels})${if (pick.idle) " and has no queued work" else ""}")
        }
        val own = suggest(s, config, "crafting", target, specialist, suppliers.map { it.itemCode }.toSet())
        if (own == null && suppliers.isEmpty()) return null
        val notes = own?.notes.orEmpty().toMutableList()
        val caps = own?.stages.orEmpty().sumOf { it.maxAttempts } + suppliers.sumOf { it.maxActions }
        if (caps > 200) notes.add(0, "Shared caps total $caps; one slice allows 200 actions. Reduce caps, quantities or split the work.")
        if (suppliers.isNotEmpty()) notes.add(0, "Suppliers train and deposit their hand-off in parallel; ${specialist.name} waits for confirmed deliveries before the final craft.")
        return ProgressionLadder(specialist.name, own?.stages.orEmpty(), (own?.complete ?: true) && caps <= 200, notes, suppliers)
    }

    private fun trainingLevels(l: ProgressionLadder?): Int = l?.stages?.sumOf { it.targetLevel - it.fromLevel } ?: 0

    /** Soft preference: characters whose total skill levels are closest to the group average. */
    private fun spread(workers: List<ProgressionCharacter>, name: String): Int {
        val avg = workers.map { it.levels.values.sum() }.average()
        return workers.single { it.name == name }.levels.values.sum().let { kotlin.math.abs(it - avg).toInt() / 5 }
    }

    private fun nextStage(s: ProgressionSnapshot, config: ProgressionConfig, c: ProgressionCharacter, items: Map<String, Item>,
                          skill: String, level: Int, goal: Int): ProgressionLadderStage? {
        fun reach(minimum: Int) = minOf(goal, minimum + MAX_STEP + 1, level + MAX_STEP)
        val canGather = c.allowedTypes?.contains("gather") != false
        val canCraft = c.allowedTypes?.contains("craft") != false && (skill !in EQUIPMENT || c.name == config.equipmentCrafter)
        val node: Resource? = s.resources.filter { it.skill == skill && it.level <= level && gatherXp(it.level, level) &&
            it.drops.isNotEmpty() && s.events.none { e -> e.content.code == it.code } }.maxByOrNull { it.level }
        val recipe: Item? = s.items.filter { i -> i.craft?.let { cr -> cr.skill == skill && (cr.level ?: 1) <= level &&
            cr.items.isNotEmpty() && i.conditions.isEmpty() } == true && ProgressionPlanner.craftXp(i, level) > 0 }
            .maxWithOrNull(compareBy<Item> { it.craft!!.level ?: 1 }.thenBy { it.code })
        val preferGather = skill in GATHERING && skill != "alchemy"
        val pick = when {
            node != null && canGather && (preferGather || recipe == null || !canCraft) -> "gather"
            recipe != null && canCraft -> "craft"
            node != null && canGather -> "gather"
            else -> return null
        }
        return if (pick == "gather") {
            val to = reach(node!!.level)
            ProgressionLadderStage("gather", node.code, skill, level, to, minOf(100, 15 * (to - level)))
        } else {
            val to = reach(recipe!!.craft!!.level ?: 1)
            ProgressionLadderStage("craft", recipe.code, skill, level, to, minOf(100, 10 * (to - level)))
        }.takeIf { it.targetLevel > level }
    }
}
