package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.Condition
import com.artifactsmmo.client.models.CraftInfo
import com.artifactsmmo.client.models.DropRate
import com.artifactsmmo.client.models.InventorySlot
import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.models.MapAccess
import com.artifactsmmo.client.models.MapContent
import com.artifactsmmo.client.models.MapInfo
import com.artifactsmmo.client.models.MapInteraction
import com.artifactsmmo.client.models.Resource
import com.artifactsmmo.client.models.SimpleEffect
import com.artifactsmmo.client.models.SimpleItem
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Task Master item tasks that cook the task item used to craft without the cooking tool. */
@OptIn(kotlin.time.ExperimentalTime::class)
class TaskMasterCraftToolTest {

    @Test
    fun cookingTaskItemEquipsCookingToolBeforeCrafting() = runTest {
        val (requests, outcome) = runStep(TaskMasterConfig())
        assertTrue(requests.any { it.contains("/action/equip") && it.contains("copper_spatula") },
            "should equip the cooking tool before crafting: $requests / $outcome")
        assertTrue(requests.none { it.contains("/action/task/cancel") }, "nothing skip-listed: $requests")
    }

    @Test
    fun skipListedTaskItemIsCancelled() = runTest {
        val (requests, _) = runStep(TaskMasterConfig(skipItems = listOf("cooked_gudgeon")))
        assertTrue(requests.any { it.contains("/action/task/cancel") }, "skip-listed item task should be cancelled: $requests")
        assertTrue(requests.none { it.contains("/action/equip") || it.contains("/action/crafting") }, "no work on it: $requests")
    }

    @Test
    fun skipListedIngredientCancelsOnlyWhenEnabled() = runTest {
        val (cancelled, _) = runStep(TaskMasterConfig(skipItems = listOf("gudgeon")))
        assertTrue(cancelled.any { it.contains("/action/task/cancel") }, "ingredient on skip list: $cancelled")
        val (kept, _) = runStep(TaskMasterConfig(skipItems = listOf("gudgeon"), skipIngredients = false))
        assertTrue(kept.none { it.contains("/action/task/cancel") }, "ingredient matching off: $kept")
    }

    @Test
    fun cookingToolSwapWaitsForInventoryRoom() = runTest {
        val (full, _) = equipToolWith(gudgeon = 98) // 98 + spatula + coin = 100/100
        assertTrue(full.none { it.contains("/action/equip") }, "no room to unequip the net: $full")
        val (room, _) = equipToolWith(gudgeon = 97)
        assertTrue(room.any { it.contains("/action/equip") && it.contains("copper_spatula") }, "room for the swap: $room")
    }

    private suspend fun kotlinx.coroutines.test.TestScope.equipToolWith(gudgeon: Int): Pair<List<String>, Result<Character>> {
        val requests = mutableListOf<String>()
        val (helper, _) = harness(TaskMasterConfig(), requests)
        val char = character().copy(inventory = listOf(
            InventorySlot(1, "gudgeon", gudgeon), InventorySlot(2, "copper_spatula", 1), InventorySlot(3, "tasks_coin", 1)))
        val outcome = runCatching { helper.ensureCraftingToolEquipped("Ront", "cooking", char, allowBank = false) }
        return requests to outcome
    }

    private suspend fun kotlinx.coroutines.test.TestScope.runStep(config: TaskMasterConfig): Pair<List<String>, Result<StepResult>> {
        val requests = mutableListOf<String>()
        val (helper, char) = harness(config, requests)
        val executor = TaskMasterExecutor(helper, GatheringExecutor(helper), FightingExecutor(helper))

        // The mock rejects every action, so the step errors out after its first one.
        val outcome = runCatching { executor.executeStep("Ront", TaskType.TaskMaster(type = "items"), {}, previousChar = char) }
        return requests to outcome
    }

    private fun kotlinx.coroutines.test.TestScope.harness(config: TaskMasterConfig, requests: MutableList<String>): Pair<ActionHelper, Character> {
        val spatula = Item(
            name = "Copper Spatula", code = "copper_spatula", level = 1, type = "weapon", subtype = "tool",
            description = "", tradeable = true,
            conditions = listOf(Condition(code = "cooking_level", operator = "gt", value = 0)),
            effects = listOf(SimpleEffect("cooking_crafting", -10, "")),
        )
        val cooked = Item(
            name = "Cooked Gudgeon", code = "cooked_gudgeon", level = 1, type = "consumable", subtype = "food",
            description = "", tradeable = true,
            craft = CraftInfo(skill = "cooking", level = 1, items = listOf(SimpleItem("gudgeon", 1)), quantity = 1),
        )
        val spot = Resource(name = "Gudgeon Spot", code = "gudgeon_spot", skill = "fishing", level = 1,
            drops = listOf(DropRate(code = "gudgeon", rate = 1, minQuantity = 1, maxQuantity = 1)))
        val char = character()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            val body = (req.body as? TextContent)?.text.orEmpty()
            requests += "${req.method.value} $path $body"
            when {
                path == "/items/cooked_gudgeon" ->
                    respond("""{"data":${Json.encodeToString(Item.serializer(), cooked)}}""", HttpStatusCode.OK, json)
                path == "/items" && req.url.parameters["type"] == "weapon" ->
                    respond("""{"data":${Json.encodeToString(ListSerializer(Item.serializer()), listOf(spatula))},"pages":1}""",
                        HttpStatusCode.OK, json)
                path == "/resources" && req.url.parameters["drop"] == "gudgeon" ->
                    respond("""{"data":${Json.encodeToString(ListSerializer(Resource.serializer()), listOf(spot))},"pages":1}""",
                        HttpStatusCode.OK, json)
                path == "/resources" -> respond("""{"data":[],"pages":1}""", HttpStatusCode.OK, json)
                path == "/characters/Ront" ->
                    respond("""{"data":${Json.encodeToString(Character.serializer(), char)}}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
        val taskMaster = MapInfo(
            mapId = 2, name = "Task master", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("tasks_master", "items")),
        )
        val workshop = MapInfo(
            mapId = 1, name = "Kitchen", skin = "", x = 0, y = 0, layer = "overworld",
            access = MapAccess(type = "standard"), interactions = MapInteraction(content = MapContent("workshop", "cooking")),
        )
        val helper = ActionHelper(client, ContentCache(client.content).apply { setMaps(listOf(workshop, taskMaster)) }, BankState(client, this))
        helper.taskMasterConfig = config
        return helper to char
    }

    private fun character() = Character(
        name = "Ront", account = "account", skin = "skin", level = 12, xp = 0, maxXp = 100,
        gold = 0, speed = 0,
        miningLevel = 1, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 1, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 5, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 1, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 1, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 1, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 5, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 1, alchemyXp = 0, alchemyMaxXp = 100,
        hp = 185, maxHp = 185, haste = 0, criticalStrike = 0, wisdom = 0,
        prospecting = 0, initiative = 0, threat = 0,
        attackFire = 0, attackEarth = 0, attackWater = 0, attackAir = 0,
        dmg = 0, dmgFire = 0, dmgEarth = 0, dmgWater = 0, dmgAir = 0,
        resFire = 0, resEarth = 0, resWater = 0, resAir = 0,
        x = 0, y = 0, layer = "overworld", mapId = 1, cooldown = 0,
        cooldownExpiration = Instant.fromEpochMilliseconds(0),
        weaponSlot = "fishing_net", runeSlot = "", shieldSlot = "", helmetSlot = "",
        bodyArmorSlot = "", legArmorSlot = "", bootsSlot = "", ring1Slot = "",
        ring2Slot = "", amuletSlot = "", artifact1Slot = "", artifact2Slot = "",
        artifact3Slot = "", utility1Slot = "", utility1SlotQuantity = 0,
        utility2Slot = "", utility2SlotQuantity = 0, bagSlot = "",
        task = "cooked_gudgeon", taskType = "items", taskProgress = 0, taskTotal = 10,
        inventoryMaxItems = 100,
        inventory = listOf(InventorySlot(1, "gudgeon", 10), InventorySlot(2, "copper_spatula", 1), InventorySlot(3, "tasks_coin", 1)),
    )
}
