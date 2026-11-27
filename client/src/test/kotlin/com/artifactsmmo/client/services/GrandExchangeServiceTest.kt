package com.artifactsmmo.client.services

import com.artifactsmmo.client.ArtifactsMMOClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class GrandExchangeServiceTest {
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val page = """"total":1,"page":1,"size":50,"pages":1"""

    @Test
    fun `orders and history parse the current API shapes`() = runTest {
        val urls = mutableListOf<String>()
        val engine = MockEngine { req ->
            urls += req.url.encodedPathAndQuery
            val body = if (req.url.encodedPath.startsWith("/grandexchange/history")) {
                """{"data":[{"order_id":"o1","seller":"s","buyer":"b","code":"feather","quantity":1,"price":77,
                  "sold_at":"2026-11-08T06:18:50.709Z"}],$page}"""
            } else {
                """{"data":[{"id":"o2","type":"sell","account":"chneau","code":"feather","quantity":72,"price":2,
                  "created_at":"2026-11-14T16:55:29.443Z"}],$page}"""
            }
            respond(body, HttpStatusCode.OK, jsonHeaders)
        }
        val ge = ArtifactsMMOClient(token = "t", engine = engine).grandExchange
        assertEquals(77, ge.getHistory("feather").data.single().price)
        val order = ge.getOrders(itemCode = "feather", type = "sell").data.single()
        assertEquals("chneau", order.account)
        assertEquals(2, order.price)
        assertEquals("/grandexchange/orders?code=feather&type=sell&page=1&size=50", urls.last())
    }

    @Test
    fun `order actions hit the v8 endpoints and pending items parse`() = runTest {
        val urls = mutableListOf<String>()
        val engine = MockEngine { req ->
            urls += req.url.encodedPath
            val body = when {
                req.url.encodedPath == "/my/pending_items" ->
                    """{"data":[{"id":"p1","account":"me","source":"grand_exchange","source_id":"o9","description":"Buy order",
                      "gold":0,"items":[{"code":"feather","quantity":5}],"created_at":"2026-11-21T00:00:00Z"}],$page}"""
                else -> """{"error":{"code":598,"message":"no GE"}}"""
            }
            val status = if (req.url.encodedPath == "/my/pending_items") HttpStatusCode.OK else HttpStatusCode(598, "x")
            respond(body, status, jsonHeaders)
        }
        val ge = ArtifactsMMOClient(token = "t", engine = engine).grandExchange
        val pending = ge.getPendingItems().data.single()
        assertEquals("grand_exchange", pending.source)
        assertEquals(5, pending.items.single().quantity)
        runCatching { ge.createSellOrder("a", "feather", 1, 2) }
        runCatching { ge.createBuyOrder("a", "feather", 1, 2) }
        runCatching { ge.fillBuyOrder("a", "o1", 1) }
        runCatching { ge.claimPendingItem("a", "p1") }
        assertEquals(
            listOf(
                "/my/a/action/grandexchange/create_sell_order", "/my/a/action/grandexchange/create_buy_order",
                "/my/a/action/grandexchange/fill", "/my/a/action/claim_item/p1",
            ),
            urls.drop(1),
        )
    }
}
