package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.gateway.Clock
import com.artifactsmmo.client.gateway.RateLimiter
import com.artifactsmmo.client.models.*
import com.artifactsmmo.core.task.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.worker.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Solo combat plans over mocked HTTP: owned-gear loadout, full-HP rests, win-rate gate, one-loss stop. */
@OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CampaignCombatTest {
    private class Fixture(scope: TestScope, val goalType: String = "combat_kill", val target: String = "chicken") : AutoCloseable {
        var now = 1_000L
        var progress = 0
        var bank = mapOf("iron_sword" to 1)
        var char = ProgressionSnapshotReaderTest().character().copy(x = 2, hp = 50, maxHp = 100, weaponSlot = "wooden_stick", inventory = emptyList())
        var loseNextFight = false
        var dropEvery = 2
        var bestOwnedWinRate = 0.98
        val posts = mutableListOf<String>()
        val hpAtFight = mutableListOf<Int>()
        val json = Json { encodeDefaults = true }
        val chicken = Monster("Chicken", "chicken", 1, "normal", 60, 4, 0, 0, 0, 0, 0, 0, 0, 0, 1, emptyList(), 0, 1,
            listOf(DropRate("feather", 2, 1, 1)))
        val boss = chicken.copy(name = "King", code = "king", type = "boss")
        val items = listOf(Item("Feather", "feather", 1, "resource", "", "", tradeable = true),
            Item("Iron sword", "iron_sword", 5, "weapon", "", "", tradeable = true),
            Item("Stick", "wooden_stick", 1, "weapon", "", "", tradeable = true))
        val maps = listOf(tile(0, "bank", "bank"), tile(1, "monster", "chicken"), tile(2, "workshop", "cooking"))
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
                    fun charJson() = json.encodeToString(Character.serializer(), char)
                    if (request.method == HttpMethod.Get) return@addHandler when {
                        path.startsWith("/characters/") -> response(charJson())
                        path.startsWith("/items/") -> response(json.encodeToString(Item.serializer(), items.single { it.code == path.substringAfterLast('/') }))
                        path == "/my/bank/items" -> {
                            val rows = bank.filter { (code, n) -> n > 0 && request.url.parameters["item_code"]?.let { code == it } != false }
                            respond("""{"data":${json.encodeToString(rows.map { SimpleItem(it.key, it.value) })},"page":1,"pages":1,"total":${rows.size}}""", HttpStatusCode.OK, headers)
                        }
                        else -> error("Unexpected GET $path")
                    }
                    val run = configs.campaignExecution().runs.last()
                    assertTrue(run.actionAttempts > posts.size, "durable debit precedes every POST")
                    val kind = path.substringAfter("/action/")
                    posts += kind
                    val body = json.parseToJsonElement(request.body.toByteArray().decodeToString().ifBlank { "{}" })
                    val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
                    val bag = char.inventory.associate { it.code to it.quantity }.toMutableMap()
                    fun save() { char = char.copy(inventory = bag.filterValues { it > 0 }.entries.mapIndexed { i, it -> InventorySlot(i, it.key, it.value) }) }
                    when (kind) {
                        "move" -> {
                            char = char.copy(x = body.jsonObject.getValue("x").jsonPrimitive.int, y = 0)
                            response("""{"cooldown":$cooldown,"destination":${json.encodeToString(MapInfo.serializer(), maps.single { it.x == char.x })},"path":[],"character":${charJson()}}""")
                        }
                        "rest" -> {
                            val restored = char.maxHp - char.hp
                            char = char.copy(hp = char.maxHp)
                            response("""{"cooldown":$cooldown,"hp_restored":$restored,"character":${charJson()}}""")
                        }
                        "equip" -> {
                            val row = body.jsonArray.single().jsonObject
                            val code = row.getValue("code").jsonPrimitive.content
                            assertEquals("weapon", row.getValue("slot").jsonPrimitive.content)
                            assertTrue((bag[code] ?: 0) > 0)
                            bag[code] = bag.getValue(code) - 1
                            bag[char.weaponSlot] = (bag[char.weaponSlot] ?: 0) + 1
                            char = char.copy(weaponSlot = code); save()
                            response("""{"cooldown":$cooldown,"items":[],"character":${charJson()}}""")
                        }
                        "fight" -> {
                            assertEquals(1, char.x)
                            assertEquals(char.maxHp, char.hp, "never fights below full HP")
                            assertEquals("iron_sword", char.weaponSlot, "fights only in the frozen loadout")
                            hpAtFight += char.hp
                            val won = !loseNextFight
                            val fightNo = posts.count { it == "fight" }
                            val drops = if (won && dropEvery > 0 && fightNo % dropEvery == 0) listOf(Drop("feather", 1)) else emptyList()
                            drops.forEach { bag[it.code] = (bag[it.code] ?: 0) + 1 }
                            char = char.copy(hp = if (won) 70 else 0); save()
                            if (won && (goalType == "combat_kill" || drops.isNotEmpty())) progress++
                            val result = if (won) "win" else "loss"
                            response("""{"cooldown":$cooldown,"fight":{"result":"$result","turns":3,"opponent":"chicken","logs":[],"characters":[{"character_name":"crafter","xp":5,"gold":1,"drops":${json.encodeToString(drops)},"final_hp":${char.hp}}]},"characters":[${charJson()}]}""")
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
                            }
                            save()
                            response("""{"cooldown":$cooldown,"items":[],"bank":[],"character":${charJson()}}""")
                        }
                        else -> error("Forbidden action path $path")
                    }
                }
            }))
        val advisor = object : CombatAdvisor {
            override suspend fun loadout(char: Character, monster: Monster, bank: Map<String, Int>) =
                CombatLoadout(CampaignCombatPlanning.SLOTS.associateWith { if (it == "weapon") "iron_sword" else CampaignCombatPlanning.equipped(char, it) }, bestOwnedWinRate)
            override suspend fun winRate(char: Character, monster: Monster) = if (char.weaponSlot == "iron_sword") bestOwnedWinRate else 0.4
        }
        val bankState = BankState(client, scope.backgroundScope, reservations = BankReservations(clock = { now }))
        val claims = CampaignCommitments(bankState.reservations)
        var controller = newController()
        val ops = SafeCampaignOps(client, ActionHelper(client, ContentCache(client.content).also { it.setMaps(maps) }, bankState), configs, { snapshot() }, { now }, advisor)
        init { client.bank.beforeWithdrawItems = CampaignBankGuard(client, bankState.reservations)::check }
        fun newController() = CampaignController(configs, queue, { snapshot() }, { now }, claims::changed)
        suspend fun snapshot() = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement("fight", goalType, target, 100, progress)),
            characters = listOf(ProgressionFixtures.character().copy(inventory = char.inventory.associate { it.code to it.quantity })),
            items = items, resources = emptyList(), monsters = listOf(chicken, boss),
            bankItems = bank.filterValues { it > 0 }, availableBank = bankState.reservations.available(emptySet(), bank), queuedTasks = queue.list())
        suspend fun approve(units: Int = 3, budget: Int = 60, helpers: List<CampaignHelperRequest> = emptyList()): CampaignRun {
            configs.putProgression(ProgressionFixtures.config)
            val goal = ProgressionPlanner().plan(snapshot(), ProgressionFixtures.config).goals.single()
            return controller.approve(CampaignStartRequest(goal.id, "crafter", now, units, budget, true, helpers = helpers)).runs.last()
        }
        suspend fun step(run: CampaignRun): StepOutcome {
            val task = requireNotNull(queue.get(requireNotNull(controller.run(run.id).taskId)))
            return CampaignExecutor(controller, ops).step(ExecContext("crafter", task, TaskSpec.fromJson(task.spec), RunState()) {})
        }
        suspend fun finish(run: CampaignRun): StepOutcome {
            repeat(200) { val r = step(run); if (r !is StepOutcome.Continue) return r }
            error("Plan failed to stop")
        }
        override fun close() { client.close() }
        companion object {
            fun tile(x: Int, type: String, code: String) = MapInfo(x, code, "", x, 0, "overworld", MapAccess("standard"), MapInteraction(MapContent(type, code)))
        }
    }

    @Test fun `kill plan equips owned gear rests to full HP and earns official kills`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            assertEquals(CampaignStatus.PAUSED, run.status)
            assertEquals("chicken", run.combat?.monster)
            assertEquals(0.95, run.combat?.minWinRate)
            assertTrue(h.posts.isEmpty())
            h.controller.resume(run.id)
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(3, h.progress)
            assertEquals(3, h.posts.count { it == "fight" })
            assertEquals(1, h.posts.count { it == "equip" }, "loadout frozen once, equipped once")
            assertTrue(h.posts.indexOf("equip") < h.posts.indexOf("fight"))
            assertTrue(h.posts.count { it == "rest" } >= 3)
            val done = h.controller.run(run.id)
            assertEquals("iron_sword", done.combat?.loadout?.get("weapon"))
            assertEquals(h.posts.size, done.actionAttempts)
            assertTrue(h.bankState.reservations.all().isEmpty())
        }
    }

    @Test fun `weak owned gear stops before any fight`() = runTest {
        Fixture(this).use { h ->
            h.bestOwnedWinRate = 0.6
            val run = h.approve()
            h.controller.resume(run.id)
            val failed = assertIs<StepOutcome.Fail>(h.finish(run))
            assertTrue(failed.message.contains("60%") && failed.message.contains("95%"), failed.message)
            assertTrue(h.posts.none { it == "fight" || it == "equip" })
        }
    }

    @Test fun `one loss stops the plan for review`() = runTest {
        Fixture(this).use { h ->
            h.loseNextFight = true
            val run = h.approve()
            h.controller.resume(run.id)
            val failed = assertIs<StepOutcome.Fail>(h.finish(run))
            assertTrue(failed.message.contains("Lost a fight"), failed.message)
            assertEquals(1, h.posts.count { it == "fight" })
            assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
        }
    }

    @Test fun `drop plan fights until the official drop count and stops on bad luck`() = runTest {
        Fixture(this, "combat_drop", "feather").use { h ->
            val run = h.approve(units = 2)
            assertEquals(9, run.combat?.maxFightsWithoutProgress, "3 x drop rate + 3")
            assertTrue("feather" in run.allowedItems)
            h.controller.resume(run.id)
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(2, h.progress)
            assertEquals(4, h.posts.count { it == "fight" })
        }
        Fixture(this, "combat_drop", "feather").use { h ->
            h.dropEvery = 0
            val run = h.approve(units = 1, budget = 100)
            h.controller.resume(run.id)
            val failed = assertIs<StepOutcome.Fail>(h.finish(run))
            assertTrue(failed.message.contains("without official progress"), failed.message)
            assertEquals(9, h.posts.count { it == "fight" })
        }
    }

    @Test fun `restart mid plan keeps the frozen loadout and never re-equips`() = runTest {
        Fixture(this).use { h ->
            val run = h.approve()
            h.controller.resume(run.id)
            repeat(40) { if (h.posts.count { it == "fight" } < 1) assertIs<StepOutcome.Continue>(h.step(run)) }
            assertEquals(1, h.posts.count { it == "fight" })
            h.controller = h.newController()
            h.controller.restoreCommitments()
            assertIs<StepOutcome.Complete>(h.finish(run))
            assertEquals(1, h.posts.count { it == "equip" })
            assertEquals(3, h.posts.count { it == "fight" })
            assertEquals(h.posts.size, h.controller.run(run.id).actionAttempts)
        }
    }

    @Test fun `bosses helpers and disallowed characters are rejected before any queue work`() = runTest {
        Fixture(this, target = "king").use { h ->
            assertFailsWith<IllegalArgumentException> { h.approve() }
            assertTrue(h.queue.list().isEmpty())
        }
        Fixture(this).use { h ->
            assertFailsWith<IllegalArgumentException> { h.approve(helpers = listOf(CampaignHelperRequest("crafter", "feather", 1))) }
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `win rate setting is bounded and old configs default to 95 percent`() {
        assertEquals(0.95, Json.decodeFromString<ProgressionConfig>("""{"enabled":true}""").minWinRate)
        assertFailsWith<IllegalArgumentException> { ProgressionConfig(minWinRate = 0.5).validate() }
    }
}
