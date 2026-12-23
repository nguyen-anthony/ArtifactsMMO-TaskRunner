package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
import com.artifactsmmo.client.gateway.Clock
import com.artifactsmmo.client.gateway.RateLimiter
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.worker.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/**
 * Uneven account: mining 10 and jewelry 20. The necklace (jewelry 28) needs a gold bar (mining 15).
 * Ladder: gather iron (mining 10→15), craft ring_a (jewelry 20→25), craft ring_b (25→28), achievement.
 */
@OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CampaignLadderTest {
    private class Fixture(scope: TestScope) : AutoCloseable {
        var now = 1_000L
        var char = ProgressionSnapshotReaderTest().character().copy(x = 0, miningLevel = 10, jewelrycraftingLevel = 20, miningXp = 0, jewelrycraftingXp = 0)
        var progress = 0
        var bank = emptyMap<String, Int>()
        var gainXp = true
        var loseResponseOn: String? = null
        val posts = mutableListOf<String>()
        val actions = mutableListOf<String>()
        val items = listOf(
            Item("Ore", "ore", 1, "resource", "", "", tradeable = true),
            Item("Iron ore", "iron_ore", 10, "resource", "", "", tradeable = true),
            ProgressionFixtures.item("gold_bar", "mining", 15, "ore", 1),
            ProgressionFixtures.item("ring_a", "jewelrycrafting", 20, "ore", 1),
            ProgressionFixtures.item("ring_b", "jewelrycrafting", 25, "ore", 1),
            ProgressionFixtures.item("necklace", "jewelrycrafting", 28, "gold_bar", 1))
        val resources = listOf(
            Resource("Ore", "ore_rocks", "mining", 1, listOf(DropRate("ore", 1, 2, 2))),
            Resource("Iron", "iron_rocks", "mining", 10, listOf(DropRate("iron_ore", 1, 1, 1))),
            Resource("Ash", "ash_tree", "woodcutting", 1, listOf(DropRate("ore", 1, 1, 1))))
        val json = Json { encodeDefaults = true }
        val configs = TypedConfigs(object : ConfigStore {
            val map = mutableMapOf<String, MutableMap<String, JsonElement>>()
            override suspend fun list(kind: String) = map[kind].orEmpty().toMap()
            override suspend fun put(kind: String, key: String, value: JsonElement) { map.getOrPut(kind) { mutableMapOf() }[key] = value }
            override suspend fun delete(kind: String, key: String) { map[kind]?.remove(key) }
        })
        val queue = FakeTaskQueue { now }
        val maps = listOf(tile(0, "bank", "bank"), tile(1, "workshop", "jewelrycrafting"), tile(2, "resource", "ore_rocks"),
            tile(3, "workshop", "mining"), tile(4, "resource", "iron_rocks"))
        val client: ArtifactsMMOClient = ArtifactsMMOClient(token = "mock", characterCacheTtlMillis = 0,
            rateLimiter = RateLimiter(clock = Clock { scope.testScheduler.currentTime }),
            engine = MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(scope.testScheduler)
                addHandler { request ->
                    val path = request.url.encodedPath
                    val headers = headersOf(HttpHeaders.ContentType, "application/json")
                    fun response(body: String) = respond("""{"data":$body}""", HttpStatusCode.OK, headers)
                    fun characterJson() = json.encodeToString(Character.serializer(), char)
                    if (request.method == HttpMethod.Get) return@addHandler when {
                        path == "/characters/crafter" -> response(characterJson())
                        path.startsWith("/items/") -> response(json.encodeToString(Item.serializer(), items.single { it.code == path.substringAfterLast('/') }))
                        path == "/my/bank/items" -> {
                            val rows = bank.filter { (code, n) -> n > 0 && request.url.parameters["item_code"]?.let { code == it } != false }
                            respond("""{"data":${json.encodeToString(rows.map { SimpleItem(it.key, it.value) })},"page":1,"pages":1,"total":${rows.size}}""", HttpStatusCode.OK, headers)
                        }
                        else -> error("Unexpected GET $path")
                    }
                    assertEquals(HttpMethod.Post, request.method)
                    val run = configs.campaignExecution().runs.last()
                    assertTrue(run.actionAttempts > posts.size, "durable debit precedes every POST")
                    posts += path
                    val body = json.parseToJsonElement(request.body.toByteArray().decodeToString().ifBlank { "{}" })
                    val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
                    val bag = char.inventory.associate { it.code to it.quantity }.toMutableMap()
                    fun save() { char = char.copy(inventory = bag.filterValues { it > 0 }.entries.mapIndexed { i, it -> InventorySlot(i, it.key, it.value) }) }
                    fun skill() = response("""{"cooldown":$cooldown,"details":{"xp":10,"items":[]},"character":${characterJson()}}""")
                    when (path.substringAfter("/action/")) {
                        "move" -> {
                            char = char.copy(x = body.jsonObject.getValue("x").jsonPrimitive.int, y = 0)
                            response("""{"cooldown":$cooldown,"destination":${json.encodeToString(MapInfo.serializer(), maps.single { it.x == char.x })},"path":[],"character":${characterJson()}}""")
                        }
                        "gathering" -> {
                            val node = maps.single { it.x == char.x }.interactions.content!!.code
                            actions += "gather:$node"
                            if (node == "iron_rocks") {
                                bag["iron_ore"] = (bag["iron_ore"] ?: 0) + 1
                                if (gainXp) char = char.copy(miningLevel = char.miningLevel + 1, miningXp = char.miningXp + 10)
                            } else bag["ore"] = (bag["ore"] ?: 0) + 2
                            save()
                            if (loseResponseOn == node) throw CancellationException("gathered; response lost")
                            skill()
                        }
                        "crafting" -> {
                            val code = body.jsonObject.getValue("code").jsonPrimitive.content
                            assertEquals(1, body.jsonObject.getValue("quantity").jsonPrimitive.int)
                            val recipe = items.single { it.code == code }.craft!!
                            assertTrue(CharacterUtils.getSkillLevel(char, recipe.skill!!)!! >= recipe.level!!, "never crafts a locked recipe: $code")
                            recipe.items.forEach { assertTrue((bag[it.code] ?: 0) >= it.quantity); bag[it.code] = bag.getValue(it.code) - it.quantity }
                            bag[code] = (bag[code] ?: 0) + 1
                            save()
                            actions += "craft:$code"
                            if (gainXp && code.startsWith("ring")) char = char.copy(jewelrycraftingLevel = char.jewelrycraftingLevel + 1, jewelrycraftingXp = char.jewelrycraftingXp + 10)
                            if (code == "necklace") progress++
                            if (loseResponseOn == code) throw CancellationException("crafted; response lost")
                            skill()
                        }
                        "bank/withdraw/item", "bank/deposit/item" -> {
                            assertEquals(0, char.x)
                            body.jsonArray.forEach { row ->
                                val code = row.jsonObject.getValue("code").jsonPrimitive.content
                                val n = row.jsonObject.getValue("quantity").jsonPrimitive.int
                                val withdraw = path.contains("withdraw")
                                if (withdraw) assertTrue((bank[code] ?: 0) >= n) else assertTrue((bag[code] ?: 0) >= n)
                                bank = bank + (code to ((bank[code] ?: 0) + if (withdraw) -n else n))
                                bag[code] = (bag[code] ?: 0) + if (withdraw) n else -n
                            }
                            save()
                            response("""{"cooldown":$cooldown,"items":[],"bank":[],"character":${characterJson()}}""")
                        }
                        else -> error("Forbidden action path $path")
                    }
                }
            }))
        val bankState = BankState(client, scope.backgroundScope, reservations = BankReservations(clock = { now }))
        val claims = CampaignCommitments(bankState.reservations)
        var controller = newController()
        val ops = SafeCampaignOps(client, ActionHelper(client, ContentCache(client.content).also { it.setMaps(maps) }, bankState), configs, { snapshot() }, { now })
        init { client.bank.beforeWithdrawItems = CampaignBankGuard(client, bankState.reservations)::check }
        fun newController() = CampaignController(configs, queue, { snapshot() }, { now }, claims::changed)
        suspend fun snapshot() = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement("craft", "crafting", "necklace", 100, progress)),
            characters = listOf(ProgressionFixtures.character().copy(
                levels = listOf("mining", "jewelrycrafting", "woodcutting").associateWith { CharacterUtils.getSkillLevel(char, it)!! },
                xp = mapOf("mining" to char.miningXp, "jewelrycrafting" to char.jewelrycraftingXp, "woodcutting" to char.woodcuttingXp),
                inventory = char.inventory.associate { it.code to it.quantity })),
            resources = resources, items = items, bankItems = bank.filterValues { it > 0 },
            availableBank = bankState.reservations.available(emptySet(), bank), queuedTasks = queue.list())
        val ladder = listOf(CampaignStageRequest("gather", "iron_rocks", 15, 10),
            CampaignStageRequest("craft", "ring_a", 25, 8), CampaignStageRequest("craft", "ring_b", 28, 5))
        suspend fun request(stages: List<CampaignStageRequest> = ladder, budget: Int = 120): CampaignStartRequest {
            configs.putProgression(ProgressionFixtures.config)
            val goal = ProgressionPlanner().plan(snapshot(), ProgressionFixtures.config).goals.single()
            return CampaignStartRequest(goal.id, "crafter", now, 1, budget, true, stages = stages)
        }
        suspend fun approve(stages: List<CampaignStageRequest> = ladder, budget: Int = 120) = controller.approve(request(stages, budget)).runs.last()
        suspend fun step(run: CampaignRun): StepOutcome {
            val task = requireNotNull(queue.get(requireNotNull(run.taskId)))
            return CampaignExecutor(controller, ops).step(ExecContext("crafter", task, TaskSpec.fromJson(task.spec), RunState()) {})
        }
        suspend fun finish(run: CampaignRun, limit: Int = 200): StepOutcome {
            repeat(limit) { val result = step(run); if (result !is StepOutcome.Continue) return result }
            error("Slice failed to stop")
        }
        override fun close() { client.close() }
        companion object {
            fun tile(x: Int, type: String, code: String) = MapInfo(x, code, "", x, 0, "overworld", MapAccess("standard"), MapInteraction(MapContent(type, code)))
        }
    }

    @Test fun `preview suggests an editable ordered ladder for uneven skills without creating work`() = runTest {
        Fixture(this).use { h ->
            h.configs.putProgression(ProgressionFixtures.config)
            val ladder = assertNotNull(ProgressionPlanner().plan(h.snapshot(), ProgressionFixtures.config).goals.single().ladder)
            assertEquals("crafter", ladder.character)
            assertTrue(ladder.complete, ladder.notes.toString())
            assertEquals(listOf("gather:iron_rocks:mining:10->15", "craft:ring_a:jewelrycrafting:20->28"),
                ladder.stages.map { "${it.kind}:${it.code}:${it.skill}:${it.fromLevel}->${it.targetLevel}" })
            assertTrue(ladder.stages.all { it.maxAttempts in 1..100 })
            // The suggestion is itself approvable as-is.
            val run = h.approve(ladder.stages.map { CampaignStageRequest(it.kind, it.code, it.targetLevel, it.maxAttempts) },
                budget = ladder.stages.sumOf { it.maxAttempts } + 10)
            assertEquals(2, run.stages.size)
            assertTrue(h.posts.isEmpty())
        }
    }

    @Test fun `uneven account unlocks an intermediate recipe climbs two training recipes and earns official credit`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            assertEquals(listOf("mining", "jewelrycrafting", "jewelrycrafting"), run.stages.map { it.skill })
            assertTrue("iron_ore" in run.allowedItems && "iron_rocks" in run.allowedResources)
            assertEquals(mapOf("ore" to 14), run.materialShortages, "8 ring_a + 5 ring_b + 1 bar inputs, worst case")
            h.controller.resume(run.id)
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(1, h.progress)
            val crafted = h.actions.filter { it.startsWith("craft:") }
            assertEquals(List(5) { "craft:ring_a" } + List(3) { "craft:ring_b" }, crafted.filter { it.contains("ring") },
                "switches recipe exactly at the official unlock; ring_b never crafted early")
            assertEquals(5, h.actions.count { it == "gather:iron_rocks" })
            assertTrue(crafted.indexOf("craft:gold_bar") < crafted.indexOf("craft:necklace"))
            val done = h.controller.run(run.id)
            assertEquals(listOf(5, 5, 3), done.stages.map { it.attempts })
            assertEquals(h.posts.size, done.actionAttempts)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `restart mid ladder resumes at the observed stage without repeating finished stages or refunding budgets`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            while (h.actions.count { it == "craft:ring_a" } < 2) h.step(run)
            val before = h.controller.run(run.id)
            h.controller = h.newController()
            h.controller.restoreCommitments()
            assertEquals(before.stages, h.controller.run(run.id).stages)
            assertEquals(before.actionAttempts, h.controller.run(run.id).actionAttempts)
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(5, h.actions.count { it == "gather:iron_rocks" }, "finished mining stage never reruns")
            assertEquals(5, h.actions.count { it == "craft:ring_a" })
            assertEquals(h.posts.size, h.controller.run(run.id).actionAttempts)
        }
    }

    @Test fun `lost stage response consumes its attempt and an external level jump skips remaining stages`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            h.loseResponseOn = "iron_rocks"
            assertFailsWith<CancellationException> { while (true) h.step(run) }
            h.loseResponseOn = null
            assertEquals(1, h.controller.run(run.id).stages[0].attempts)
            // Levels earned elsewhere (manual work) satisfy stages; no extra training actions.
            h.char = h.char.copy(miningLevel = 15, jewelrycraftingLevel = 28)
            h.controller = h.newController()
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(1, h.actions.count { it == "gather:iron_rocks" })
            assertTrue(h.actions.none { it.contains("ring") })
            assertEquals(1, h.progress)
        }
    }

    @Test fun `stage cap and no-XP bounds stop instead of extending or switching recipes`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve(listOf(CampaignStageRequest("gather", "iron_rocks", 15, 3),
                CampaignStageRequest("craft", "ring_a", 25, 8), CampaignStageRequest("craft", "ring_b", 28, 5)))
            h.controller.resume(run.id)
            val failed = assertIs<StepOutcome.Fail>(h.finish(run))
            assertTrue(failed.message.contains("Stage 1"), failed.message)
            assertEquals(3, h.actions.count { it == "gather:iron_rocks" })
            assertTrue(h.actions.none { it.startsWith("craft:") })
        }
        Fixture(this).use { h ->
            h.gainXp = false
            val run = h.approve()
            h.controller.resume(run.id)
            val failed = assertIs<StepOutcome.Fail>(h.finish(run))
            assertTrue(failed.message.contains("no official skill XP"), failed.message)
            assertEquals(3, h.actions.count { it == "gather:iron_rocks" })
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
        }
    }

    @Test fun `invalid ladders are rejected before any queue work`() = runTest {
        Fixture(this).use { h ->
            val iron = CampaignStageRequest("gather", "iron_rocks", 15, 10)
            val a = CampaignStageRequest("craft", "ring_a", 25, 8)
            val b = CampaignStageRequest("craft", "ring_b", 28, 5)
            val invalid = mapOf(
                "no ladder for locked skills" to emptyList(),
                "locked recipe before its unlock" to listOf(iron, b, a),
                "beyond needed level" to listOf(CampaignStageRequest("gather", "iron_rocks", 18, 10), a, b),
                "stage unlocks nothing" to listOf(CampaignStageRequest("gather", "ash_tree", 2, 5), iron, a, b),
                "mining 10->11 on ore is useful, but a later stage cannot exceed need" to listOf(
                    CampaignStageRequest("gather", "ore_rocks", 11, 5), CampaignStageRequest("gather", "iron_rocks", 16, 10), a),
                "over ten levels" to listOf(iron, CampaignStageRequest("craft", "ring_a", 31, 8)),
                "too many stages" to listOf(iron, a, b, a, b),
                "too many per skill" to listOf(iron, CampaignStageRequest("craft", "ring_a", 22, 4),
                    CampaignStageRequest("craft", "ring_a", 24, 4), CampaignStageRequest("craft", "ring_b", 28, 4)),
                "unknown kind" to listOf(CampaignStageRequest("fight", "chicken", 15, 5)),
                "trains the achievement itself" to listOf(iron, a, CampaignStageRequest("craft", "necklace", 29, 1)),
            )
            for ((name, stages) in invalid) {
                assertFailsWith<IllegalArgumentException>(name) { h.approve(stages) }
                assertTrue(h.queue.list().isEmpty(), name)
            }
            assertFailsWith<IllegalArgumentException>("caps exceed budget") { h.approve(budget = 20) }
            h.configs.putProgression(ProgressionFixtures.config.copy(equipmentCrafter = null))
            val goal = ProgressionPlanner().plan(h.snapshot(), ProgressionFixtures.config).goals.single()
            assertFailsWith<IllegalArgumentException>("equipment training needs the specialist") {
                h.controller.approve(CampaignStartRequest(goal.id, "crafter", h.now, 1, 120, true, stages = h.ladder))
            }
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `old approvals and requests carry no ladder authority`() {
        val json = Json { ignoreUnknownKeys = true }
        assertTrue(json.decodeFromString<CampaignStartRequest>("""{"goalId":"g","character":"c","previewCapturedAtMillis":1}""").stages.isEmpty())
    }
}
