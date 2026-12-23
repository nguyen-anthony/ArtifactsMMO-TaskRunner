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
                c: ProgressionCharacter): ProgressionLadder? {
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
            if (code in path || path.size >= 12) return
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
