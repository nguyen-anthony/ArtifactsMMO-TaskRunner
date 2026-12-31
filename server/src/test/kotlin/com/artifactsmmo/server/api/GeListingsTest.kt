package com.artifactsmmo.server.api

import com.artifactsmmo.client.models.GrandExchangeOrder
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GeListingsTest {
    private fun o(id: String, code: String, who: String, qty: Int, price: Int, type: String = "sell") =
        GrandExchangeOrder(id = id, account = who, type = type, code = code, quantity = qty, price = price, createdAt = "")

    @Test fun `sell orders group by item then seller and price, cheapest first`() {
        val items = GeGrouping.group("sell", listOf(
            o("1", "egg", "A", 500, 5), o("2", "egg", "A", 700, 5), o("3", "egg", "B", 300, 4),
            o("4", "egg", "A", 100, 9), o("5", "egg", "me", 50, 3), o("6", "bass", "C", 10, 6),
        ), mine = setOf("5"))
        val egg = items.single { it.code == "egg" }
        assertEquals(1650, egg.quantity); assertEquals(3, egg.accounts); assertEquals(5, egg.orders)
        assertEquals(4, egg.bestPrice, "own listing is not the best offer")
        assertEquals(50, egg.mineQuantity)
        assertEquals(listOf(3 to "me", 4 to "B", 5 to "A", 9 to "A"), egg.lines.map { it.price to it.account })
        val a5 = egg.lines.single { it.account == "A" && it.price == 5 }
        assertEquals(1200, a5.quantity); assertEquals(2, a5.listings); assertEquals(listOf("2", "1"), a5.orderIds)
    }

    @Test fun `buy orders put the highest bid first`() {
        val items = GeGrouping.group("buy", listOf(o("1", "egg", "A", 10, 5, "buy"), o("2", "egg", "B", 10, 8, "buy")), emptySet())
        assertEquals(listOf(8, 5), items.single().lines.map { it.price })
        assertEquals(8, items.single().bestPrice)
    }

    @Test fun `cache fetches every page once, refresh is rate limited, page cap marks partial`() = runTest {
        var now = 0L
        var calls = 0
        val cache = GeListingsCache(
            fetchPage = { _, page -> calls++; listOf(o("p$page", "egg", "A", 1, page)) to 5 },
            myOrderIds = { emptySet() }, clock = { now }, ttlMillis = 300_000, minRefreshMillis = 30_000, maxPages = 3,
        )
        val first = cache.get("sell", refresh = false)
        assertEquals(3, calls); assertTrue(first.partial); assertEquals(3, first.totalOrders)
        cache.get("sell", refresh = false); cache.get("sell", refresh = true)
        assertEquals(3, calls, "cached, and a refresh within 30 s is ignored")
        now = 31_000
        cache.get("sell", refresh = true)
        assertEquals(6, calls)
        now = 400_000
        cache.get("sell", refresh = false)
        assertEquals(9, calls, "stale cache refetches")
    }
}
