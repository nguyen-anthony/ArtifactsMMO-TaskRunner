package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.gateway.Clock
import com.artifactsmmo.client.gateway.RateLimiter
import com.artifactsmmo.client.models.*
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.queue.TaskQueue
import com.artifactsmmo.engine.worker.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(kotlin.time.ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class CampaignHelpersTest {
    private class Fixture(scope: TestScope) : AutoCloseable {
        var now = 1_000L
        var progress = 0
        var objectives = listOf("necklace")
        val otherProgress = mutableMapOf<String, Int>()
        val dispatchedByRun = mutableMapOf<String, Int>()
        val dispatchedByHelper = mutableMapOf<String, Int>()
        var bank = emptyMap<String, Int>()
        var loseDepositFor: String? = null
        var gatherYield = 2
        val posts = mutableListOf<Pair<String, String>>()
        val json = Json { encodeDefaults = true }
        val base = ProgressionSnapshotReaderTest().character()
        val characters = mutableMapOf(
            "crafter" to base.copy(x = 4, miningLevel = 0, alchemyLevel = 0),
            "miner" to base.copy(name = "miner", x = 1),
            "alchemist" to base.copy(name = "alchemist", x = 1))
        val items = listOf(
            Item("Ore", "ore", 1, "resource", "", "", tradeable = true),
            ProgressionFixtures.item("bar", "mining", 1),
            ProgressionFixtures.item("potion", "alchemy", 30, "ore", 1),
            ProgressionFixtures.item("training", "jewelrycrafting", 30, "bar", 1),
            ProgressionFixtures.item("ring", "jewelrycrafting", 30, "bar", 1),
            ProgressionFixtures.item("charm", "jewelrycrafting", 30, "bar", 1),
            ProgressionFixtures.item("necklace", "jewelrycrafting", 33, "bar", 2).let { it.copy(craft = it.craft!!.copy(items = listOf(SimpleItem("bar", 2), SimpleItem("potion", 2)))) })
        val configs = TypedConfigs(object : ConfigStore {
            val entries = mutableMapOf<String, MutableMap<String, JsonElement>>()
            override suspend fun list(kind: String) = entries[kind].orEmpty().toMap()
            override suspend fun put(kind: String, key: String, value: JsonElement) { entries.getOrPut(kind) { mutableMapOf() }[key] = value }
            override suspend fun delete(kind: String, key: String) { entries[kind]?.remove(key) }
        })
        val queue = FakeTaskQueue { now }
        val client: ArtifactsMMOClient = ArtifactsMMOClient(token = "mock", characterCacheTtlMillis = 0,
            rateLimiter = RateLimiter(clock = Clock { scope.testScheduler.currentTime }), engine = MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(scope.testScheduler)
                addHandler { request ->
                    val path = request.url.encodedPath
                    val headers = headersOf(HttpHeaders.ContentType, "application/json")
                    fun response(body: String) = respond("""{"data":$body}""", HttpStatusCode.OK, headers)
                    if (request.method == HttpMethod.Get) return@addHandler when {
                        path.startsWith("/characters/") -> response(json.encodeToString(Character.serializer(), characters.getValue(path.substringAfterLast('/'))))
                        path.startsWith("/items/") -> response(json.encodeToString(Item.serializer(), items.single { it.code == path.substringAfterLast('/') }))
                        path == "/my/bank/items" -> {
                            val stock = bank.filter { (code, n) -> n > 0 && request.url.parameters["item_code"]?.let { code == it } != false }
                            respond("""{"data":${json.encodeToString(stock.map { SimpleItem(it.key, it.value) })},"page":1,"pages":1,"total":${stock.size}}""", HttpStatusCode.OK, headers)
                        }
                        else -> error("Unexpected GET $path")
                    }
                    assertEquals(HttpMethod.Post, request.method)
                    val who = path.split('/')[2]
                    var char = characters.getValue(who)
                    val kind = path.substringAfter("/action/")
                    val execution = configs.campaignExecution()
                    val run = execution.runs.single { it.status == CampaignStatus.RUNNING }
                    assertTrue(run.actionAttempts > (dispatchedByRun[run.id] ?: 0), "slice budget is durable before dispatch")
                    dispatchedByRun[run.id] = (dispatchedByRun[run.id] ?: 0) + 1
                    val helperKey = "${run.id}:$who"
                    if (who != "crafter") assertTrue(run.helpers.single { it.character == who }.actionAttempts > (dispatchedByHelper[helperKey] ?: 0))
                    dispatchedByHelper[helperKey] = (dispatchedByHelper[helperKey] ?: 0) + 1
                    execution.campaigns.lastOrNull()?.let { assertTrue(it.actionAttempts > posts.size, "campaign debit precedes every POST") }
                    posts += who to kind
                    val body = json.parseToJsonElement(request.body.toByteArray().decodeToString().ifBlank { "{}" })
                    val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
                    val bag = char.inventory.associate { it.code to it.quantity }.toMutableMap()
                    fun save() { char = char.copy(inventory = bag.filterValues { it > 0 }.entries.mapIndexed { i, it -> InventorySlot(i, it.key, it.value) }); characters[who] = char }
                    fun charJson() = json.encodeToString(Character.serializer(), char)
                    when (kind) {
                        "move" -> {
                            char = char.copy(x = body.jsonObject.getValue("x").jsonPrimitive.int, y = body.jsonObject.getValue("y").jsonPrimitive.int)
                            save()
                            response("""{"cooldown":$cooldown,"destination":${json.encodeToString(MapInfo.serializer(), maps.single { it.x == char.x })},"path":[],"character":${charJson()}}""")
                        }
                        "gathering" -> {
                            assertEquals(1, char.x)
                            assertNotEquals("crafter", who, "specialist must not duplicate helper sourcing")
                            bag["ore"] = (bag["ore"] ?: 0) + gatherYield
                            save()
                            response("""{"cooldown":$cooldown,"details":{"xp":10,"items":[]},"character":${charJson()}}""")
                        }
                        "crafting" -> {
                            val code = body.jsonObject.getValue("code").jsonPrimitive.content
                            assertEquals(1, body.jsonObject.getValue("quantity").jsonPrimitive.int)
                            val craft = items.single { it.code == code }.craft!!
                            assertEquals(when (craft.skill) { "mining" -> 2; "alchemy" -> 3; else -> 4 }, char.x)
                            if (craft.skill == "jewelrycrafting") assertEquals("crafter", who)
                            craft.items.forEach { assertTrue((bag[it.code] ?: 0) >= it.quantity); bag[it.code] = bag.getValue(it.code) - it.quantity }
                            bag[code] = (bag[code] ?: 0) + (craft.quantity ?: 1)
                            if (code == "training") char = char.copy(jewelrycraftingLevel = 33, jewelrycraftingXp = 10)
                            if (code == "necklace") { assertEquals(33, char.jewelrycraftingLevel); progress++ }
                            if (code in setOf("ring", "charm")) otherProgress[code] = (otherProgress[code] ?: 0) + 1
                            save()
                            response("""{"cooldown":$cooldown,"details":{"xp":10,"items":[]},"character":${charJson()}}""")
                        }
                        "bank/withdraw/item", "bank/deposit/item" -> {
                            assertEquals(0, char.x)
                            body.jsonArray.forEach { row ->
                                val code = row.jsonObject.getValue("code").jsonPrimitive.content
                                val n = row.jsonObject.getValue("quantity").jsonPrimitive.int
                                val withdrawing = kind.contains("withdraw")
                                if (withdrawing) assertTrue((bank[code] ?: 0) >= n) else assertTrue((bag[code] ?: 0) >= n)
                                bank = bank + (code to ((bank[code] ?: 0) + if (withdrawing) -n else n))
                                bag[code] = (bag[code] ?: 0) + if (withdrawing) n else -n
                            }
                            save()
                            if (kind == "bank/deposit/item" && loseDepositFor == who) throw CancellationException("deposit succeeded, response lost")
                            response("""{"cooldown":$cooldown,"items":[],"bank":[],"character":${charJson()}}""")
                        }
                        else -> error("Forbidden campaign endpoint: $kind")
                    }
                }
            }))
        val maps = listOf(tile(0, "bank", "bank"), tile(1, "resource", "ore_rocks"), tile(2, "workshop", "mining"), tile(3, "workshop", "alchemy"), tile(4, "workshop", "jewelrycrafting"))
        val bankState = BankState(client, scope.backgroundScope, reservations = BankReservations(clock = { now }))
        val claims = CampaignCommitments(bankState.reservations)
        var controller = newController()
        val ops = SafeCampaignOps(client, ActionHelper(client, ContentCache(client.content).also { it.setMaps(maps) }, bankState), configs, { snapshot() }, { now })
        init {
            client.bank.beforeWithdrawItems = CampaignBankGuard(client, bankState.reservations, { c, rows -> controller.yieldMaterials(c, rows) })::check
            client.bank.afterWithdrawItems = { c, rows -> bankState.reservations.consumeManaged(c, rows.associate { it.code to it.quantity }) }
        }
        fun newController(tasks: TaskQueue = queue) = CampaignController(configs, tasks, { snapshot() }, { now }, claims::changed, claims::helperChanged)
        suspend fun snapshot() = ProgressionFixtures.snapshot().copy(
            achievements = objectives.map { target -> ProgressionFixtures.achievement("craft_$target", "crafting", target, 100,
                if (target == "necklace") progress else otherProgress[target] ?: 0) },
            characters = characters.values.map { c -> ProgressionFixtures.character(c.name).copy(
                levels = mapOf("mining" to c.miningLevel, "alchemy" to c.alchemyLevel, "jewelrycrafting" to c.jewelrycraftingLevel),
                xp = mapOf("jewelrycrafting" to c.jewelrycraftingXp), inventory = c.inventory.associate { it.code to it.quantity }) },
            items = items, resources = listOf(Resource("Ore", "ore_rocks", "mining", 1, listOf(DropRate("ore", 1, 2, 2)))),
            bankItems = bank.filterValues { it > 0 }, availableBank = bankState.reservations.available(emptySet(), bank), queuedTasks = queue.list())
        fun requests() = listOf(CampaignHelperRequest("miner", "bar", 4, 70), CampaignHelperRequest("alchemist", "potion", 2, 50))
        suspend fun approve(maxActions: Int = 200, jobs: List<CampaignHelperRequest> = requests()): CampaignRun {
            configs.putProgression(ProgressionFixtures.config)
            val goal = ProgressionPlanner().plan(snapshot(), ProgressionFixtures.config).goals.single()
            return controller.approve(CampaignStartRequest(goal.id, "crafter", now, 1, maxActions, true, "training", 2, jobs)).runs.last()
        }
        suspend fun row(run: CampaignRun, id: String? = null) = requireNotNull(queue.get(if (id == null) run.taskId!! else run.helpers.single { it.id == id }.taskId!!))
        suspend fun step(run: CampaignRun, id: String? = null): StepOutcome {
            val task = row(run, id)
            val ctx = ExecContext(task.assignedCharacter!!, task, TaskSpec.fromJson(task.spec), RunState()) {}
            return if (id == null) CampaignExecutor(controller, ops).step(ctx) else CampaignHelperExecutor(controller, ops).step(ctx)
        }
        suspend fun finish(run: CampaignRun, id: String? = null): StepOutcome {
            repeat(150) { val result = step(run, id); if (result !is StepOutcome.Continue) return result }
            error("Campaign/helper did not stop")
        }
        fun release(run: CampaignRun) { (listOfNotNull(run.taskId) + run.helpers.mapNotNull { it.taskId }).forEach(ops::release) }
        override fun close() { client.close() }
        companion object { fun tile(x: Int, type: String, code: String) = MapInfo(x, code, "", x, 0, "overworld", MapAccess("standard"), MapInteraction(MapContent(type, code))) }
    }

    @Test fun `finite three-goal scheduler sequences real mocked helper training and crafting actions with one shared budget`() = runTest {
        Fixture(this).use { h ->
            h.objectives = listOf("necklace", "ring", "charm")
            h.configs.putProgression(ProgressionFixtures.config)
            val slices = ProgressionPlanner().plan(h.snapshot(), ProgressionFixtures.config).goals.map { goal ->
                if (goal.target == "necklace") CampaignStartRequest(goal.id, "crafter", h.now, 1, 150, true, "training", 2, h.requests())
                else CampaignStartRequest(goal.id, "crafter", h.now, 1, 60, true,
                    helpers = listOf(CampaignHelperRequest("miner", "bar", 1, 50)))
            }
            val campaign = h.controller.approveMulti(MultiGoalStartRequest(slices, 200, true)).campaigns.single()
            assertTrue(h.posts.isEmpty())
            assertTrue(h.queue.list().isEmpty())
            h.controller.controlMulti(campaign.id, "resume")
            val selected = mutableListOf<String>()
            repeat(3) {
                h.controller.tick()
                val state = h.configs.campaignExecution()
                val run = state.runs.single { it.id == state.campaigns.single().activeRunId }
                selected += run.target
                assertEquals(1, state.runs.count { it.status == CampaignStatus.RUNNING })
                run.helpers.map { job -> async {
                    assertIs<StepOutcome.Complete>(h.finish(run, job.id))
                    h.queue.complete(job.taskId!!, "helper handoff")
                } }.awaitAll()
                assertIs<StepOutcome.Complete>(h.finish(run))
                h.queue.complete(run.taskId!!, "official slice complete")
                val before = h.configs.campaignExecution()
                assertEquals(h.posts.size, before.campaigns.single().actionAttempts)
                h.controller = h.newController()
                h.controller.restoreCommitments()
                assertEquals(before, h.configs.campaignExecution(), "restart must not replenish any counter")
            }
            h.controller.tick()
            assertEquals("necklace", selected.last(), "unlocked objectives precede the bounded training unlock")
            assertEquals(setOf("necklace", "ring", "charm"), selected.toSet())
            assertEquals(1, h.progress)
            assertEquals(mapOf("ring" to 1, "charm" to 1), h.otherProgress)
            val done = h.controller.state().campaigns.single()
            assertEquals(CampaignStatus.COMPLETED, done.status)
            assertEquals(h.posts.size, done.actionAttempts)
            assertTrue(h.posts.size <= campaign.maxActions)
            assertEquals(4, h.posts.count { it.second == "crafting" && it.first == "crafter" }, "one training craft then three objectives")
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `two independently approved helpers supply a training and achievement chain using actual bank stock`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            assertEquals(3, h.queue.list().size)
            assertTrue(h.posts.isEmpty())
            assertTrue((listOfNotNull(run.taskId) + run.helpers.mapNotNull { it.taskId }).all { !h.controller.allowed(h.queue.get(it)!!) })
            h.controller.resume(run.id)
            assertFalse(h.controller.allowed(h.row(run)), "waiting specialist does not occupy a worker or source duplicate inputs")
            val results = run.helpers.map { job -> async { h.finish(run, job.id) } }.awaitAll()
            assertTrue(results.all { it is StepOutcome.Complete })
            assertEquals(4, h.bank["bar"])
            assertEquals(2, h.bank["potion"])
            assertEquals(0, h.progress, "material deliveries do not stand in for official lifetime credit")
            assertTrue(h.controller.allowed(h.row(run)))
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(1, h.progress)
            assertEquals(h.posts.size, h.controller.run(run.id).actionAttempts)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `changed future helper quotas stop multi-goal campaign before redundant production`() = runTest {
        Fixture(this).use { h ->
            h.objectives = listOf("ring", "charm")
            h.configs.putProgression(ProgressionFixtures.config)
            val slices = ProgressionPlanner().plan(h.snapshot(), ProgressionFixtures.config).goals.map { goal ->
                CampaignStartRequest(goal.id, "crafter", h.now, 1, 60, true,
                    helpers = listOf(CampaignHelperRequest("miner", "bar", 1, 50)))
            }
            val campaign = h.controller.approveMulti(MultiGoalStartRequest(slices, 100, true)).campaigns.single()
            h.bank = mapOf("bar" to 10) // Materials appeared after approval; do not rewrite frozen helper quotas.
            h.controller.controlMulti(campaign.id, "resume")
            h.controller.tick()
            val failed = h.controller.state().campaigns.single()
            assertEquals(CampaignStatus.FAILED, failed.status)
            assertTrue(failed.message.contains("Frozen helper quotas"))
            assertTrue(h.posts.isEmpty())
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `shared bank ingredients are allocated once and consumed claims do not block another helpers allocation`() = runTest {
        Fixture(this).use { h ->
            h.bank = mapOf("ore" to 10)
            val run = h.approve()
            assertEquals(10, run.helpers.sumOf { it.materialCommitments["ore"] ?: 0 })
            h.controller.resume(run.id)
            assertEquals(10, h.bankState.reservations.all().sumOf { it.items["ore"] ?: 0 })
            val results = run.helpers.map { async { h.finish(run, it.id) } }.awaitAll()
            assertTrue(results.all { it is StepOutcome.Complete })
            assertTrue(h.posts.none { it.second == "gathering" })
            assertIs<StepOutcome.Complete>(h.finish(run))
        }
    }

    @Test fun `lost deposit response reconciles receipt once after restart without re-deposit or replacement job`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            val job = run.helpers.first()
            h.controller.resume(run.id)
            h.loseDepositFor = job.character
            assertFailsWith<CancellationException> { h.finish(run, job.id) }
            val pending = h.controller.run(run.id).helpers.first().pendingDelivery
            assertNotNull(pending)
            val posts = h.posts.size
            h.release(run)
            h.controller = h.newController()
            h.controller.restoreCommitments()
            h.loseDepositFor = null
            h.step(run, job.id)
            assertEquals(posts, h.posts.size)
            assertEquals(pending.quantity, h.controller.run(run.id).helpers.first().deliveredUnits)
            assertFalse(h.controller.allowed(h.row(run)), "partial deliveries never make the specialist claimable")
            assertEquals(3, h.queue.list().size)
            assertIs<StepOutcome.Complete>(h.finish(run, job.id))
        }
    }

    @Test fun `uncertain handoff or externally consumed delivery fails instead of promising inventory or farming again`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            val job = run.helpers.first()
            h.controller.resume(run.id)
            h.loseDepositFor = job.character
            assertFailsWith<CancellationException> { h.finish(run, job.id) }
            h.bank = h.bank - job.itemCode
            val posts = h.posts.size
            assertIs<StepOutcome.Fail>(h.step(run, job.id))
            assertEquals(posts, h.posts.size)
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
        }
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            run.helpers.forEach { assertIs<StepOutcome.Complete>(h.finish(run, it.id)) }
            h.bank = h.bank - "bar"
            val posts = h.posts.size
            assertIs<StepOutcome.Fail>(h.step(run))
            assertEquals(posts, h.posts.size)
        }
    }

    @Test fun `pause restart stop and generic helper cancellation preserve manual tasks and never regenerate children`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            h.step(run, run.helpers.first().id)
            h.controller.pause(run.id)
            val posts = h.posts.size
            run.helpers.forEach { h.step(run, it.id) }
            assertEquals(posts, h.posts.size)
            h.release(run)
            h.controller = h.newController()
            assertEquals(CampaignStatus.PAUSED, h.controller.run(run.id).status)
            h.controller.resume(run.id)
            val spec = TaskSpec.Gather("mining", "unrelated")
            val manual = h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL))!!
            h.queue.cancel(run.helpers.first().taskId!!, "user cancelled helper")
            h.controller.allowed(h.row(run, run.helpers.last().id))
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
            h.controller.stop(run.id)
            assertEquals(TaskStatus.PENDING, h.queue.get(manual.id)?.status)
            assertTrue((listOfNotNull(run.taskId) + run.helpers.mapNotNull { it.taskId }).all { h.queue.get(it)!!.status.isTerminal })
            assertEquals(4, h.queue.list().size)
        }
    }

    @Test fun `helpers cannot donate starting output exceed shared budgets or reuse another task authorization`() = runTest {
        Fixture(this).use { h ->
            h.characters["alchemist"] = h.characters.getValue("alchemist").copy(inventory = listOf(InventorySlot(0, "potion", 10)))
            val run = h.approve()
            val job = run.helpers.last()
            h.controller.resume(run.id)
            assertFalse(h.controller.allowed(h.row(run, job.id).copy(id = 100)))
            assertIs<StepOutcome.Complete>(h.finish(run, job.id))
            assertEquals(2, h.bank["potion"])
            assertEquals(10, h.characters.getValue("alchemist").inventory.single { it.code == "potion" }.quantity)
        }
        Fixture(this).use { h ->
            val jobs = h.requests().map { it.copy(maxActions = 2) }
            val run = h.approve(maxActions = 2, jobs = jobs)
            h.controller.resume(run.id)
            run.helpers.map { async { h.finish(run, it.id) } }.awaitAll()
            assertTrue(h.posts.size <= 2)
            assertEquals(2, h.controller.run(run.id).actionAttempts)
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
        }
    }

    @Test fun `invalid helpers require explicit independent qualified quotas and cannot create queue work`() = runTest {
        Fixture(this).use { h ->
            assertFailsWith<IllegalArgumentException> { h.approve(jobs = emptyList()) }
            assertFailsWith<IllegalArgumentException> { h.approve(jobs = h.requests() + h.requests().first()) }
            assertFailsWith<IllegalArgumentException> { h.approve(jobs = h.requests().map { it.copy(character = "miner") }) }
            assertFailsWith<IllegalArgumentException> { h.approve(jobs = h.requests().map { it.copy(quantity = 100) }) }
            assertFailsWith<IllegalArgumentException> { h.approve(jobs = h.requests().map { it.copy(itemCode = "necklace") }) }
            h.characters["alchemist"] = h.characters.getValue("alchemist").copy(alchemyLevel = 1)
            assertFailsWith<IllegalArgumentException> { h.approve() }
            assertTrue(h.queue.list().isEmpty())
            assertTrue(h.posts.isEmpty())
        }
    }

    @Test fun `fresh official completion stops every helper without post-completion deposit or production`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            h.step(run, run.helpers.first().id)
            val posts = h.posts.size
            h.progress = 1 // another action/account character earned the official credit
            assertIs<StepOutcome.Complete>(h.step(run, run.helpers.last().id))
            assertIs<StepOutcome.Complete>(h.step(run, run.helpers.first().id))
            assertIs<StepOutcome.Complete>(h.step(run))
            assertEquals(posts, h.posts.size)
            assertEquals(CampaignStatus.COMPLETED, h.controller.run(run.id).status)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `helper no-progress bound fails the crew without unlimited gathering or cleanup`() = runTest {
        Fixture(this).use { h ->
            h.gatherYield = 0
            val run = h.approve()
            h.controller.resume(run.id)
            assertIs<StepOutcome.Fail>(h.finish(run, run.helpers.first().id))
            assertEquals(3, h.posts.size)
            assertTrue(h.posts.all { it.second == "gathering" })
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
            assertIs<StepOutcome.Fail>(h.step(run, run.helpers.last().id))
            assertEquals(3, h.posts.size)
        }
    }

    @Test fun `enqueue failure leaves only non-executable paused orphans and never auto-links or regenerates them`() = runTest {
        Fixture(this).use { h ->
            var enqueues = 0
            val failing = object : TaskQueue by h.queue {
                override suspend fun enqueue(task: NewTask): QueuedTask? {
                    if (++enqueues == 3) error("process stopped before last helper link")
                    return h.queue.enqueue(task)
                }
            }
            h.controller = h.newController(failing)
            assertFailsWith<IllegalStateException> { h.approve() }
            val run = h.controller.state().runs.single()
            assertEquals(CampaignStatus.PAUSED, run.status)
            assertNull(run.taskId)
            assertTrue(run.helpers.all { it.taskId == null })
            assertTrue(h.queue.list().all { !h.controller.allowed(it) })
            assertFailsWith<IllegalArgumentException> { h.controller.resume(run.id) }
            h.controller = h.newController()
            h.controller.restoreCommitments()
            assertEquals(2, h.queue.list().size)
            assertTrue(h.posts.isEmpty())
        }
    }

    @Test fun `helper worker preemption checkpoints the same job releases its claims and keeps durable delivery budgets`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            val job = run.helpers.first()
            h.controller.resume(run.id)
            var manualRuns = 0
            val manualExecutor = object : TaskExecutor {
                override suspend fun step(ctx: ExecContext): StepOutcome {
                    assertTrue(h.bankState.reservations.all().none { it.owner == CampaignCommitments.owner(job.taskId!!) })
                    manualRuns++
                    return StepOutcome.Complete("manual done")
                }
            }
            val helperExecutor = CampaignHelperExecutor(h.controller, h.ops)
            val settings = object : CharacterSettingsStore {
                override suspend fun get(name: String) = CharacterSettings(name)
                override suspend fun put(settings: CharacterSettings) {}
            }
            val worker = CharacterWorker(job.character, h.queue, { if (it is TaskSpec.CampaignRun) helperExecutor else manualExecutor },
                { CharacterSnapshot(job.character, 40, emptyMap(), 100) }, settings, awaitCooldown = {}, taskAllowed = h.controller::allowed,
                config = WorkerConfig(controlCheckMillis = 0, checkpointMillis = 0), clock = { testScheduler.currentTime })
            worker.start(backgroundScope)
            runCurrent()
            assertEquals(1, h.controller.run(run.id).helpers.first().actionAttempts)
            val spec = TaskSpec.Gather("mining", "manual")
            h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL, priority = 80, assignedCharacter = job.character))
            advanceTimeBy(80_000); runCurrent()
            assertEquals(1, manualRuns)
            assertEquals(TaskStatus.COMPLETED, h.queue.get(job.taskId!!)?.status)
            assertNotNull(h.queue.get(job.taskId!!)?.checkpoint)
            val done = h.controller.run(run.id).helpers.first()
            assertEquals(CampaignHelperStatus.DELIVERED, done.status)
            assertEquals(4, done.deliveredUnits)
            assertEquals(h.posts.count { it.first == job.character }, done.actionAttempts)
            assertFalse(h.controller.allowed(h.row(run)), "second helper still pending; no promised supply")
            assertEquals(4, h.queue.list().size)
        }
    }
}
