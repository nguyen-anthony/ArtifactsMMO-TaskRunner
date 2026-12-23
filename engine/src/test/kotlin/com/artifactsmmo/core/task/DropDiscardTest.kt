package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.InventorySlot
import com.artifactsmmo.client.models.Item
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Unwanted drops (feather, raw_chicken while farming eggs) are deleted instead of banked. */
@OptIn(kotlin.time.ExperimentalTime::class)
class DropDiscardTest {

    @Test
    fun taskKeepsOverrideTheAccountListWhichAppliesPerActivity() {
        val config = DiscardConfig(items = listOf("feather", "raw_chicken"), fights = true, gathering = false)
        assertEquals(setOf("raw_chicken", "golden_egg"),
            DropDiscard.codes(config, gathering = false, taskDiscard = listOf("golden_egg"), taskKeep = listOf("feather")))
        assertEquals(emptySet(), DropDiscard.codes(config, gathering = true))
    }

    @Test
    fun deletesListedLootOncePerCodeButNeverFoodToolsOrGear() = runTest {
        val requests = mutableListOf<String>()
        val helper = helper(requests, inventory())
        val codes = setOf("feather", "raw_chicken", "cooked_chicken", "wooden_stick", "iron_axe", "mystery")

        helper.discardFromInventory("Ront", inventory(), codes)

        val deletes = requests.filter { it.contains("/action/delete") }
        assertEquals(2, deletes.size, "one delete per discarded code: $deletes")
        assertTrue(deletes.any { it.contains("\"feather\"") && it.contains("\"quantity\":60") }, "both feather stacks merged: $deletes")
        assertTrue(deletes.any { it.contains("\"raw_chicken\"") }, "$deletes")
    }

    @Test
    fun gatheringDeletesDiscardsInPlaceInsteadOfBanking() = runTest {
        val requests = mutableListOf<String>()
        val char = inventory()
        val helper = helper(requests, char).apply { discardConfig = DiscardConfig(items = listOf("feather", "raw_chicken")) }

        // After the deletes the rest of the step hits unmocked endpoints; only the first actions matter.
        runCatching { GatheringExecutor(helper).executeStep("Ront", TaskType.Gather("woodcutting", "ash_tree", "Ash Tree"), {}, char) }

        assertTrue(requests.any { it.contains("/action/delete") }, "$requests")
        assertTrue(requests.none { it.contains("/action/bank/deposit") || it.contains("/action/move") }, "no bank trip: $requests")
    }

    private fun CoroutineScope.helper(requests: MutableList<String>, char: Character): ActionHelper {
        val items = mapOf(
            "feather" to item("feather", "resource", "mob"),
            "raw_chicken" to item("raw_chicken", "resource", "food"),
            "egg" to item("egg", "resource", "mob"),
            "cooked_chicken" to item("cooked_chicken", "consumable", "food"),
            "wooden_stick" to item("wooden_stick", "weapon", ""),
            "iron_axe" to item("iron_axe", "weapon", "tool"),
        )
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            val body = (req.body as? TextContent)?.text.orEmpty()
            requests += "${req.method.value} $path $body"
            val code = path.removePrefix("/items/")
            when {
                path.startsWith("/items/") && code in items ->
                    respond("""{"data":${Json.encodeToString(Item.serializer(), items.getValue(code))}}""", HttpStatusCode.OK, json)
                req.method == HttpMethod.Get && path == "/characters/Ront" ->
                    respond("""{"data":${Json.encodeToString(Character.serializer(), char)}}""", HttpStatusCode.OK, json)
                path == "/my/Ront/action/delete" -> {
                    val deleted = Json.parseToJsonElement(body).let { it as kotlinx.serialization.json.JsonObject }["code"].toString().trim('"')
                    val after = char.copy(inventory = char.inventory.filter { it.code != deleted })
                    respond(
                        """{"data":{"cooldown":{"total_seconds":1,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z",""" +
                            """"expiration":"1970-01-01T00:00:00Z","reason":"delete_item"},"item":{"code":"$deleted","quantity":1},""" +
                            """"character":${Json.encodeToString(Character.serializer(), after)}}}""",
                        HttpStatusCode.OK, json,
                    )
                }
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        return ActionHelper(client, ContentCache(client.content), BankState(client, this))
    }

    private fun item(code: String, type: String, subtype: String) = Item(
        name = code, code = code, level = 1, type = type, subtype = subtype, description = "", tradeable = true,
    )

    /** 95/100 units: 60 feathers (two stacks), 20 raw chicken, 5 eggs, food, a weapon and a tool. */
    private fun inventory() = Character(
        name = "Ront", account = "account", skin = "skin", level = 20, xp = 0, maxXp = 100,
        gold = 0, speed = 0,
        miningLevel = 1, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 1, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 1, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 1, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 1, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 1, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 1, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 1, alchemyXp = 0, alchemyMaxXp = 100,
        hp = 300, maxHp = 300, haste = 0, criticalStrike = 0, wisdom = 0,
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
            InventorySlot(1, "feather", 40), InventorySlot(2, "feather", 20), InventorySlot(3, "raw_chicken", 20),
            InventorySlot(4, "egg", 5), InventorySlot(5, "cooked_chicken", 8), InventorySlot(6, "wooden_stick", 1),
            InventorySlot(7, "iron_axe", 1),
        ),
    )
}
