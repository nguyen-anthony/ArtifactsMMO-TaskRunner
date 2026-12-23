package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.InventorySlot
import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.models.MapAccess
import com.artifactsmmo.client.models.MapContent
import com.artifactsmmo.client.models.MapInfo
import com.artifactsmmo.client.models.MapInteraction
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(kotlin.time.ExperimentalTime::class)
class BankUseTest {

    @Test
    fun usesOnlyWhatIsLeftOfTheRequest() = runTest {
        val (requests, _) = run(item("mushroom_soup", "consumable"), held = 80, task = TaskType.BankUse("mushroom_soup", "Mushroom Soup", 300, usedSoFar = 250))
        val use = requests.single { it.contains("/action/use") }
        assertTrue(use.contains("\"mushroom_soup\"") && use.contains("\"quantity\":50"), use)
    }

    @Test
    fun nonConsumableIsRejectedWithoutActions() = runTest {
        val (requests, result) = run(item("iron_sword", "weapon"), held = 1, task = TaskType.BankUse("iron_sword", "Iron Sword", 1))
        assertIs<StepResult.Failed>(result.getOrNull())
        assertTrue(requests.none { it.startsWith("POST") }, "$requests")
    }

    @Test
    fun finishedRequestCompletes() = runTest {
        val (_, result) = run(item("small_bag_of_gems", "consumable"), held = 0, task = TaskType.BankUse("small_bag_of_gems", "Small Bag", 5, usedSoFar = 5))
        assertEquals(StepResult.QuickTaskComplete, result.getOrNull())
    }

    @Test
    fun expansionTopsUpGoldFromTheBankThenBuys() = runTest {
        val requests = expand(TaskType.BankExpand(count = 1), gold = 30_000, cost = 100_000, bankGold = 500_000, buyOk = true)
        val posts = requests.filter { it.startsWith("POST") }
        assertEquals(2, posts.size, "$posts")
        assertTrue(posts[0].contains("/withdraw/gold") && posts[0].contains("\"quantity\":70000"), posts[0])
        assertTrue(posts[1].contains("/action/bank/buy_expansion"), posts[1])
    }

    @Test
    fun expansionAboveTheCapOrUnaffordableIsRefusedWithoutActions() = runTest {
        for ((task, bankGold) in listOf(TaskType.BankExpand(1, maxCost = 90_000) to 500_000, TaskType.BankExpand(1) to 10_000)) {
            val requests = mutableListOf<String>()
            val result = runCatching { expandResult(task, 0, 100_000, bankGold, requests) }
            assertIs<StepResult.Failed>(result.getOrNull())
            assertTrue(requests.none { it.startsWith("POST") }, "$requests")
        }
    }

    @Test
    fun taskExchangeStopsOnMissingCoinsAndBanksTheRewards() = runTest {
        val (requests, result) = exchange(TaskType.TaskExchange(count = 5), held = 12, bankCoins = 0, okExchanges = 1)
        assertEquals(StepResult.Crafted(count = 0, recycled = 1), result.getOrThrow())
        assertEquals(2, requests.count { it.contains("/action/task/exchange") }, "$requests")
        assertTrue(requests.last().contains("/action/bank/deposit/item"), "$requests")
    }

    @Test
    fun taskExchangeWithdrawsOnlyTheBatchAndRespectsTheReserve() = runTest {
        val (requests, _) = exchange(TaskType.TaskExchange(count = 3), held = 0, bankCoins = 100, okExchanges = 3)
        val withdraw = requests.single { it.contains("/withdraw/item") }
        assertTrue(withdraw.contains("\"quantity\":18"), withdraw)
        assertEquals(3, requests.count { it.contains("/action/task/exchange") })

        val (refused, result) = exchange(TaskType.TaskExchange(count = 3, keepCoins = 5), held = 0, bankCoins = 10, okExchanges = 3)
        assertIs<StepResult.Failed>(result.getOrNull())
        assertTrue(refused.none { it.startsWith("POST") }, "$refused")
    }

    private suspend fun TestScope.exchange(task: TaskType.TaskExchange, held: Int, bankCoins: Int, okExchanges: Int): Pair<List<String>, Result<StepResult>> {
        val requests = mutableListOf<String>()
        val char = character(if (held > 0) listOf(InventorySlot(1, "tasks_coin", held)) else emptyList())
        val charJson = Json.encodeToString(Character.serializer(), char)
        val cooldown = """{"total_seconds":3,"remaining_seconds":3,"started_at":"2026-01-01T00:00:00Z","expiration":"2026-01-01T00:00:03Z","reason":"task"}"""
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        var exchanges = 0
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path ${(req.body as? TextContent)?.text.orEmpty()}"
            when {
                path == "/characters/Ront" -> respond("""{"data":$charJson}""", HttpStatusCode.OK, json)
                path == "/my/bank/items" -> respond("""{"data":[{"code":"tasks_coin","quantity":$bankCoins}],"pages":1}""", HttpStatusCode.OK, json)
                path.endsWith("/withdraw/item") || path.endsWith("/deposit/item") ->
                    respond("""{"data":{"cooldown":$cooldown,"items":[],"bank":[],"character":$charJson}}""", HttpStatusCode.OK, json)
                path.endsWith("/action/task/exchange") ->
                    if (exchanges++ < okExchanges) {
                        respond("""{"data":{"cooldown":$cooldown,"rewards":{"items":[{"code":"jasper_crystal","quantity":1}],"gold":0},"character":$charJson}}""", HttpStatusCode.OK, json)
                    } else respond("""{"error":{"code":478,"message":"Missing required item(s)."}}""", HttpStatusCode.fromValue(478), json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val bank = MapInfo(
            mapId = 1, name = "Bank", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("bank", "bank")),
        )
        val master = MapInfo(
            mapId = 2, name = "Task Master", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("tasks_master", "items")),
        )
        val bankState = BankState(client, this).also { it.refresh() }
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(bank, master)) }, bankState)
        val result = runCatching { BankExecutor(helper).executeTaskExchange("Ront", task) {} }
        return requests to result
    }

    private suspend fun TestScope.expand(task: TaskType.BankExpand, gold: Int, cost: Int, bankGold: Int, buyOk: Boolean): List<String> {
        val requests = mutableListOf<String>()
        val result = runCatching { expandResult(task, gold, cost, bankGold, requests) }
        if (buyOk) assertEquals(StepResult.Crafted(count = 0, recycled = 1), result.getOrThrow())
        return requests
    }

    private suspend fun TestScope.expandResult(task: TaskType.BankExpand, gold: Int, cost: Int, bankGold: Int, requests: MutableList<String>): StepResult {
        val char = character(emptyList()).copy(gold = gold)
        val charJson = Json.encodeToString(Character.serializer(), char)
        val cooldown = """{"total_seconds":3,"remaining_seconds":3,"started_at":"2026-01-01T00:00:00Z","expiration":"2026-01-01T00:00:03Z","reason":"buy_bank_expansion"}"""
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path ${(req.body as? TextContent)?.text.orEmpty()}"
            when {
                path == "/characters/Ront" -> respond("""{"data":$charJson}""", HttpStatusCode.OK, json)
                path == "/my/bank" -> respond("""{"data":{"slots":150,"expansions":2,"next_expansion_cost":$cost,"gold":$bankGold}}""", HttpStatusCode.OK, json)
                path.endsWith("/withdraw/gold") -> respond("""{"data":{"cooldown":$cooldown,"bank":{"quantity":0},"character":$charJson}}""", HttpStatusCode.OK, json)
                path.endsWith("/buy_expansion") -> respond("""{"data":{"cooldown":$cooldown,"transaction":{"price":$cost},"character":$charJson}}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val bank = MapInfo(
            mapId = 1, name = "Bank", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("bank", "bank")),
        )
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(bank)) }, BankState(client, this))
        return BankExecutor(helper).executeBankExpand("Ront", task) {}
    }

    private suspend fun TestScope.run(item: Item, held: Int, task: TaskType.BankUse): Pair<List<String>, Result<StepResult>> {
        val requests = mutableListOf<String>()
        val char = character(listOf(InventorySlot(1, item.code, held)))
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path ${(req.body as? TextContent)?.text.orEmpty()}"
            when (path) {
                "/items/${item.code}" -> respond("""{"data":${Json.encodeToString(Item.serializer(), item)}}""", HttpStatusCode.OK, json)
                "/characters/Ront" -> respond("""{"data":${Json.encodeToString(Character.serializer(), char)}}""", HttpStatusCode.OK, json)
                "/my/bank/items" -> respond("""{"data":[],"pages":1}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val bank = MapInfo(
            mapId = 1, name = "Bank", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("bank", "bank")),
        )
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(bank)) }, BankState(client, this))
        // The mock rejects the use action itself, so a batch ends in an error after sending it.
        val result = runCatching { BankExecutor(helper).executeBankUse("Ront", task) {} }
        return requests to result
    }

    private fun item(code: String, type: String) = Item(
        name = code, code = code, level = 1, type = type, subtype = "", description = "", tradeable = true,
    )

    @Test
    fun hasItemGateAcceptsAnEquippedCopy() = runTest {
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = MockEngine { respond("", HttpStatusCode.NotFound) })
        val helper = ActionHelper(client, ContentCache(client.content), BankState(client, this))
        val gate = listOf(com.artifactsmmo.client.models.Condition("cultist_cloak", "has_item", 1))
        val bare = character(emptyList())

        assertEquals(false, helper.gateSatisfiable(bare)(gate))
        assertEquals(true, helper.gateSatisfiable(bare.copy(bodyArmorSlot = "cultist_cloak"))(gate))
        assertEquals(true, helper.gateSatisfiable(bare.copy(inventory = listOf(InventorySlot(1, "cultist_cloak", 1))))(gate))
    }

    private fun character(inventory: List<InventorySlot>) = Character(
        name = "Ront", account = "account", skin = "skin", level = 44, xp = 0, maxXp = 100,
        gold = 0, speed = 0,
        miningLevel = 1, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 1, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 1, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 1, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 1, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 1, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 1, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 1, alchemyXp = 0, alchemyMaxXp = 100,
        hp = 500, maxHp = 500, haste = 0, criticalStrike = 0, wisdom = 0,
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
        inventoryMaxItems = 100,
        inventory = inventory,
    )
}
