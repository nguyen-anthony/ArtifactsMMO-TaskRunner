package com.artifactsmmo.server.api

import com.artifactsmmo.client.models.GrandExchangeOrder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** One seller's (or buyer's) orders at one price for one item. */
@Serializable
data class GeLineDto(
    val account: String,
    val price: Int,
    val quantity: Int,
    val listings: Int,
    val mine: Boolean,
    /** Order ids, biggest first (a buy/fill task can target one). */
    val orderIds: List<String>,
)

/** Every open order of one type for one item, grouped by account + price. */
@Serializable
data class GeItemDto(
    val code: String,
    val quantity: Int,
    val orders: Int,
    val accounts: Int,
    /** Lowest ask (sell) or highest bid (buy), excluding the account's own orders when possible. */
    val bestPrice: Int,
    val mineQuantity: Int,
    /** Sell: cheapest first. Buy: highest first. */
    val lines: List<GeLineDto>,
)

@Serializable
data class GeListingsDto(
    val type: String,
    val fetchedAtMillis: Long,
    /** True when the page cap was hit, so some orders are missing. */
    val partial: Boolean,
    val totalOrders: Int,
    val items: List<GeItemDto>,
)

object GeGrouping {
    fun group(type: String, orders: List<GrandExchangeOrder>, mine: Set<String>): List<GeItemDto> {
        val buy = type == "buy"
        return orders.groupBy { it.code }.map { (code, list) ->
            val lines = list.groupBy { (it.account ?: it.seller.ifEmpty { "?" }) to it.price }.map { (key, os) ->
                GeLineDto(
                    account = key.first, price = key.second, quantity = os.sumOf { it.quantity }, listings = os.size,
                    mine = os.any { it.id in mine }, orderIds = os.sortedByDescending { it.quantity }.map { it.id },
                )
            }.sortedWith(if (buy) compareByDescending<GeLineDto> { it.price }.thenByDescending { it.quantity }
                         else compareBy<GeLineDto> { it.price }.thenByDescending { it.quantity })
            val others = lines.filter { !it.mine }.ifEmpty { lines }
            GeItemDto(
                code = code, quantity = list.sumOf { it.quantity }, orders = list.size,
                accounts = lines.map { it.account }.distinct().size,
                bestPrice = if (buy) others.maxOf { it.price } else others.minOf { it.price },
                mineQuantity = lines.filter { it.mine }.sumOf { it.quantity },
                lines = lines,
            )
        }.sortedBy { it.code }
    }
}

/**
 * All open GE orders of each type, fetched page by page (at most [maxPages]) and kept for
 * [ttlMillis]. Refreshes only when asked (or the cache is stale) and never more often than
 * [minRefreshMillis], so the GE tab can't drain the shared data rate limit.
 */
class GeListingsCache(
    private val fetchPage: suspend (type: String, page: Int) -> Pair<List<GrandExchangeOrder>, Int>,
    private val myOrderIds: suspend () -> Set<String>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = 5 * 60_000,
    private val minRefreshMillis: Long = 30_000,
    private val maxPages: Int = 40,
) {
    private val lock = Mutex()
    private val cache = mutableMapOf<String, GeListingsDto>()

    suspend fun get(type: String, refresh: Boolean): GeListingsDto = lock.withLock {
        val cached = cache[type]
        val age = cached?.let { clock() - it.fetchedAtMillis }
        if (cached != null && age!! < ttlMillis && (!refresh || age < minRefreshMillis)) return cached
        val orders = mutableListOf<GrandExchangeOrder>()
        var page = 1
        var pages: Int
        do {
            val (data, total) = fetchPage(type, page)
            orders += data
            pages = total
            page++
        } while (page <= pages && page <= maxPages)
        val dto = GeListingsDto(type, clock(), partial = pages > maxPages, totalOrders = orders.size,
            items = GeGrouping.group(type, orders, myOrderIds()))
        cache[type] = dto
        dto
    }
}
