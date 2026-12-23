package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*

/** Fixed, independent helper jobs; no helper-to-helper dependencies or automatic reassignment. */
internal object CampaignHelperPlanning {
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
            val allowed = linkedSetOf<String>()
            val sources = linkedSetOf<String>()
            fun visit(code: String, path: Set<String>) {
                require(path.size < 12 && code !in path && (code == request.itemCode || code !in targets)) { "Helper dependency cycle/cross-helper chain; choose independent material jobs" }
                allowed += code
                val item = requireNotNull(items[code]) { "Missing helper item $code" }
                require(item.conditions.isEmpty()) { "Conditional helper items are not approved" }
                val recipe = item.campaignRecipe()
                if (recipe != null) {
                    require(recipe.skill !in setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")) { "Equipment crafts remain with the configured specialist, never a helper" }
                    require(c.allowedTypes?.contains("craft") != false && (c.levels[recipe.skill] ?: 0) >= recipe.level) { "Helper must already qualify for every recipe; no helper training" }
                    recipe.ingredients.keys.forEach { visit(it, path + code) }
                } else {
                    val nodes = s.resources.filter { r -> r.drops.any { it.code == code } && (c.levels[r.skill] ?: 0) >= r.level &&
                        c.allowedTypes?.contains("gather") != false && s.events.none { it.content.code == r.code } }
                    require(nodes.isNotEmpty() || (code != request.itemCode && (s.availableBank[code] ?: 0) + (c.inventory[code] ?: 0) > 0)) { "No qualified ordinary helper source; no purchases/combat fallback" }
                    sources += nodes.map { it.code }
                }
            }
            visit(request.itemCode, emptySet())
            CampaignHelper("helper-${index + 1}", c.name, request.itemCode, request.quantity, request.maxActions, allowed, sources)
        }
    }
}

/** An acquisition subgoal only: never used as evidence of official achievement completion. */
internal fun CampaignRun.forHelper(h: CampaignHelper): CampaignRun = copy(
    character = h.character, taskId = h.taskId, target = h.itemCode,
    objectiveType = if (recipes[h.itemCode] != null) "crafting" else "gathering",
    baselineProgress = 0, targetProgress = h.quantity, rootYield = recipes[h.itemCode]?.yield ?: 1,
    rootCraftAttempts = h.craftAttempts, training = null, helpers = emptyList(), stages = emptyList(),
    allowedItems = h.allowedItems, allowedResources = h.allowedResources,
    recipes = recipes.filterKeys { it in h.allowedItems }, materialCommitments = h.materialCommitments,
)
