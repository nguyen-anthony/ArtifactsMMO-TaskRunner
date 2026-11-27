package com.artifactsmmo.core.task

import kotlinx.serialization.Serializable

/** Auto-sell: keep [keep] in the bank and list the rest on the GE in batches of [batch]. */
@Serializable
data class GeSellRule(
    val itemCode: String,
    val itemName: String = itemCode,
    val enabled: Boolean = true,
    /** Bank copies never sold. */
    val keep: Int = 0,
    /** Items per sell task; a task is only queued once the bank has [keep] + [batch]. */
    val batch: Int = 100,
    /** Lowest price per item (the floor when undercutting). */
    val minPrice: Int = 1,
    /** List 1 below the cheapest other listing (never below [minPrice]). */
    val undercut: Boolean = true,
    /** Sell into buy orders paying >= [minPrice] first. */
    val fillBuyOrders: Boolean = false,
    /** Skip while the account already has this many open sell orders for the item. */
    val maxOpenOrders: Int = 1,
)

/** Auto-buy: keep the bank at [targetQuantity] by buying existing listings at <= [maxPrice]. */
@Serializable
data class GeBuyRule(
    val itemCode: String,
    val itemName: String = itemCode,
    val enabled: Boolean = true,
    val maxPrice: Int = 1,
    val targetQuantity: Int = 100,
    /** Max items per buy task. */
    val batch: Int = 100,
    /** Never spend bank gold below this. */
    val goldFloor: Int = 0,
    /** Max gold per UTC day on this rule (estimated from queued tasks); 0 = unlimited. */
    val dailyCap: Int = 0,
)

/** Grand Exchange automation (config kind `ge`). */
@Serializable
data class GeConfig(
    /** Queue a claim task whenever the account has pending items (GE buy-order fills etc.). */
    val autoClaim: Boolean = true,
    val claimPriority: Int = 40,
    /** Master switch for the sell/buy rules. */
    val autoTrade: Boolean = false,
    /** Log what the rules would queue without queueing it. */
    val dryRun: Boolean = false,
    val priority: Int = 30,
    val sellRules: List<GeSellRule> = emptyList(),
    val buyRules: List<GeBuyRule> = emptyList(),
) {
    fun sanitized() = copy(
        claimPriority = claimPriority.coerceIn(0, 100),
        priority = priority.coerceIn(0, 100),
        sellRules = sellRules.filter { it.itemCode.isNotBlank() }.distinctBy { it.itemCode }.map {
            it.copy(keep = it.keep.coerceAtLeast(0), batch = it.batch.coerceIn(1, 10_000),
                minPrice = it.minPrice.coerceAtLeast(1), maxOpenOrders = it.maxOpenOrders.coerceAtLeast(1))
        },
        buyRules = buyRules.filter { it.itemCode.isNotBlank() }.distinctBy { it.itemCode }.map {
            it.copy(maxPrice = it.maxPrice.coerceAtLeast(1), targetQuantity = it.targetQuantity.coerceAtLeast(0),
                batch = it.batch.coerceIn(1, 10_000), goldFloor = it.goldFloor.coerceAtLeast(0),
                dailyCap = it.dailyCap.coerceAtLeast(0))
        },
    )

    companion object { const val KEY = "default" }
}
