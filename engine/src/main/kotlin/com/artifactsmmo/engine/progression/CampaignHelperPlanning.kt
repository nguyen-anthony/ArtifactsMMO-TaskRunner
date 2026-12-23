package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*

/**
 * Fixed, independent helper jobs; no helper-to-helper dependencies or automatic reassignment.
 * A helper may run its own approved prerequisite ladder (a supplier) before producing its quota.
 */
internal object CampaignHelperPlanning {
    private val EQUIPMENT = setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")

    fun validate(requests: List<CampaignHelperRequest>, s: ProgressionSnapshot, config: ProgressionConfig,
                 parent: String, parentItems: Set<String>, maxActions: Int): List<CampaignHelper> {
        require(requests.size <= 2 && requests.map { it.character }.distinct().size == requests.size &&
            requests.map { it.itemCode }.distinct().size == requests.size) { "Approve at most two helpers, with distinct characters and output items" }
        val targets = requests.map { it.itemCode }.toSet()
        val items = s.items.associateBy { it.code }
        return requests.mapIndexed { index, request ->
            require(request.character != parent && request.itemCode in parentItems) { "Helpers must be different characters supplying this objective's material inputs" }
            require(request.quantity in 1..100 && request.maxActions in 1..maxActions) { "Helper units must be 1..100 and its action cap within the shared approval budget" }
            val c = requireNotNull(s.characters.singleOrNull { it.name == request.character }) { "Unknown helper" }
            require(c.enabled && c.name !in config.excludedCharacters) { "Helper disabled or excluded" }
            val levels = c.levels.toMutableMap()
            val stages = CampaignLadders.validate(request.stages, s, config, c, levels)
                .map { it.copy(id = "${c.name}-${it.id}") }
            require(stages.none { it.skill in EQUIPMENT }) { "Equipment training remains with the configured specialist, never a supplier" }
            require(stages.none { it.kind == "craft" && it.code in targets }) { "Supplier stages cannot craft a hand-off output" }
            require(stages.isEmpty() || stages.sumOf { it.maxAttempts } < request.maxActions) {
                "Supplier ${c.name}: stage caps must leave room in its action cap for producing and delivering the quota"
            }
            val stageLevels = run {
                val replay = c.levels.toMutableMap()
                stages.map { st -> replay.toMap().also { replay[st.skill] = st.targetLevel } }
            }
            val allowed = linkedSetOf<String>()
            val sources = linkedSetOf<String>()
            val needed = mutableMapOf<String, Int>()
            fun visit(code: String, path: Set<String>, at: Map<String, Int>) {
                require(path.size < 12 && code !in path && (code == request.itemCode || code !in targets)) { "Helper dependency cycle/cross-helper chain; choose independent material jobs" }
                allowed += code
                val item = requireNotNull(items[code]) { "Missing helper item $code" }
                require(item.conditions.isEmpty()) { "Conditional helper items are not approved" }
                val recipe = item.campaignRecipe()
                if (recipe != null) {
                    require(recipe.skill !in EQUIPMENT) { "Equipment crafts remain with the configured specialist, never a helper" }
                    needed[recipe.skill] = maxOf(needed[recipe.skill] ?: 0, recipe.level)
                    require(c.allowedTypes?.contains("craft") != false && (at[recipe.skill] ?: 0) >= recipe.level) {
                        "Helper ${c.name} needs ${recipe.skill} ${recipe.level} for $code; approve a supplier stage that reaches it"
                    }
                    recipe.ingredients.keys.forEach { visit(it, path + code, at) }
                } else {
                    val dropping = s.resources.filter { r -> r.drops.any { it.code == code } && s.events.none { it.content.code == r.code } }
                    val nodes = dropping.filter { r -> (at[r.skill] ?: 0) >= r.level && c.allowedTypes?.contains("gather") != false }
                    if (nodes.isEmpty()) dropping.minByOrNull { it.level }?.let { needed[it.skill] = maxOf(needed[it.skill] ?: 0, it.level) }
                    require(nodes.isNotEmpty() || (code != request.itemCode && (s.availableBank[code] ?: 0) + (c.inventory[code] ?: 0) > 0)) {
                        "No qualified ordinary helper source for $code; approve a supplier gathering stage (no purchases/combat fallback)"
                    }
                    sources += nodes.map { it.code }
                }
            }
            visit(request.itemCode, emptySet(), levels)
            stages.forEachIndexed { i, st ->
                if (st.kind == "craft") visit(st.code, emptySet(), stageLevels[i])
                else s.resources.single { it.code == st.code }.let { node -> sources += node.code; allowed += node.drops.map { it.code } }
            }
            stages.forEachIndexed { i, st ->
                val later = stages.drop(i + 1).filter { it.skill == st.skill }.map { CampaignLadders.requiredLevel(it, s) }
                val need = maxOf(needed[st.skill] ?: 0, later.maxOrNull() ?: 0)
                require(need > st.baselineLevel) { "Supplier ${c.name} stage ${i + 1} (${st.skill}) unlocks nothing its hand-off needs; remove it" }
                require(st.targetLevel <= need) { "Supplier ${c.name} stage ${i + 1}: ${st.skill} target ${st.targetLevel} exceeds the needed level $need" }
            }
            CampaignHelper("helper-${index + 1}", c.name, request.itemCode, request.quantity, request.maxActions, allowed, sources, stages = stages)
        }
    }
}

/** An acquisition subgoal only: never used as evidence of official achievement completion. */
internal fun CampaignRun.forHelper(h: CampaignHelper): CampaignRun = copy(
    character = h.character, taskId = h.taskId, target = h.itemCode,
    objectiveType = if (recipes[h.itemCode] != null) "crafting" else "gathering",
    baselineProgress = 0, targetProgress = h.quantity, rootYield = recipes[h.itemCode]?.yield ?: 1,
    rootCraftAttempts = h.craftAttempts, training = null, helpers = emptyList(), stages = h.stages,
    allowedItems = h.allowedItems, allowedResources = h.allowedResources,
    recipes = recipes.filterKeys { it in h.allowedItems }, materialCommitments = h.materialCommitments,
)
