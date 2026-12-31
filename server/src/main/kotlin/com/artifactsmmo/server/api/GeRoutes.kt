package com.artifactsmmo.server.api

import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.client.models.PendingItem
import com.artifactsmmo.core.task.GeConfig
import com.artifactsmmo.engine.Engine
import com.artifactsmmo.engine.config.TypedConfigs
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class GeOrderDto(
    val id: String,
    val type: String,
    val account: String?,
    val code: String,
    val quantity: Int,
    val price: Int,
    val createdAt: String,
    val mine: Boolean = false,
)

@Serializable data class GeOrdersPageDto(val orders: List<GeOrderDto>, val page: Int, val pages: Int, val total: Int)

/** One item's order book: listings (cheapest first), buy orders (best first) and recent sales. */
@Serializable
data class GeMarketDto(
    val code: String,
    val sells: List<GeOrderDto>,
    val buys: List<GeOrderDto>,
    val recentSales: List<GeSaleDto>,
)

@Serializable
data class GePendingDto(
    val id: String,
    val source: String,
    val description: String,
    val gold: Int,
    val items: List<ItemQtyDto>,
    val createdAt: String?,
)

@Serializable data class ItemQtyDto(val code: String, val quantity: Int)

@Serializable
data class GeHistoryDto(
    val orderId: String,
    val seller: String,
    val buyer: String,
    val code: String,
    val quantity: Int,
    val price: Int,
    val soldAt: String,
)

@Serializable data class GeConfigDto(val config: GeConfig, val lastDecisions: List<String>, val lastTickMillis: Long)

private fun GrandExchangeOrder.dto(mine: Set<String>) =
    GeOrderDto(id, type, account ?: seller.ifEmpty { null }, code, quantity, price, createdAt, id in mine)

private fun PendingItem.dto() =
    GePendingDto(id, source, description, gold, items.map { ItemQtyDto(it.code, it.quantity) }, createdAt)

/**
 * Grand Exchange views for the GE tab and the bank sell dialog. Actions (sell, buy, buy
 * order, cancel, claim) are queued as tasks through `POST /api/tasks`.
 */
fun Route.geRoutes(b: ApiBackend) {
    val configs = TypedConfigs(b.configStore)

    suspend fun ApplicationCall.engineOrNull(): Engine? =
        b.engine ?: run { respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running")); null }

    suspend fun ApplicationCall.upstream(block: suspend () -> Any) {
        runCatching { block() }
            .onSuccess { respond(it) }
            .onFailure { respond(HttpStatusCode.BadGateway, ApiError("GE request failed: ${it.message}")) }
    }

    val listings = GeListingsCache(
        fetchPage = { type, page ->
            val e = b.engine ?: error("engine not running")
            val res = e.client.grandExchange.getOrders(type = type, page = page, size = 100)
            res.data to (res.pages ?: 1)
        },
        myOrderIds = { b.engine?.helper?.geMyOrders()?.map { it.id }?.toSet().orEmpty() },
    )
    // Recent sales per item, fetched when an item row is expanded (30 min cache).
    val sales = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<GeSaleDto>>>()

    route("/ge") {
        // Every open order of a type, grouped by item then account + price. ?type=sell|buy&refresh=true
        get("/listings") {
            if (call.engineOrNull() == null) return@get
            val type = call.request.queryParameters["type"]?.takeIf { it == "buy" } ?: "sell"
            val refresh = call.request.queryParameters["refresh"] == "true"
            call.upstream { listings.get(type, refresh) }
        }
        get("/sales/{code}") {
            val e = call.engineOrNull() ?: return@get
            val code = call.parameters["code"]!!
            val now = System.currentTimeMillis()
            sales[code]?.takeIf { now - it.first < 30 * 60_000 }?.let { return@get call.respond(it.second) }
            call.upstream {
                e.client.grandExchange.getHistory(code, size = 50).data.map { GeSaleDto(it.price, it.quantity, it.soldAt) }
                    .also { sales[code] = now to it }
            }
        }
        // Browse open orders (one page): ?type=sell|buy&code=&itemType=&page=
        get("/orders") {
            val e = call.engineOrNull() ?: return@get
            val type = call.request.queryParameters["type"] ?: "sell"
            val code = call.request.queryParameters["code"]?.takeIf { it.isNotBlank() }
            val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
            call.upstream {
                val mine = e.helper.geMyOrders().map { it.id }.toSet()
                val res = e.client.grandExchange.getOrders(itemCode = code, type = type, page = page, size = 100)
                GeOrdersPageDto(res.data.map { it.dto(mine) }, res.page ?: page, res.pages ?: 1, res.total ?: res.data.size)
            }
        }
        get("/market/{code}") {
            val e = call.engineOrNull() ?: return@get
            val code = call.parameters["code"]!!
            call.upstream {
                val mine = e.helper.geMyOrders(code).map { it.id }.toSet()
                GeMarketDto(
                    code = code,
                    sells = e.helper.geOrders(code, "sell").sortedBy { it.price }.map { it.dto(mine) },
                    buys = e.helper.geOrders(code, "buy").sortedByDescending { it.price }.map { it.dto(mine) },
                    recentSales = e.client.grandExchange.getHistory(code, size = 20).data.map { GeSaleDto(it.price, it.quantity, it.soldAt) },
                )
            }
        }
        get("/my-orders") {
            val e = call.engineOrNull() ?: return@get
            call.upstream { e.helper.geMyOrders().map { it.dto(setOf(it.id)) } }
        }
        get("/history") {
            val e = call.engineOrNull() ?: return@get
            call.upstream {
                e.client.grandExchange.getMyHistory(size = 50).data.map {
                    GeHistoryDto(it.orderId, it.seller, it.buyer, it.code, it.quantity, it.price, it.soldAt)
                }
            }
        }
        get("/pending") {
            val e = call.engineOrNull() ?: return@get
            call.upstream { e.helper.pendingItems().map { it.dto() } }
        }
        route("/config") {
            fun dto(c: GeConfig) = GeConfigDto(c, b.engine?.geAuto?.lastDecisions.orEmpty(), b.engine?.geAuto?.lastTickMillis ?: 0)
            get { call.respond(dto(configs.ge())) }
            put {
                configs.putGe(call.receive<GeConfig>())
                call.respond(dto(configs.ge()))
            }
            // Run the auto rules now (respects dry run).
            post("/run") {
                runCatching { b.engine?.geAuto?.tick() }
                    .onFailure { return@post call.respond(HttpStatusCode.BadGateway, ApiError("GE auto run failed: ${it.message}")) }
                call.respond(dto(configs.ge()))
            }
        }
    }
}
