package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.GEHistoryEntry
import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.engine.worker.GePlanner
import kotlinx.serialization.Serializable

/**
 * Task Master item tasks: buy the item (or its single raw ingredient, when that is cheaper) from
 * Grand Exchange sell orders instead of gathering. Off by default. Spending is capped per task and
 * per UTC day (account-wide), and [keepGold] (character + bank) is never spent.
 */
@Serializable
data class TaskMasterGeBuy(
    val enabled: Boolean = false,
    val keepGold: Int = 50_000,
    val maxPerTask: Int = 5_000,
    val maxPerDay: Int = 20_000,
    /** Max price = recent average sale price x this percent / 100. */
    val maxPricePercent: Int = 150,
) {
    fun sanitized() = copy(
        keepGold = keepGold.coerceAtLeast(0), maxPerTask = maxPerTask.coerceAtLeast(0),
        maxPerDay = maxPerDay.coerceAtLeast(0), maxPricePercent = maxPricePercent.coerceIn(100, 500),
    )
}

/** Gold spent by the shortcut: today (UTC) account-wide, and per character on its current task. */
@Serializable
data class TaskMasterGeSpend(
    val day: String = "",
    val spentToday: Long = 0,
    /** character -> (task key, gold spent on it). */
    val tasks: Map<String, TaskSpent> = emptyMap(),
) {
    @Serializable data class TaskSpent(val task: String, val spent: Long)

    fun spentOnTask(character: String, task: String): Long = tasks[character]?.takeIf { it.task == task }?.spent ?: 0

    fun record(day: String, character: String, task: String, gold: Long): TaskMasterGeSpend {
        val today = if (this.day == day) spentToday else 0
        return copy(day = day, spentToday = today + gold,
            tasks = tasks + (character to TaskSpent(task, spentOnTask(character, task) + gold)))
    }
}

/** Persistent store for [TaskMasterGeSpend]; the default keeps it in memory (tests). */
interface TaskMasterGeLedger {
    suspend fun read(): TaskMasterGeSpend
    suspend fun write(spend: TaskMasterGeSpend)

    class InMemory(private var value: TaskMasterGeSpend = TaskMasterGeSpend()) : TaskMasterGeLedger {
        override suspend fun read() = value
        override suspend fun write(spend: TaskMasterGeSpend) { value = spend }
    }
}

object TaskMasterGeShortcut {
    /** What to buy: [itemCode] x [quantity] from [takes], total [cost]. [raw] = an ingredient to craft from. */
    data class Purchase(val itemCode: String, val quantity: Int, val cost: Long, val maxPrice: Int, val raw: Boolean)

    /** A buyable route: the task item itself (rawPerUnit 1) or a single raw ingredient. */
    data class Route(
        val itemCode: String,
        val asks: List<GrandExchangeOrder>,
        val history: List<GEHistoryEntry>,
        /** Items of [itemCode] needed per task unit (rawPerCraft / outputPerCraft for an ingredient). */
        val perCraft: Int = 1,
        val outputPerCraft: Int = 1,
        val raw: Boolean = false,
    )

    /** Cheapest-first takes from [asks] at <= [maxPrice] for up to [wanted] items within [gold]; each <= 100. */
    fun takes(asks: List<GrandExchangeOrder>, maxPrice: Int, wanted: Int, gold: Long): List<GePlanner.Take> {
        var left = wanted
        var budget = gold
        val out = mutableListOf<GePlanner.Take>()
        for (o in asks.filter { it.price <= maxPrice }.sortedBy { it.price }) {
            var avail = o.quantity
            while (left > 0 && avail > 0) {
                val q = minOf(left, avail, GePlanner.MAX_PER_ACTION, (budget / o.price).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                if (q <= 0) return out
                out += GePlanner.Take(o.id, q, o.price)
                left -= q; avail -= q; budget -= q.toLong() * o.price
            }
        }
        return out
    }

    /** Volume-weighted average of the most recent [window] sales, or null with no history. */
    fun referencePrice(history: List<GEHistoryEntry>, window: Int = 20): Double? {
        val recent = history.sortedByDescending { it.soldAt }.take(window).filter { it.quantity > 0 }
        val qty = recent.sumOf { it.quantity }
        return if (qty == 0) null else recent.sumOf { it.price.toLong() * it.quantity }.toDouble() / qty
    }

    /**
     * Cheapest affordable purchase over [routes] for [needed] task units, or null with a reason.
     * [gold] is character + bank; [spentToday]/[spentOnTask] come from the ledger.
     * With [mustCoverAll] (the character can't gather the rest) only a full purchase counts.
     */
    fun plan(
        routes: List<Route>,
        needed: Int,
        config: TaskMasterGeBuy,
        gold: Long,
        spentToday: Long,
        spentOnTask: Long,
        mustCoverAll: Boolean,
    ): Pair<Purchase?, String> {
        val budget = minOf(
            gold - config.keepGold,
            config.maxPerDay - spentToday,
            config.maxPerTask - spentOnTask,
        )
        if (budget <= 0) return null to "no GE budget left (reserve ${config.keepGold}g, ${spentToday}/${config.maxPerDay}g today, ${spentOnTask}/${config.maxPerTask}g this task)"
        var best: Purchase? = null
        var bestUnitCost = Double.MAX_VALUE
        val reasons = mutableListOf<String>()
        for (r in routes) {
            val ref = referencePrice(r.history)
            if (ref == null) { reasons += "${r.itemCode}: no sale history"; continue }
            val maxPrice = kotlin.math.ceil(ref * config.maxPricePercent / 100).toInt().coerceAtLeast(1)
            val crafts = (needed + r.outputPerCraft - 1) / r.outputPerCraft
            val want = crafts * r.perCraft
            val takes = takes(r.asks, maxPrice, want, budget)
            var qty = takes.sumOf { it.quantity }
            // Raw ingredients: only whole crafts are useful.
            qty -= qty % r.perCraft
            if (qty <= 0) { reasons += "${r.itemCode}: nothing listed at <= ${maxPrice}g"; continue }
            if (mustCoverAll && qty < want) { reasons += "${r.itemCode}: only $qty/$want listed at <= ${maxPrice}g"; continue }
            var left = qty
            var cost = 0L
            for (t in takes) { val q = minOf(left, t.quantity); cost += q.toLong() * t.price; left -= q }
            val units = qty / r.perCraft * r.outputPerCraft
            val unitCost = cost.toDouble() / units
            if (unitCost < bestUnitCost) {
                bestUnitCost = unitCost
                best = Purchase(r.itemCode, qty, cost, maxPrice, r.raw)
            }
        }
        return best to (best?.let { "buy ${it.quantity}x ${it.itemCode} for ${it.cost}g" } ?: reasons.joinToString("; "))
    }
}
