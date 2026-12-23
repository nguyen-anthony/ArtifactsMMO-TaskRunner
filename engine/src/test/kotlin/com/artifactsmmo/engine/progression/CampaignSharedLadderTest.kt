package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.gateway.Clock
import com.artifactsmmo.client.gateway.RateLimiter
import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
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

/**
 * Shared ladder: crafter (jewelry 20, mining 1) keeps the necklace (jewelry 28, needs a gold bar);
 * miner (mining 10) trains mining to 15 on iron and hands off the bar (mining 15). Spare is a third, idle character.
 */
@OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CampaignSharedLadderTest {
    private class Fixture(scope: TestScope) : AutoCloseable {
        var now = 1_000L
        var progress = 0
        var bank = emptyMap<String, Int>()
        var minerGainsXp = true
        var loseResponse: Pair<String, String>? = null
        val actions = mutableListOf<String>()
        val dispatched = mutableMapOf<String, Int>()
        val json = Json { encodeDefaults = true }
        val base = ProgressionSnapshotReaderTest().character().copy(miningXp = 0, jewelrycraftingXp = 0)
        val characters = mutableMapOf(
            "crafter" to base.copy(x = 0, miningLevel = 1, jewelrycraftingLevel = 20),
            "miner" to base.copy(name = "miner", x = 0, miningLevel = 10, jewelrycraftingLevel = 1),
            "spare" to base.copy(name = "spare", x = 0, miningLevel = 1, jewelrycraftingLevel = 1))
        val items = listOf(
            Item("Ore", "ore", 1, "resource", "", "", tradeable = true),
            Item("Iron ore", "iron_ore", 10, "resource", "", "", tradeable = true),
            ProgressionFixtures.item("gold_bar", "mining", 15, "iron_ore", 1),
            ProgressionFixtures.item("ring_a", "jewelrycrafting", 20, "ore", 1),
            ProgressionFixtures.item("ring_b", "jewelrycrafting", 25, "ore", 1),
            ProgressionFixtures.item("necklace", "jewelrycrafting", 28, "gold_bar", 1))
        val resources = listOf(
            Resource("Ore", "ore_rocks", "mining", 1, listOf(DropRate("ore", 1, 2, 2))),
            Resource("Iron", "iron_rocks", "mining", 10, listOf(DropRate("iron_ore", 1, 1, 1))))
        val maps = listOf(tile(0, "bank", "bank"), tile(1, "workshop", "jewelrycrafting"), tile(2, "resource", "ore_rocks"),
            tile(3, "workshop", "mining"), tile(4, "resource", "iron_rocks"))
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
                    if (request.method == HttpMethod.Get) return@addHandler when {
                        path.startsWith("/characters/") -> response(json.encodeToString(Character.serializer(), characters.getValue(path.substringAfterLast('/'))))
                        path.startsWith("/items/") -> response(json.encodeToString(Item.serializer(), items.single { it.code == path.substringAfterLast('/') }))
                        path == "/my/bank/items" -> {
                            val rows = bank.filter { (code, n) -> n > 0 && request.url.parameters["item_code"]?.let { code == it } != false }
                            respond("""{"data":${json.encodeToString(rows.map { SimpleItem(it.key, it.value) })},"page":1,"pages":1,"total":${rows.size}}""", HttpStatusCode.OK, headers)
                        }
                        else -> error("Unexpected GET $path")
                    }
                    val who = path.split('/')[2]
                    assertNotEquals("spare", who, "an unapproved character never acts")
                    val run = configs.campaignExecution().runs.last()
                    val debited = if (who == run.character) run.actionAttempts else run.helpers.single { it.character == who }.actionAttempts
                    dispatched[who] = (dispatched[who] ?: 0) + 1
                    assertTrue(run.actionAttempts >= dispatched.values.sum() && debited >= dispatched.getValue(who), "durable debit precedes every POST")
                    var char = characters.getValue(who)
                    val body = json.parseToJsonElement(request.body.toByteArray().decodeToString().ifBlank { "{}" })
                    val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
                    val bag = char.inventory.associate { it.code to it.quantity }.toMutableMap()
                    fun save() { char = char.copy(inventory = bag.filterValues { it > 0 }.entries.mapIndexed { i, it -> InventorySlot(i, it.key, it.value) }); characters[who] = char }
                    fun charJson() = json.encodeToString(Character.serializer(), char)
                    fun skill() = response("""{"cooldown":$cooldown,"details":{"xp":10,"items":[]},"character":${charJson()}}""")
                    val kind = path.substringAfter("/action/")
                    when (kind) {
                        "move" -> {
                            char = char.copy(x = body.jsonObject.getValue("x").jsonPrimitive.int, y = 0); save()
                            response("""{"cooldown":$cooldown,"destination":${json.encodeToString(MapInfo.serializer(), maps.single { it.x == char.x })},"path":[],"character":${charJson()}}""")
                        }
                        "gathering" -> {
                            val node = maps.single { it.x == char.x }.interactions.content!!.code
                            actions += "$who:gather:$node"
                            if (node == "iron_rocks") {
                                bag["iron_ore"] = (bag["iron_ore"] ?: 0) + 1
                                if (minerGainsXp) char = char.copy(miningLevel = char.miningLevel + 1, miningXp = char.miningXp + 10)
                            } else bag["ore"] = (bag["ore"] ?: 0) + 2
                            save()
                            if (loseResponse == who to node) throw CancellationException("gathered; response lost")
                            skill()
                        }
                        "crafting" -> {
                            val code = body.jsonObject.getValue("code").jsonPrimitive.content
                            val recipe = items.single { it.code == code }.craft!!
                            assertTrue(CharacterUtils.getSkillLevel(char, recipe.skill!!)!! >= recipe.level!!, "never crafts a locked recipe: $who $code")
                            recipe.items.forEach { assertTrue((bag[it.code] ?: 0) >= it.quantity); bag[it.code] = bag.getValue(it.code) - it.quantity }
                            bag[code] = (bag[code] ?: 0) + 1
                            if (code.startsWith("ring")) char = char.copy(jewelrycraftingLevel = char.jewelrycraftingLevel + 1, jewelrycraftingXp = char.jewelrycraftingXp + 10)
                            if (code == "necklace") progress++
                            save()
                            actions += "$who:craft:$code"
                            skill()
                        }
                        "bank/withdraw/item", "bank/deposit/item" -> {
                            assertEquals(0, char.x)
                            body.jsonArray.forEach { row ->
                                val code = row.jsonObject.getValue("code").jsonPrimitive.content
                                val n = row.jsonObject.getValue("quantity").jsonPrimitive.int
                                val withdraw = kind.contains("withdraw")
                                if (withdraw) assertTrue((bank[code] ?: 0) >= n) else assertTrue((bag[code] ?: 0) >= n)
                                bank = bank + (code to ((bank[code] ?: 0) + if (withdraw) -n else n))
                                bag[code] = (bag[code] ?: 0) + if (withdraw) n else -n
                                actions += "$who:${if (withdraw) "withdraw" else "deposit"}:$code"
                            }
                            save()
                            if (loseResponse == who to "deposit" && !kind.contains("withdraw")) throw CancellationException("deposited; response lost")
                            response("""{"cooldown":$cooldown,"items":[],"bank":[],"character":${charJson()}}""")
                        }
                        else -> error("Forbidden action path $path")
                    }
                }
            }))
        val bankState = BankState(client, scope.backgroundScope, reservations = BankReservations(clock = { now }))
        val claims = CampaignCommitments(bankState.reservations)
        var controller = newController()
        val ops = SafeCampaignOps(client, ActionHelper(client, ContentCache(client.content).also { it.setMaps(maps) }, bankState), configs, { snapshot() }, { now })
        init {
            client.bank.beforeWithdrawItems = CampaignBankGuard(client, bankState.reservations, { c, rows -> controller.yieldMaterials(c, rows) })::check
            client.bank.afterWithdrawItems = { c, rows -> bankState.reservations.consumeManaged(c, rows.associate { it.code to it.quantity }) }
        }
        fun newController() = CampaignController(configs, queue, { snapshot() }, { now }, claims::changed, claims::helperChanged)
        suspend fun snapshot() = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement("craft", "crafting", "necklace", 100, progress)),
            characters = characters.values.map { c -> ProgressionFixtures.character(c.name).copy(
                levels = mapOf("mining" to c.miningLevel, "jewelrycrafting" to c.jewelrycraftingLevel),
                xp = mapOf("mining" to c.miningXp, "jewelrycrafting" to c.jewelrycraftingXp),
                inventory = c.inventory.associate { it.code to it.quantity }) },
            resources = resources, items = items, bankItems = bank.filterValues { it > 0 },
            availableBank = bankState.reservations.available(emptySet(), bank), queuedTasks = queue.list())
        val ownLadder = listOf(CampaignStageRequest("craft", "ring_a", 25, 8), CampaignStageRequest("craft", "ring_b", 28, 5))
        fun supplier(stages: List<CampaignStageRequest> = listOf(CampaignStageRequest("gather", "iron_rocks", 15, 10)), who: String = "miner", cap: Int = 30) =
            CampaignHelperRequest(who, "gold_bar", 1, cap, stages)
        suspend fun approve(helpers: List<CampaignHelperRequest> = listOf(supplier()), stages: List<CampaignStageRequest> = ownLadder, budget: Int = 120): CampaignRun {
            configs.putProgression(ProgressionFixtures.config)
            val goal = ProgressionPlanner().plan(snapshot(), ProgressionFixtures.config).goals.single()
            return controller.approve(CampaignStartRequest(goal.id, "crafter", now, 1, budget, true, helpers = helpers, stages = stages)).runs.last()
        }
        suspend fun step(run: CampaignRun, helperId: String? = null): StepOutcome {
            val live = controller.run(run.id)
            val task = requireNotNull(queue.get(requireNotNull(if (helperId == null) live.taskId else live.helpers.single { it.id == helperId }.taskId)))
            val ctx = ExecContext(task.assignedCharacter!!, task, TaskSpec.fromJson(task.spec), RunState()) {}
            return if (helperId == null) CampaignExecutor(controller, ops).step(ctx) else CampaignHelperExecutor(controller, ops).step(ctx)
        }
        /** Interleaves the specialist and supplier the way two workers would run in parallel. */
        suspend fun runBoth(run: CampaignRun, limit: Int = 300): Pair<StepOutcome, StepOutcome> {
            var parent: StepOutcome? = null
            var child: StepOutcome? = null
            repeat(limit) {
                if (child == null) step(run, "helper-1").let { if (it !is StepOutcome.Continue) child = it }
                if (parent == null) step(run).let { if (it !is StepOutcome.Continue) parent = it }
                if (parent != null && child != null) return parent!! to child!!
                if (parent != null && child == null && parent is StepOutcome.Fail) return parent!! to (child ?: parent!!)
            }
            error("Shared slice failed to stop")
        }
        override fun close() { client.close() }
        companion object {
            fun tile(x: Int, type: String, code: String) = MapInfo(x, code, "", x, 0, "overworld", MapAccess("standard"), MapInteraction(MapContent(type, code)))
        }
    }

    @Test fun `preview suggests a supplier with qualified alternatives and keeps the root craft on the specialist`() = runTest {
        Fixture(this).use { h ->
            h.configs.putProgression(ProgressionFixtures.config)
            val ladder = assertNotNull(ProgressionPlanner().plan(h.snapshot(), ProgressionFixtures.config).goals.single().ladder)
            assertEquals("crafter", ladder.character)
            assertTrue(ladder.stages.all { it.skill == "jewelrycrafting" }, "specialist no longer trains mining")
            val supplier = ladder.suppliers.single()
            assertEquals("miner", supplier.character, "fewest training levels wins")
            assertEquals("gold_bar", supplier.itemCode)
            assertEquals(1, supplier.quantity)
            assertEquals(listOf("gather:iron_rocks:10->15"), supplier.stages.map { "${it.kind}:${it.code}:${it.fromLevel}->${it.targetLevel}" })
            assertEquals(listOf("miner", "spare"), supplier.candidates.map { it.character }, "user can choose any qualified character")
            assertTrue(supplier.candidates.all { it.idle })
            assertTrue(h.queue.list().isEmpty())
            // The suggestion is approvable as-is.
            val run = h.approve(listOf(CampaignHelperRequest(supplier.character, supplier.itemCode, supplier.quantity, supplier.maxActions,
                supplier.stages.map { CampaignStageRequest(it.kind, it.code, it.targetLevel, it.maxAttempts) })),
                ladder.stages.map { CampaignStageRequest(it.kind, it.code, it.targetLevel, it.maxAttempts) }, budget = 200)
            assertEquals(1, run.helpers.single().stages.size)
            assertEquals(CampaignPhase.WAITING_HELPERS, run.phase)
        }
    }

    @Test fun `two characters train in parallel hand off a bar and earn official credit`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            assertEquals(listOf("miner-stage-1"), run.helpers.single().stages.map { it.id })
            h.controller.resume(run.id)
            val (parent, child) = h.runBoth(run)
            assertIs<StepOutcome.Complete>(child, child.toString())
            assertIs<StepOutcome.Complete>(parent, parent.toString())
            assertEquals(1, h.progress)
            assertEquals(5, h.actions.count { it == "miner:gather:iron_rocks" })
            assertEquals(1, h.actions.count { it == "miner:craft:gold_bar" })
            assertEquals(1, h.actions.count { it == "miner:deposit:gold_bar" })
            assertTrue(h.actions.none { it.startsWith("crafter:gather:iron") || it == "crafter:craft:gold_bar" }, "specialist never duplicates supplier work")
            // Parallel: the specialist trained before the supplier finished delivering.
            assertTrue(h.actions.indexOf("crafter:craft:ring_a") < h.actions.indexOf("miner:deposit:gold_bar"))
            assertTrue(h.actions.indexOf("miner:deposit:gold_bar") < h.actions.indexOf("crafter:craft:necklace"))
            val done = h.controller.run(run.id)
            assertEquals(listOf(5), done.helpers.single().stages.map { it.attempts })
            assertEquals(listOf(5, 3), done.stages.map { it.attempts })
            assertEquals(h.dispatched.values.sum(), done.actionAttempts)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `restart and a lost supplier response never repeat stages or deliveries`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            h.loseResponse = "miner" to "iron_rocks"
            assertFailsWith<CancellationException> { repeat(20) { h.step(run, "helper-1") } }
            h.loseResponse = null
            assertEquals(1, h.controller.run(run.id).helpers.single().stages.single().attempts, "lost attempt is never refunded")
            h.controller = h.newController()
            h.controller.restoreCommitments()
            h.loseResponse = "miner" to "deposit"
            assertFailsWith<CancellationException> { repeat(40) { h.step(run, "helper-1") } }
            h.loseResponse = null
            h.controller = h.newController()
            h.controller.restoreCommitments()
            val (parent, child) = h.runBoth(run)
            assertIs<StepOutcome.Complete>(child)
            assertIs<StepOutcome.Complete>(parent, parent.toString())
            assertEquals(5, h.actions.count { it == "miner:gather:iron_rocks" })
            assertEquals(1, h.actions.count { it == "miner:deposit:gold_bar" }, "recovered receipt, not a second delivery")
            assertEquals(1, h.progress)
            assertEquals(h.dispatched.values.sum(), h.controller.run(run.id).actionAttempts)
        }
    }

    @Test fun `supplier no-XP and cap bounds stop the whole slice without reassigning work`() = runTest {
        Fixture(this).use { h ->
            h.minerGainsXp = false
            val run = h.approve()
            h.controller.resume(run.id)
            val (parent, child) = h.runBoth(run)
            assertIs<StepOutcome.Fail>(child)
            assertTrue((child as StepOutcome.Fail).message.contains("no official skill XP"), child.message)
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
            assertEquals(3, h.actions.count { it == "miner:gather:iron_rocks" })
            assertTrue(h.actions.none { it.contains("gold_bar") || it.contains("necklace") })
            assertNotNull(parent)
        }
    }

    @Test fun `invalid shared ladders are rejected before any queue work`() = runTest {
        Fixture(this).use { h ->
            val iron = CampaignStageRequest("gather", "iron_rocks", 15, 10)
            val invalid = mapOf(
                "supplier lacks the unlock" to listOf(h.supplier(emptyList())),
                "supplier trains past need" to listOf(h.supplier(listOf(CampaignStageRequest("gather", "iron_rocks", 17, 10)))),
                "supplier equipment training" to listOf(h.supplier(listOf(iron, CampaignStageRequest("craft", "ring_a", 22, 5)))),
                "supplier stage crafts its hand-off" to listOf(h.supplier(listOf(iron, CampaignStageRequest("craft", "gold_bar", 16, 1)))),
                "stage caps leave no production room" to listOf(h.supplier(cap = 10)),
                "a supplier that is the specialist" to listOf(h.supplier(who = "crafter")),
                "unreachable character from scratch" to listOf(h.supplier(listOf(iron), who = "spare")),
            )
            for ((name, helpers) in invalid) {
                assertFailsWith<IllegalArgumentException>(name) { h.approve(helpers) }
                assertTrue(h.queue.list().isEmpty(), name)
            }
            assertFailsWith<IllegalArgumentException>("shared caps exceed budget") { h.approve(budget = 22) }
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `a third character is pulled in only when it is free`() {
        val items = listOf(Item("Ore", "iron_ore", 1, "resource", "", "", tradeable = true), Item("Herb", "herb", 1, "resource", "", "", tradeable = true),
            ProgressionFixtures.item("gold_bar", "mining", 15, "iron_ore", 1), ProgressionFixtures.item("potion", "alchemy", 15, "herb", 1),
            ProgressionFixtures.item("necklace", "jewelrycrafting", 20, "gold_bar", 1).let {
                it.copy(craft = it.craft!!.copy(items = listOf(SimpleItem("gold_bar", 1), SimpleItem("potion", 1)))) })
        val resources = listOf(Resource("Iron", "iron_rocks", "mining", 10, listOf(DropRate("iron_ore", 1, 1, 1))),
            Resource("Herb", "herb_patch", "alchemy", 10, listOf(DropRate("herb", 1, 1, 1))))
        fun c(name: String, mining: Int, alchemy: Int) = ProgressionFixtures.character(name).copy(
            levels = mapOf("mining" to mining, "alchemy" to alchemy, "jewelrycrafting" to 20), xp = mapOf("mining" to 0, "alchemy" to 0))
        val crew = listOf(c("crafter", 1, 1), c("miner", 12, 1), c("alchemist", 1, 12))
        val s = ProgressionFixtures.snapshot().copy(items = items, resources = resources, characters = crew)
        val free = assertNotNull(CampaignLadders.suggestShared(s, ProgressionFixtures.config, "necklace", crew[0], crew))
        assertEquals(setOf("miner" to "gold_bar", "alchemist" to "potion"), free.suppliers.map { it.character to it.itemCode }.toSet())
        val busyTask = QueuedTask(1, "gather", buildJsonObject { }, 10, TaskSource.MANUAL, TaskStatus.PENDING, assignedCharacter = "alchemist", createdAtMillis = 1, updatedAtMillis = 1)
        val busy = assertNotNull(CampaignLadders.suggestShared(s.copy(queuedTasks = listOf(busyTask)), ProgressionFixtures.config, "necklace", crew[0], crew))
        assertEquals(1, busy.suppliers.size, "second supplier only when someone is free")
        assertTrue(busy.suppliers.single().candidates.isNotEmpty())
    }

    @Test fun `old helper requests carry no supplier training authority`() {
        val json = Json { ignoreUnknownKeys = true }
        assertTrue(json.decodeFromString<CampaignHelperRequest>("""{"character":"m","itemCode":"bar","quantity":1}""").stages.isEmpty())
    }
}
