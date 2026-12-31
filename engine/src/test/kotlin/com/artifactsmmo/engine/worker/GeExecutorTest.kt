package com.artifactsmmo.engine.worker

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.client.models.MapAccess
import com.artifactsmmo.client.models.MapContent
import com.artifactsmmo.client.models.MapInfo
import com.artifactsmmo.client.models.MapInteraction
import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.BankState
import com.artifactsmmo.core.task.ContentCache
import com.artifactsmmo.domain.queue.QueuedTask
import com.artifactsmmo.domain.queue.TaskSource
import com.artifactsmmo.domain.queue.TaskStatus
import com.artifactsmmo.domain.task.TaskSpec
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(kotlin.time.ExperimentalTime::class)
class GeExecutorTest {

    private fun order(id: String, qty: Int, price: Int, type: String = "sell") =
        GrandExchangeOrder(id = id, type = type, code = "ash_wood", quantity = qty, price = price, createdAt = "")

    @Test
    fun listPriceUndercutsButKeepsTheFloor() {
        assertEquals(9, GePlanner.listPrice(floor = 5, undercut = true, lowestOtherAsk = 10))
        assertEquals(5, GePlanner.listPrice(floor = 5, undercut = true, lowestOtherAsk = 4))
        assertEquals(5, GePlanner.listPrice(floor = 5, undercut = true, lowestOtherAsk = null))
        assertEquals(5, GePlanner.listPrice(floor = 5, undercut = false, lowestOtherAsk = 10))
    }

    @Test
    fun planBuysTakesCheapestWithinPriceSpaceAndGold() {
        val asks = listOf(order("a", 50, 4), order("b", 30, 2), order("c", 500, 3), order("d", 10, 9))
        assertEquals(
            listOf(GePlanner.Take("b", 30, 2), GePlanner.Take("c", 70, 3)),
            GePlanner.planBuys(asks, maxPrice = 5, wanted = 1000, space = 100, gold = 10_000),
        )
        // Gold runs out: 30x2 = 60, then 13x3 = 39 (99 of 100 gold).
        assertEquals(
            listOf(GePlanner.Take("b", 30, 2), GePlanner.Take("c", 13, 3)),
            GePlanner.planBuys(asks, maxPrice = 5, wanted = 1000, space = 100, gold = 100),
        )
        assertTrue(GePlanner.planBuys(asks, maxPrice = 1, wanted = 10, space = 100, gold = 100).isEmpty())
    }

    @Test
    fun planFillsPrefersBestBidsAndSplitsAt100() {
        val bids = listOf(order("x", 250, 7, "buy"), order("y", 20, 9, "buy"), order("z", 99, 2, "buy"))
        assertEquals(
            listOf(GePlanner.Take("y", 20, 9), GePlanner.Take("x", 100, 7), GePlanner.Take("x", 80, 7)),
            GePlanner.planFills(bids, minPrice = 5, have = 200),
        )
        assertEquals(listOf(100, 100, 50), GePlanner.chunks(250))
    }

    @Test
    fun buyStepBuysCheapestListingsSkippingOwnOrders() = runTest {
        val char = character(gold = 1000)
        val requests = mutableListOf<String>()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val charJson = Json.encodeToString(Character.serializer(), char)
        val page = """"total":1,"page":1,"size":100,"pages":1"""
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path ${(req.body as? TextContent)?.text.orEmpty()}"
            when (path) {
                "/characters/Ront" -> respond("""{"data":$charJson}""", HttpStatusCode.OK, json)
                "/my/grandexchange/orders" -> respond(
                    """{"data":[{"id":"own","type":"sell","code":"ash_wood","quantity":5,"price":1,"created_at":""}],$page}""",
                    HttpStatusCode.OK, json)
                "/grandexchange/orders" -> respond(
                    """{"data":[{"id":"own","type":"sell","code":"ash_wood","quantity":5,"price":1,"created_at":""},
                       {"id":"cheap","type":"sell","code":"ash_wood","quantity":8,"price":2,"created_at":""},
                       {"id":"pricey","type":"sell","code":"ash_wood","quantity":50,"price":9,"created_at":""}],$page}""",
                    HttpStatusCode.OK, json)
                "/my/bank" -> respond("""{"data":{"slots":50,"expansions":0,"next_expansion_cost":0,"gold":0}}""", HttpStatusCode.OK, json)
                "/my/Ront/action/grandexchange/buy" -> respond(
                    """{"data":{"cooldown":{"total_seconds":0,"remaining_seconds":0,"started_at":"2026-01-01T00:00:00Z",
                       "expiration":"2026-01-01T00:00:00Z","reason":"buy_ge"},
                       "order":{"id":"cheap","code":"ash_wood","quantity":8,"price":2,"total_price":16},"character":$charJson}}""",
                    HttpStatusCode.OK, json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val ge = MapInfo(
            mapId = 1, name = "GE", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"),
            interactions = MapInteraction(content = MapContent("grand_exchange", "grand_exchange")),
        )
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(ge)) }, BankState(client, this))
        val spec = TaskSpec.GeBuy("ash_wood", quantity = 10, maxPrice = 5)
        val ctx = ExecContext(
            character = "Ront",
            task = QueuedTask(id = 1, type = spec.typeName, spec = spec.toJson(), priority = 50, source = TaskSource.MANUAL,
                status = TaskStatus.RUNNING, createdAtMillis = 0, updatedAtMillis = 0),
            spec = spec, state = RunState(prepared = true), status = {},
        )

        val outcome = GeExecutor(helper).step(ctx)

        assertIs<StepOutcome.Continue>(outcome)
        val buys = requests.filter { it.contains("/grandexchange/buy") }
        assertEquals(1, buys.size, "$requests")
        assertTrue(buys.single().contains("\"id\":\"cheap\"") && buys.single().contains("\"quantity\":8"), buys.single())
        assertEquals(8, ctx.state.recycled)
    }

    @Test
    fun fillOnlySellsIntoBestBidsAndNeverLists() = runTest {
        val char = character(gold = 0).copy(inventory = listOf(com.artifactsmmo.client.models.InventorySlot(1, "ash_wood", 30)))
        val requests = mutableListOf<String>()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val charJson = Json.encodeToString(Character.serializer(), char)
        val page = """"total":1,"page":1,"size":100,"pages":1"""
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path ${(req.body as? TextContent)?.text.orEmpty()}"
            when (path) {
                "/characters/Ront" -> respond("""{"data":$charJson}""", HttpStatusCode.OK, json)
                "/my/grandexchange/orders" -> respond("""{"data":[],$page}""", HttpStatusCode.OK, json)
                "/grandexchange/orders" -> respond(
                    """{"data":[{"id":"low","type":"buy","code":"ash_wood","quantity":50,"price":3,"created_at":""},
                       {"id":"best","type":"buy","code":"ash_wood","quantity":20,"price":8,"created_at":""}],$page}""",
                    HttpStatusCode.OK, json)
                "/my/Ront/action/grandexchange/fill" -> respond(
                    """{"data":{"cooldown":{"total_seconds":0,"remaining_seconds":0,"started_at":"2026-01-01T00:00:00Z",
                       "expiration":"2026-01-01T00:00:00Z","reason":"sell_ge"},
                       "order":{"id":"best","code":"ash_wood","quantity":20,"price":8,"total_price":160},"character":$charJson}}""",
                    HttpStatusCode.OK, json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val ge = MapInfo(
            mapId = 1, name = "GE", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"),
            interactions = MapInteraction(content = MapContent("grand_exchange", "grand_exchange")),
        )
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(ge)) }, BankState(client, this))
        val spec = TaskSpec.GeSell("ash_wood", quantity = 30, price = 5, listRemainder = false)
        val ctx = ExecContext(
            character = "Ront",
            task = QueuedTask(id = 1, type = spec.typeName, spec = spec.toJson(), priority = 50, source = TaskSource.MANUAL,
                status = TaskStatus.RUNNING, createdAtMillis = 0, updatedAtMillis = 0),
            spec = spec, state = RunState(prepared = true), status = {},
        )

        val outcome = GeExecutor(helper).step(ctx)

        assertIs<StepOutcome.Continue>(outcome)
        val fills = requests.filter { it.contains("/grandexchange/fill") }
        assertEquals(1, fills.size, "$requests")
        assertTrue(fills.single().contains("\"id\":\"best\"") && fills.single().contains("\"quantity\":20"), fills.single())
        assertTrue(requests.none { it.contains("/grandexchange/create") || it.contains("sell-order") }, "nothing listed: $requests")
        assertEquals(20, ctx.state.recycled)
    }

    private fun character(gold: Int) = Character(
        name = "Ront", account = "account", skin = "skin", level = 12, xp = 0, maxXp = 100,
        gold = gold, speed = 0,
        miningLevel = 1, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 1, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 1, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 1, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 1, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 1, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 1, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 1, alchemyXp = 0, alchemyMaxXp = 100,
        hp = 185, maxHp = 185, haste = 0, criticalStrike = 0, wisdom = 0,
        prospecting = 0, initiative = 0, threat = 0,
        attackFire = 0, attackEarth = 0, attackWater = 0, attackAir = 0,
        dmg = 0, dmgFire = 0, dmgEarth = 0, dmgWater = 0, dmgAir = 0,
        resFire = 0, resEarth = 0, resWater = 0, resAir = 0,
        x = 0, y = 0, layer = "overworld", mapId = 1, cooldown = 0,
        cooldownExpiration = Instant.fromEpochMilliseconds(0),
        weaponSlot = "", runeSlot = "", shieldSlot = "", helmetSlot = "",
        bodyArmorSlot = "", legArmorSlot = "", bootsSlot = "", ring1Slot = "",
        ring2Slot = "", amuletSlot = "", artifact1Slot = "", artifact2Slot = "",
        artifact3Slot = "", utility1Slot = "", utility1SlotQuantity = 0,
        utility2Slot = "", utility2SlotQuantity = 0, bagSlot = "",
        task = "", taskType = "", taskProgress = 0, taskTotal = 0,
        inventoryMaxItems = 100, inventory = emptyList(),
    )
}
