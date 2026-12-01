package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
import com.artifactsmmo.client.gateway.Clock
import com.artifactsmmo.client.gateway.RateLimiter
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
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

@OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CampaignTrainingTest {
    private class Fixture(scope: TestScope, start: Int = 32, unlock: Int = 35, trainingLevel: Int = 30) : AutoCloseable {
        var now = 1_000L
        var char = ProgressionSnapshotReaderTest().character().copy(x = 2, jewelrycraftingLevel = start)
        var progress = 0
        var creditRoot = true
        var bank = emptyMap<String, Int>()
        var xpGain = 10
        var levelsPerCraft = 1
        var loseTrainingResponse = false
        var omitXp = false
        var failCapture = false
        var season = 9
        val posts = mutableListOf<String>()
        val crafts = mutableListOf<String>()
        val items = mutableListOf(
            Item("Ore", "ore", 1, "resource", "", "", tradeable = true),
            ProgressionFixtures.item("bar", "mining", 1),
            ProgressionFixtures.item("training", "jewelrycrafting", trainingLevel, "bar", 1),
            ProgressionFixtures.item("necklace", "jewelrycrafting", unlock, "bar", 2))
        val json = Json { encodeDefaults = true }
        val configs = TypedConfigs(object : ConfigStore {
            val map = mutableMapOf<String, MutableMap<String, JsonElement>>()
            override suspend fun list(kind: String) = map[kind].orEmpty().toMap()
            override suspend fun put(kind: String, key: String, value: JsonElement) { map.getOrPut(kind) { mutableMapOf() }[key] = value }
            override suspend fun delete(kind: String, key: String) { map[kind]?.remove(key) }
        })
        val queue = FakeTaskQueue { now }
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
                    val rows = bank.filterKeys { request.url.parameters["item_code"]?.let { code -> code == it } != false }
                    respond("""{"data":${json.encodeToString(rows.map { SimpleItem(it.key, it.value) })},"page":1,"pages":1,"total":${rows.size}}""", HttpStatusCode.OK, headers)
                }
                else -> error("Unexpected GET $path")
            }
            assertEquals(HttpMethod.Post, request.method)
            posts += path
            val body = json.parseToJsonElement(request.body.toByteArray().decodeToString().ifBlank { "{}" })
            val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
            fun inventory() = char.inventory.associate { it.code to it.quantity }
            fun setInventory(stock: Map<String, Int>) { char = char.copy(inventory = stock.filterValues { it > 0 }.entries.mapIndexed { i, it -> InventorySlot(i, it.key, it.value) }) }
            fun skillResponse() = response("""{"cooldown":$cooldown,"details":{"xp":$xpGain,"items":[]},"character":${characterJson()}}""")
            when (path) {
                "/my/crafter/action/gathering" -> {
                    assertEquals(2, char.x)
                    setInventory(inventory() + ("ore" to ((inventory()["ore"] ?: 0) + 2)))
                    skillResponse()
                }
                "/my/crafter/action/move" -> {
                    char = char.copy(x = body.jsonObject.getValue("x").jsonPrimitive.int, y = body.jsonObject.getValue("y").jsonPrimitive.int)
                    val tile = maps.single { it.x == char.x }
                    response("""{"cooldown":$cooldown,"destination":${json.encodeToString(MapInfo.serializer(), tile)},"path":[],"character":${characterJson()}}""")
                }
                "/my/crafter/action/crafting" -> {
                    val code = body.jsonObject.getValue("code").jsonPrimitive.content
                    assertEquals(1, body.jsonObject.getValue("quantity").jsonPrimitive.int)
                    val recipe = items.single { it.code == code }.craft!!
                    assertTrue(CharacterUtils.getSkillLevel(char, recipe.skill!!)!! >= recipe.level!!)
                    assertEquals(if (recipe.skill == "mining") 3 else 1, char.x)
                    val bag = inventory().toMutableMap()
                    recipe.items.forEach { assertTrue((bag[it.code] ?: 0) >= it.quantity); bag[it.code] = bag.getValue(it.code) - it.quantity }
                    bag[code] = (bag[code] ?: 0) + (recipe.quantity ?: 1)
                    setInventory(bag)
                    crafts += code
                    if (code == "training") {
                        if (xpGain > 0) char = char.copy(jewelrycraftingLevel = char.jewelrycraftingLevel + levelsPerCraft, jewelrycraftingXp = char.jewelrycraftingXp + xpGain)
                        if (loseTrainingResponse) throw CancellationException("server succeeded; process stopped before response")
                    }
                    if (code == "necklace" && creditRoot) progress += recipe.quantity ?: 1
                    skillResponse()
                }
                "/my/crafter/action/bank/withdraw/item", "/my/crafter/action/bank/deposit/item" -> {
                    assertEquals(0, char.x)
                    val rows = body.jsonArray.map { SimpleItem(it.jsonObject.getValue("code").jsonPrimitive.content, it.jsonObject.getValue("quantity").jsonPrimitive.int) }
                    val bag = inventory().toMutableMap()
                    rows.forEach { (code, n) ->
                        val withdraw = path.contains("withdraw")
                        if (withdraw) assertTrue((bank[code] ?: 0) >= n) else assertTrue((bag[code] ?: 0) >= n)
                        bank = bank + (code to ((bank[code] ?: 0) + if (withdraw) -n else n))
                        bag[code] = (bag[code] ?: 0) + if (withdraw) n else -n
                    }
                    setInventory(bag)
                    response("""{"cooldown":$cooldown,"items":[],"bank":[],"character":${characterJson()}}""")
                }
                else -> error("Forbidden action path $path")
            }
                }
            }))
        val maps = listOf(tile(0, "bank", "bank"), tile(1, "workshop", "jewelrycrafting"), tile(2, "resource", "ore_rocks"), tile(3, "workshop", "mining"))
        val cache = ContentCache(client.content).also { it.setMaps(maps) }
        val bankState = BankState(client, scope.backgroundScope, reservations = BankReservations(clock = { now }))
        val claims = CampaignCommitments(bankState.reservations)
        var controller = newController()
        val ops = SafeCampaignOps(client, ActionHelper(client, cache, bankState), configs, { snapshot() }, { now })
        init { client.bank.beforeWithdrawItems = CampaignBankGuard(client, bankState.reservations)::check }
        fun newController() = CampaignController(configs, queue, { snapshot() }, { now }, claims::changed)
        suspend fun snapshot(): ProgressionSnapshot {
            check(!failCapture) { "Account read unavailable" }
            return ProgressionFixtures.snapshot().copy(
            status = GameStatus("9.0.0", GameSeason(season, "Season")),
            achievements = listOf(ProgressionFixtures.achievement("craft", "crafting", "necklace", 100, progress)),
            characters = listOf(ProgressionFixtures.character().copy(
                levels = listOf("mining", "jewelrycrafting").associateWith { CharacterUtils.getSkillLevel(char, it)!! },
                xp = if (omitXp) emptyMap() else mapOf("jewelrycrafting" to char.jewelrycraftingXp), inventory = char.inventory.associate { it.code to it.quantity })),
            resources = listOf(Resource("Ore", "ore_rocks", "mining", 1, listOf(DropRate("ore", 1, 2, 2)))),
            items = items.toList(), bankItems = bank.filterValues { it > 0 }, availableBank = bankState.reservations.available(emptySet(), bank),
            queuedTasks = queue.list())
        }
        suspend fun approve(cap: Int = 5, recipe: String? = "training", policy: ProgressionConfig = ProgressionFixtures.config): CampaignRun {
            configs.putProgression(policy)
            val goal = ProgressionPlanner().plan(snapshot(), policy).goals.single()
            return controller.approve(CampaignStartRequest(goal.id, "crafter", now, 1, 100, true, recipe, if (recipe == null) 0 else cap)).runs.last()
        }
        suspend fun step(run: CampaignRun): StepOutcome {
            val task = requireNotNull(queue.get(requireNotNull(run.taskId)))
            return CampaignExecutor(controller, ops).step(ExecContext("crafter", task, TaskSpec.fromJson(task.spec), RunState()) {})
        }
        suspend fun finish(run: CampaignRun): StepOutcome {
            repeat(100) { val result = step(run); if (result !is StepOutcome.Continue) return result }
            error("Slice failed to stop")
        }
        override fun close() { client.close() }
        companion object {
            fun tile(x: Int, type: String, code: String) = MapInfo(x, code, "", x, 0, "overworld", MapAccess("standard"), MapInteraction(MapContent(type, code)))
        }
    }

    @Test fun `fresh specialist sources intermediate materials trains and earns official achievement credit`() = runTest {
        Fixture(this, start = 1, unlock = 3, trainingLevel = 1).use { h ->
            h.char = h.char.copy(miningLevel = 1)
            val run = h.approve()
            assertEquals(CampaignStatus.PAUSED, run.status)
            assertTrue(h.posts.isEmpty())
            h.controller.resume(run.id)
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(2, h.crafts.count { it == "training" })
            assertTrue(h.crafts.contains("bar"))
            assertEquals("necklace", h.crafts.last())
            assertEquals(1, h.progress)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `midseason specialist skips remaining training immediately on observed multi-level unlock`() = runTest {
        Fixture(this).use { h ->
            h.levelsPerCraft = 3
            h.bank = mapOf("bar" to 20)
            val run = h.approve(cap = 5)
            assertEquals(32, run.training?.baselineLevel)
            assertEquals(35, run.training?.targetLevel)
            assertEquals(mapOf("bar" to 7), run.materialCommitments)
            h.controller.resume(run.id)
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(listOf("training", "necklace"), h.crafts)
            assertEquals(1, h.controller.run(run.id).training?.craftAttempts)
        }
    }

    @Test fun `ambiguous last training response consumes cap then restart reconciles unlock without retraining`() = runTest {
        Fixture(this, start = 32, unlock = 33).use { h ->
            h.char = h.char.copy(x = 1, inventory = listOf(InventorySlot(0, "bar", 3)))
            val run = h.approve(cap = 1)
            h.controller.resume(run.id)
            h.loseTrainingResponse = true
            assertFailsWith<CancellationException> { h.step(run) }
            assertEquals(1, h.controller.run(run.id).training?.craftAttempts)
            assertTrue(h.controller.run(run.id).training?.pendingCraft == true)
            h.ops.release(run.taskId!!)
            h.controller = h.newController()
            h.controller.restoreCommitments()
            h.loseTrainingResponse = false
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(listOf("training", "necklace"), h.crafts)
        }
    }

    @Test fun `training exhaustion stops before sourcing another batch and never crafts a locked target`() = runTest {
        Fixture(this).use { h ->
            h.levelsPerCraft = 0
            h.bank = mapOf("bar" to 10)
            val run = h.approve(cap = 1)
            h.controller.resume(run.id)
            assertIs<StepOutcome.Fail>(h.finish(run))
            assertEquals(listOf("training"), h.crafts)
            assertEquals(0, h.progress)
            assertEquals(1, h.controller.run(run.id).training?.craftAttempts)
        }
    }

    @Test fun `missing final objective credit stops before sourcing another root batch`() = runTest {
        Fixture(this, start = 32, unlock = 33).use { h ->
            h.bank = mapOf("bar" to 20)
            h.creditRoot = false
            val run = h.approve(cap = 1)
            h.controller.resume(run.id)
            assertIs<StepOutcome.Fail>(h.finish(run))
            assertEquals(listOf("training", "necklace"), h.crafts)
            assertEquals("/my/crafter/action/crafting", h.posts.last(), "do not move/withdraw/gather for an unapproved extra root craft")
            assertEquals(0, h.progress)
        }
    }

    @Test fun `consuming materials without official XP cannot evade the three-craft training stop`() = runTest {
        Fixture(this).use { h ->
            h.xpGain = 0
            val run = h.approve(cap = 10)
            h.controller.resume(run.id)
            assertIs<StepOutcome.Fail>(h.finish(run))
            assertEquals(3, h.crafts.count { it == "training" })
            assertEquals(3, h.controller.run(run.id).training?.noXpObservations)
            assertEquals(0, h.progress)
        }
    }

    @Test fun `training opt-in unknown recipe wrong skill old XP window and wrong specialist reject without queue work`() = runTest {
        Fixture(this).use { h ->
            assertFailsWith<IllegalArgumentException> { h.approve(recipe = null) }
            assertFailsWith<IllegalArgumentException> { h.approve(recipe = "unknown") }
            assertFailsWith<IllegalArgumentException> { h.approve(recipe = "bar") }
            assertFailsWith<IllegalArgumentException> { h.approve(policy = ProgressionFixtures.config.copy(equipmentCrafter = null)) }
            assertFailsWith<IllegalArgumentException> { h.approve(cap = 101) }
            h.items[2] = ProgressionFixtures.item("training", "jewelrycrafting", 1, "bar", 1)
            assertFailsWith<IllegalArgumentException> { h.approve() }
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `active full-batch commitments survive steps restore from storage and release on pause or stop`() = runTest {
        Fixture(this).use { h ->
            h.bank = mapOf("bar" to 20)
            val run = h.approve()
            assertTrue(h.bankState.reservations.all().isEmpty(), "paused approval is intent only")
            h.controller.resume(run.id)
            h.step(run) // walk to the bank; material bill stays held between steps
            assertEquals(7, h.bankState.reservations.all().single().items["bar"])
            assertEquals(13, h.bankState.reservations.available(emptySet(), h.bank)["bar"])
            assertEquals(mapOf("bar" to 13), h.bankState.reservations.reserve("other", setOf("other"), mapOf("bar" to 20), h.bank))
            h.bankState.release("other")
            h.ops.release(run.taskId!!) // preemption releases claims, not durable intent
            assertEquals(7, h.controller.run(run.id).materialCommitments["bar"])
            h.controller = h.newController()
            h.controller.restoreCommitments()
            assertEquals(7, h.bankState.reservations.all().single().items["bar"])
            h.controller.pause(run.id)
            assertTrue(h.bankState.reservations.all().isEmpty())
            h.controller.resume(run.id)
            h.step(run)
            h.controller.stop(run.id)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `recipe change stops a resumed chain before another action`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            h.items[2] = ProgressionFixtures.item("training", "jewelrycrafting", 30, "bar", 2)
            assertIs<StepOutcome.Fail>(h.step(run))
            assertTrue(h.posts.isEmpty())
        }
    }

    @Test fun `unknown skill XP and unapproved intermediate skill training fail closed`() = runTest {
        Fixture(this).use { h ->
            h.omitXp = true
            assertFailsWith<IllegalArgumentException> { h.approve() }
            h.omitXp = false
            val run = h.approve()
            h.controller.resume(run.id)
            h.omitXp = true
            assertIs<StepOutcome.Fail>(h.step(run))
            assertTrue(h.posts.isEmpty())
        }
        Fixture(this).use { h ->
            h.items[1] = ProgressionFixtures.item("bar", "mining", 50)
            assertFailsWith<IllegalArgumentException> { h.approve() }
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `failed startup reads or new season revoke only campaign intent without stopping other work`() = runTest {
        for (newSeason in listOf(false, true)) Fixture(this).use { h ->
            h.bank = mapOf("bar" to 20)
            val run = h.approve()
            h.controller.resume(run.id)
            h.step(run)
            h.ops.release(run.taskId!!)
            val spec = TaskSpec.Gather("mining", "manual")
            val manual = h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL))!!
            h.failCapture = !newSeason
            if (newSeason) h.season = 10
            h.controller = h.newController()
            h.controller.restoreCommitments()
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
            assertTrue(h.bankState.reservations.all().isEmpty())
            assertEquals(TaskStatus.PENDING, h.queue.get(manual.id)?.status)
            assertTrue(h.controller.allowed(manual))
        }
    }

    @Test fun `competing manual material consumer stops a resumed chain without cancelling manual work`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            val spec = TaskSpec.GeSell("bar", 2, 1)
            val manual = h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL))!!
            h.controller.resume(run.id)
            assertIs<StepOutcome.Fail>(h.step(run))
            assertEquals(TaskStatus.PENDING, h.queue.get(manual.id)?.status)
            assertTrue(h.posts.isEmpty())
        }
    }

    @Test fun `different characters higher priority withdrawal pauses campaign instead of failing manual work`() = runTest {
        Fixture(this).use { h ->
            h.bank = mapOf("bar" to 20)
            val run = h.approve()
            h.controller.resume(run.id)
            h.step(run)
            assertEquals(7, h.bankState.reservations.all().single().items["bar"])
            val spec = TaskSpec.BankWithdraw("bar", 15)
            val manual = h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL, priority = 80, assignedCharacter = "helper"))!!
            assertNotNull(h.queue.claim(manual.id, "helper"))
            val guard = CampaignBankGuard(h.client, h.bankState.reservations, h.controller::yieldMaterials)
            guard.check("helper", listOf(SimpleItem("bar", 15)))
            assertEquals(CampaignStatus.PAUSED, h.controller.run(run.id).status)
            assertTrue(h.bankState.reservations.all().isEmpty())
            assertEquals(TaskStatus.CLAIMED, h.queue.get(manual.id)?.status)
            val attempts = h.controller.run(run.id).actionAttempts
            h.step(run)
            assertEquals(attempts, h.controller.run(run.id).actionAttempts)
        }
    }

    @Test fun `manual preemption releases live claims and resumes training with same durable caps and task identity`() = runTest {
        Fixture(this).use { h ->
            h.bank = mapOf("bar" to 20)
            h.char = h.char.copy(x = 1, inventory = listOf(InventorySlot(0, "bar", 1)))
            val run = h.approve()
            h.controller.resume(run.id)
            var manualRuns = 0
            val manualExecutor = object : TaskExecutor {
                override suspend fun step(ctx: ExecContext): StepOutcome {
                    assertTrue(h.bankState.reservations.all().isEmpty(), "preemption releases campaign claims without game cleanup")
                    manualRuns++
                    return StepOutcome.Complete("manual done")
                }
            }
            val campaignExecutor = CampaignExecutor(h.controller, h.ops)
            val settings = object : CharacterSettingsStore {
                override suspend fun get(name: String) = CharacterSettings(name)
                override suspend fun put(settings: CharacterSettings) {}
            }
            val worker = CharacterWorker("crafter", h.queue, { if (it is TaskSpec.CampaignRun) campaignExecutor else manualExecutor },
                { CharacterSnapshot("crafter", 40, emptyMap(), 100) }, settings, awaitCooldown = {}, taskAllowed = h.controller::allowed,
                config = WorkerConfig(controlCheckMillis = 0, checkpointMillis = 0), clock = { testScheduler.currentTime })
            worker.start(backgroundScope)
            runCurrent()
            assertEquals(1, h.controller.run(run.id).training?.craftAttempts)
            val spec = TaskSpec.Gather("mining", "manual")
            h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL, priority = 80))
            advanceTimeBy(60_000); runCurrent()
            assertEquals(1, manualRuns)
            assertEquals(TaskStatus.COMPLETED, h.queue.get(run.taskId!!)?.status)
            assertEquals(3, h.controller.run(run.id).training?.craftAttempts)
            assertEquals(3, h.crafts.count { it == "training" })
            assertEquals(1, h.crafts.count { it == "necklace" })
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }
}
