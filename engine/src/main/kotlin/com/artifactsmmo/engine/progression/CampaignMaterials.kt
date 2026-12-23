package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.Item
import com.artifactsmmo.domain.progression.CampaignRecipe
import com.artifactsmmo.domain.progression.CampaignRun

internal fun Item.campaignRecipe(): CampaignRecipe? = craft?.let { c ->
    require((c.level ?: 0) > 0 && (c.quantity ?: 1) > 0 && c.items.isNotEmpty() && c.items.all { it.quantity > 0 }) { "Invalid recipe for $code" }
    CampaignRecipe(requireNotNull(c.skill), requireNotNull(c.level), (c.quantity ?: 1).coerceAtLeast(1),
        c.items.groupBy { it.code }.mapValues { (_, rows) -> rows.sumOf { it.quantity } })
}

data class CampaignMaterialBill(val commitments: Map<String, Int>, val shortages: Map<String, Int>)

/** Worst-case remaining approved crafts. Sibling branches share stock; outputs are never promised. */
internal object CampaignMaterials {
    fun plan(run: CampaignRun, progress: Int, level: Int?, inventory: Map<String, Int>, bank: Map<String, Int>,
             levels: Map<String, Int> = emptyMap()): CampaignMaterialBill {
        val held = mutableMapOf<String, Int>()
        val missing = mutableMapOf<String, Int>()
        val bag = inventory.toMutableMap()
        val pool = bank.toMutableMap()
        fun take(stock: MutableMap<String, Int>, code: String, quantity: Int): Int {
            val n = minOf((stock[code] ?: 0).coerceAtLeast(0), quantity)
            stock[code] = (stock[code] ?: 0) - n
            return n
        }
        fun obtain(code: String, quantity: Int, path: Set<String>) {
            require(quantity in 1..MAX_UNITS && path.size < 12 && code !in path) { "Material bill exceeds safe quantity/depth bounds" }
            var need = quantity - take(bag, code, quantity)
            val fromBank = take(pool, code, need)
            if (fromBank > 0) held[code] = Math.addExact(held[code] ?: 0, fromBank)
            need -= fromBank
            if (need == 0) return
            // A helper's promised output is a leaf dependency, NEVER usable game stock.
            val recipe = run.recipes[code]?.takeUnless { run.helpers.any { h -> h.itemCode == code } }
            if (recipe == null) {
                missing[code] = Math.addExact(missing[code] ?: 0, need)
                require(missing.getValue(code) <= MAX_UNITS) { "Material shortage exceeds safe bounds" }
            } else {
                val count = ((need.toLong() + recipe.yield - 1) / recipe.yield).toInt()
                recipe.ingredients.forEach { (ingredient, n) -> obtain(ingredient, Math.multiplyExact(n, count), path + code) }
                // Only arithmetic surplus within this bill is shared; not exposed as usable game stock.
                bag[code] = Math.addExact(bag[code] ?: 0, count * recipe.yield - need)
            }
        }
        fun inputs(code: String, crafts: Int) {
            if (crafts <= 0) return
            val recipe = requireNotNull(run.recipes[code]) { "Missing approved recipe for $code" }
            recipe.ingredients.forEach { (ingredient, n) -> obtain(ingredient, Math.multiplyExact(n, crafts), setOf(code)) }
        }
        // Unknown levels count as unfinished: the conservative bill includes the whole remaining stage.
        run.stages.filter { it.kind == "craft" && (levels[it.skill] ?: 0) < it.targetLevel }.forEach {
            inputs(it.code, (it.maxAttempts - it.attempts).coerceAtLeast(0))
        }
        run.training?.takeIf { level != null && level < it.targetLevel }?.let {
            inputs(it.recipeCode, (it.maxCrafts - it.craftAttempts).coerceAtLeast(0))
        }
        if (run.objectiveType == "crafting") {
            val remaining = (run.targetProgress - progress).coerceAtLeast(0)
            val crafts = minOf((remaining + run.rootYield - 1) / run.rootYield,
                (CampaignController.rootCraftLimit(run) - run.rootCraftAttempts).coerceAtLeast(0))
            inputs(run.target, crafts)
        }
        return CampaignMaterialBill(held, missing)
    }

    private const val MAX_UNITS = 100_000
}
