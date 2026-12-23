package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.CampaignRun
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(kotlin.time.ExperimentalTime::class)
class SafeCampaignOpsTest {
    private class Fixture(scope: TestScope) : AutoCloseable {
        var char = ProgressionSnapshotReaderTest().character().copy(x = 2, y = 0)
        var bank = emptyMap<String, Int>()
        var available: Map<String, Int>? = null
        var progress = 0
        var season = 9
        var completeQueue = true
        var tasks = emptyList<QueuedTask>()
        val posts = mutableListOf<String>()
        val maps = listOf(tile(0, "bank", "bank"), tile(1, "workshop", "alchemy"), tile(2, "resource", "ore_rocks"))
        val potion = ProgressionFixtures.item("potion", "alchemy", 30)
        val ore = Item("Ore", "ore", 1, "resource", "", "", tradeable = true)
        val json = Json { encodeDefaults = true }
        val configs = TypedConfigs(object : ConfigStore {
            val map = mutableMapOf<String, MutableMap<String, JsonElement>>()
            override suspend fun list(kind: String) = map[kind].orEmpty().toMap()
            override suspend fun put(kind: String, key: String, value: JsonElement) { map.getOrPut(kind) { mutableMapOf() }[key] = value }
            override suspend fun delete(kind: String, key: String) { map[kind]?.remove(key) }
        })
        val run = CampaignRun("slice", "goal", 9, "9.0.0", "craft", "crafting", "potion", 100,
            0, 1, "crafter", 100, setOf("ore", "potion"), setOf("ore_rocks"), 1_000, 100_000, taskId = 1)
        val client: ArtifactsMMOClient = ArtifactsMMOClient(token = "mock", characterCacheTtlMillis = 0, engine = MockEngine { request ->
            val path = request.url.encodedPath
            val headers = headersOf(HttpHeaders.ContentType, "application/json")
            fun response(body: String) = respond("""{"data":$body}""", HttpStatusCode.OK, headers)
            if (request.method == HttpMethod.Get) return@MockEngine when (path) {
                "/characters/crafter" -> response(json.encodeToString(Character.serializer(), char))
                "/items/potion" -> response(json.encodeToString(Item.serializer(), potion))
                else -> error("Unexpected GET $path")
            }
            assertEquals(HttpMethod.Post, request.method)
            posts += path
            val body = request.body.toByteArray().decodeToString()
            val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
            fun setInventory(stock: Map<String, Int>) { char = char.copy(inventory = stock.filterValues { it > 0 }.entries.mapIndexed { i, it -> InventorySlot(i, it.key, it.value) }) }
            fun inventory() = char.inventory.associate { it.code to it.quantity }
            when (path) {
                "/my/crafter/action/gathering" -> {
                    assertEquals(2, char.x)
                    setInventory(inventory() + ("ore" to ((inventory()["ore"] ?: 0) + 2)))
                    response("""{"cooldown":$cooldown,"details":{"xp":10,"items":[{"code":"ore","quantity":2}]},"character":${json.encodeToString(Character.serializer(), char)}}""")
                }
                "/my/crafter/action/move" -> {
                    val move = json.parseToJsonElement(body).jsonObject
                    char = char.copy(x = move.getValue("x").jsonPrimitive.int, y = move.getValue("y").jsonPrimitive.int)
                    val tile = maps.single { it.x == char.x }
                    response("""{"cooldown":$cooldown,"destination":${json.encodeToString(MapInfo.serializer(), tile)},"path":[],"character":${json.encodeToString(Character.serializer(), char)}}""")
                }
                "/my/crafter/action/crafting" -> {
                    assertEquals(1, char.x)
                    val craft = json.parseToJsonElement(body).jsonObject
                    assertEquals("potion", craft.getValue("code").jsonPrimitive.content)
                    assertEquals(1, craft.getValue("quantity").jsonPrimitive.int)
                    assertTrue((inventory()["ore"] ?: 0) >= 2)
                    setInventory(inventory() + ("ore" to ((inventory()["ore"] ?: 0) - 2)) + ("potion" to 1))
                    progress++
                    response("""{"cooldown":$cooldown,"details":{"xp":100,"items":[{"code":"potion","quantity":1}]},"character":${json.encodeToString(Character.serializer(), char)}}""")
                }
                "/my/crafter/action/bank/withdraw/item" -> {
                    assertEquals(0, char.x)
                    assertEquals(mapOf("ore" to 2), bankState.reservations.all().single().items)
                    assertTrue((bank["ore"] ?: 0) >= 2)
                    bank = bank + ("ore" to ((bank["ore"] ?: 0) - 2))
                    setInventory(inventory() + ("ore" to 2))
                    response("""{"cooldown":$cooldown,"items":[{"code":"ore","quantity":2}],"bank":[],"character":${json.encodeToString(Character.serializer(), char)}}""")
                }
                else -> error("Forbidden action path: $path") // catches NPC/GE, teleport, equip, delete, recycle, fight
            }
        })
        val cache = ContentCache(client.content).also { it.setMaps(maps) }
        val bankState: BankState = BankState(client, scope.backgroundScope)
        val ops = SafeCampaignOps(client, ActionHelper(client, cache, bankState), configs, { snapshot() }, clock = { 1_000L })
        suspend fun initialize() { configs.putProgression(ProgressionFixtures.config) }
        fun snapshot() = ProgressionFixtures.snapshot().copy(
            status = GameStatus("9.0.0", GameSeason(season, "Season")),
            achievements = listOf(ProgressionFixtures.achievement("craft", "crafting", "potion", 100, progress)),
            items = listOf(ore, potion), bankItems = bank, availableBank = available ?: bank,
            characters = listOf(ProgressionFixtures.character().copy(inventory = char.inventory.associate { it.code to it.quantity })),
            queuedTasks = tasks, queueCoverageComplete = completeQueue)
        override fun close() { client.close() }
        companion object {
            fun tile(x: Int, type: String, code: String) = MapInfo(x, code, "", x, 0, "overworld", MapAccess("standard"), MapInteraction(MapContent(type, code)))
        }
    }

    @Test fun `gather material walk craft verify uses only explicitly allowed action endpoints`() = runTest {
        Fixture(this).use { h ->
            h.initialize()
            val actions = mutableListOf<String>()
            repeat(3) {
                val observation = h.ops.inspect(h.run, 1)
                assertNull(observation.blocker)
                val action = assertNotNull(observation.action)
                actions += action.kind
                h.ops.perform(h.run, action)
                h.ops.release(1)
            }
            val final = h.ops.inspect(h.run, 1)
            assertEquals(listOf("gather", "move", "craft"), actions)
            assertEquals(1, final.progress)
            assertNull(final.action)
            assertEquals(3, h.posts.size)
        }
    }

    @Test fun `bank inputs are freshly reserved before a bounded withdrawal`() = runTest {
        Fixture(this).use { h ->
            h.initialize()
            h.char = h.char.copy(x = 0)
            h.bank = mapOf("ore" to 2)
            val action = assertNotNull(h.ops.inspect(h.run, 1).action)
            assertEquals("withdraw", action.kind)
            h.ops.perform(h.run, action)
            h.ops.release(1)
            assertTrue(h.bankState.reservations.all().isEmpty())
            assertEquals(2, h.char.inventory.single().quantity)
        }
    }

    @Test fun `competing reservation prevents withdrawal and never falls back to NPC purchase`() = runTest {
        Fixture(this).use { h ->
            h.initialize()
            h.char = h.char.copy(x = 0)
            h.bank = mapOf("ore" to 2)
            val action = assertNotNull(h.ops.inspect(h.run, 1).action)
            h.bankState.reservations.reserve("other", setOf("other"), mapOf("ore" to 2), h.bank)
            assertFailsWith<IllegalArgumentException> { h.ops.perform(h.run, action) }
            assertTrue(h.posts.isEmpty())
            h.ops.release(1)
        }
    }

    @Test fun `protected threshold stock is not consumed by campaign crafting`() = runTest {
        Fixture(this).use { h ->
            h.initialize()
            h.char = h.char.copy(x = 0)
            h.bank = mapOf("ore" to 2)
            h.configs.putThreshold(BankThreshold("ore", 2, ThresholdAction.GATHER, 10))
            val observation = h.ops.inspect(h.run, 1)
            assertNotEquals("withdraw", observation.action?.kind)
            assertTrue(h.posts.isEmpty())
        }
    }

    @Test fun `season change partial queue paid routes and competing consumers fail closed`() = runTest {
        Fixture(this).use { h ->
            h.initialize()
            h.season = 10
            assertFailsWith<IllegalArgumentException> { h.ops.inspect(h.run, 1) }
            h.season = 9
            h.completeQueue = false
            assertFailsWith<IllegalArgumentException> { h.ops.inspect(h.run, 1) }
            h.completeQueue = true
            val spec = TaskSpec.GeSell("ore", 100, 1)
            h.tasks = listOf(QueuedTask(2, spec.typeName, spec.toJson(), 50, TaskSource.MANUAL, TaskStatus.PENDING, createdAtMillis = 0, updatedAtMillis = 0))
            assertFailsWith<IllegalArgumentException> { h.ops.inspect(h.run, 1) }
            h.tasks = emptyList()
            // Removing the connecting tile makes the workshop unreachable on foot.
            h.cache.setMaps(listOf(h.maps[0], h.maps[2]))
            h.char = h.char.copy(inventory = listOf(InventorySlot(0, "ore", 2)))
            assertNotNull(h.ops.inspect(h.run, 1).blocker)
            assertTrue(h.posts.isEmpty())
        }
    }
}
