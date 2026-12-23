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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Boss restock banked the tool kit as loot, so the tool-kit sync kept fetching it back. */
@OptIn(kotlin.time.ExperimentalTime::class)
class BossRestockToolKitTest {

    @Test
    fun bossRestockDepositsLootButKeepsTools() = runTest {
        val requests = mutableListOf<String>()
        val items = mapOf(
            "gold_axe" to item("gold_axe", "weapon", "tool"),
            "golden_gloves" to item("golden_gloves", "weapon", "tool"),
            "feather" to item("feather", "resource", "mob"),
        )
        val char = character()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path ${(req.body as? TextContent)?.text.orEmpty()}"
            val code = path.removePrefix("/items/")
            when {
                path.startsWith("/items/") && code in items ->
                    respond("""{"data":${Json.encodeToString(Item.serializer(), items.getValue(code))}}""", HttpStatusCode.OK, json)
                path == "/characters/Ront" ->
                    respond("""{"data":${Json.encodeToString(Character.serializer(), char)}}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val bank = MapInfo(
            mapId = 1, name = "Bank", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("bank", "bank")),
        )
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(bank)) }, BankState(client, this))
        val task = TaskType.BossFight(
            monsterCode = "lich", monsterName = "Lich", initiatorName = "Ront",
            participantNames = emptyList(), isInitiator = false,
        )

        // The mock rejects the deposit, so the restock stops right after it.
        runCatching { FightingExecutor(helper).restockForBossFight("Ront", task) {} }

        val deposit = requests.firstOrNull { it.contains("/action/bank/deposit") }
        assertTrue(deposit != null && deposit.contains("feather"), "loot should be banked: $requests")
        assertTrue(!deposit.contains("gold_axe") && !deposit.contains("golden_gloves"), "tools stay in the kit: $deposit")
    }

    private fun item(code: String, type: String, subtype: String) = Item(
        name = code, code = code, level = 1, type = type, subtype = subtype, description = "", tradeable = true,
    )

    private fun character() = Character(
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
        inventory = listOf(
            InventorySlot(1, "gold_axe", 1), InventorySlot(2, "golden_gloves", 1), InventorySlot(3, "feather", 5),
        ),
    )
}
