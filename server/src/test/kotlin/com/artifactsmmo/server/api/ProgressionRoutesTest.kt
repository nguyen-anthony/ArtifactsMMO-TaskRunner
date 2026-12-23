package com.artifactsmmo.server.api

import com.artifactsmmo.client.models.*
import com.artifactsmmo.engine.Engine
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.progression.ProgressionService
import com.artifactsmmo.engine.progression.ProgressionSnapshot
import com.artifactsmmo.engine.progression.CampaignController
import com.artifactsmmo.domain.progression.ProgressionCharacter
import com.artifactsmmo.domain.progression.ProgressionConfig
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.engine.queue.TaskQueue
import com.artifactsmmo.engine.worker.CharacterSettingsStore
import com.artifactsmmo.server.ServerConfig
import com.artifactsmmo.server.module
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import java.lang.reflect.Proxy
import kotlin.test.*

class ProgressionRoutesTest {
    private class Memory : ConfigStore {
        private val entries = mutableMapOf<String, MutableMap<String, JsonElement>>()
        override suspend fun list(kind: String) = entries[kind].orEmpty().toMap()
        override suspend fun put(kind: String, key: String, value: JsonElement) { entries.getOrPut(kind) { mutableMapOf() }[key] = value }
        override suspend fun delete(kind: String, key: String) { entries[kind]?.remove(key) }
    }
    private inline fun <reified T> untouched(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        error("Dry run must not touch ${method.name}")
    } as T
    private val cfg = ServerConfig.fromEnv(emptyMap()).copy(adminApiKey = "test-key", cookieSecure = false)

    @Test fun `execution requires acknowledgement and separate resume while generic APIs cannot forge approvals`() = testApplication {
        val store = Memory()
        val configs = TypedConfigs(store)
        val rows = mutableMapOf<Long, QueuedTask>()
        val queue = Proxy.newProxyInstance(TaskQueue::class.java.classLoader, arrayOf(TaskQueue::class.java)) { _, method, args ->
            when (method.name) {
                "enqueue" -> {
                    val task = args[0] as NewTask
                    val id = (rows.keys.maxOrNull() ?: 0L) + 1
                    QueuedTask(id, task.type, task.spec, task.priority, task.source, TaskStatus.PENDING,
                        assignedCharacter = task.assignedCharacter, dedupeKey = task.dedupeKey,
                        expiresAtMillis = task.expiresAtMillis, createdAtMillis = 1_000, updatedAtMillis = 1_000).also { rows[id] = it }
                }
                "get" -> rows[args[0] as Long]
                "cancel" -> { val id = args[0] as Long; rows[id] = rows.getValue(id).copy(status = TaskStatus.CANCELLED); Unit }
                else -> error("Unexpected queue operation ${method.name}")
            }
        } as TaskQueue
        var snapshot = ProgressionSnapshot(1_000, GameStatus("9.0.0", GameSeason(9, "Season")),
            listOf(Achievement("ore", points = 1, objectives = listOf(AchievementObjective("gathering", "ore", 100, 0)))),
            listOf(ProgressionCharacter("crafter", mapOf("mining" to 40))),
            listOf(Item("Ore", "ore", 1, "resource", "", "", tradeable = true)),
            listOf(Resource("Ore", "ore_rocks", "mining", 1, listOf(DropRate("ore", 1, 1, 1)))),
            emptyList(), emptyList(), emptyList(), Bank(50, 0, 1000, 0), emptyMap(), emptyMap())
        val service = CampaignController(configs, queue, { snapshot }, { 1_000 })
        val backend = object : ApiBackend {
            override val configStore = store
            override val queue = queue
            override val settings: CharacterSettingsStore = untouched()
            override val engine: Engine? = null
            override val campaign = service
        }
        configs.putProgression(ProgressionConfig(enabled = true))
        val goalId = com.artifactsmmo.engine.progression.ProgressionPlanner().plan(snapshot, configs.progression()).goals.single().id
        application { module(null, backend, cfg) }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/progression/execution/approve").status)
        val c = createClient { install(HttpCookies) }
        c.post("/api/login") { contentType(ContentType.Application.Json); setBody("""{"key":"test-key"}""") }
        assertEquals(HttpStatusCode.BadRequest, c.post("/api/progression/execution/approve") {
            contentType(ContentType.Application.Json)
            setBody("""{"goalId":"$goalId","character":"crafter","previewCapturedAtMillis":1000}""")
        }.status)
        assertTrue(rows.isEmpty())
        val approved = c.post("/api/progression/execution/approve") {
            contentType(ContentType.Application.Json)
            setBody("""{"goalId":"$goalId","character":"crafter","previewCapturedAtMillis":1000,"acknowledgeExecution":true}""")
        }
        assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
        assertTrue(approved.bodyAsText().contains("PAUSED"))
        val run = service.state().runs.single()
        assertFalse(service.allowed(rows.getValue(1)))
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/${run.id}/resume").status)
        assertTrue(service.allowed(rows.getValue(1)))
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/${run.id}/pause").status)
        assertFalse(service.allowed(rows.getValue(1)))
        assertEquals(HttpStatusCode.BadRequest, c.put("/api/configs/progression_execution/default") {
            contentType(ContentType.Application.Json); setBody("{}")
        }.status)
        assertEquals(HttpStatusCode.BadRequest, c.post("/api/tasks") {
            contentType(ContentType.Application.Json); setBody("""{"spec":{"kind":"campaign_run","runId":"${run.id}"}}""")
        }.status)
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/${run.id}/stop").status)
        assertEquals(TaskStatus.CANCELLED, rows.getValue(1).status)

        snapshot = snapshot.copy(
            achievements = listOf(Achievement("craft", points = 1, objectives = listOf(AchievementObjective("crafting", "necklace", 1, 0)))),
            characters = listOf(ProgressionCharacter("crafter", mapOf("mining" to 40, "jewelrycrafting" to 32), xp = mapOf("jewelrycrafting" to 10))),
            items = snapshot.items + listOf(
                Item("Training", "training", 30, "resource", "", "", craft = CraftInfo("jewelrycrafting", 30, listOf(SimpleItem("ore", 1)), 1), tradeable = true),
                Item("Necklace", "necklace", 35, "resource", "", "", craft = CraftInfo("jewelrycrafting", 35, listOf(SimpleItem("ore", 2)), 1), tradeable = true)))
        configs.putProgression(ProgressionConfig(enabled = true, equipmentCrafter = "crafter"))
        val craftingGoal = com.artifactsmmo.engine.progression.ProgressionPlanner().plan(snapshot, configs.progression()).goals.single().id
        assertEquals(HttpStatusCode.BadRequest, c.post("/api/progression/execution/approve") {
            contentType(ContentType.Application.Json)
            setBody("""{"goalId":"$craftingGoal","character":"crafter","previewCapturedAtMillis":1000,"acknowledgeExecution":true}""")
        }.status, "old clients must not silently authorize training")
        val trainingApproval = c.post("/api/progression/execution/approve") {
            contentType(ContentType.Application.Json)
            setBody("""{"goalId":"$craftingGoal","character":"crafter","previewCapturedAtMillis":1000,"acknowledgeExecution":true,"trainingRecipeCode":"training","maxTrainingCrafts":3}""")
        }
        assertEquals(HttpStatusCode.OK, trainingApproval.status, trainingApproval.bodyAsText())
        assertTrue(trainingApproval.bodyAsText().contains("\"targetLevel\":35"))
        assertTrue(trainingApproval.bodyAsText().contains("\"maxCrafts\":3"))
        assertFalse(service.allowed(rows.values.last()))
        val trainingRun = service.state().runs.last()
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/${trainingRun.id}/stop").status)
        snapshot = snapshot.copy(characters = snapshot.characters + ProgressionCharacter("miner", mapOf("mining" to 40)))
        val withHelper = c.post("/api/progression/execution/approve") {
            contentType(ContentType.Application.Json)
            setBody("""{"goalId":"$craftingGoal","character":"crafter","previewCapturedAtMillis":1000,"acknowledgeExecution":true,"trainingRecipeCode":"training","maxTrainingCrafts":3,"helpers":[{"character":"miner","itemCode":"ore","quantity":5,"maxActions":20}]}""")
        }
        assertEquals(HttpStatusCode.OK, withHelper.status, withHelper.bodyAsText())
        val crew = service.state().runs.last()
        assertEquals(1, crew.helpers.size)
        assertFalse(service.allowed(rows.getValue(crew.helpers.single().taskId!!)))
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/${crew.id}/resume").status)
        assertFalse(service.allowed(rows.getValue(crew.taskId!!)), "specialist waits for actual helper handoff")
        assertTrue(service.allowed(rows.getValue(crew.helpers.single().taskId!!)))
        assertEquals(HttpStatusCode.BadRequest, c.post("/api/tasks") {
            contentType(ContentType.Application.Json); setBody("""{"spec":{"kind":"campaign_run","runId":"${crew.id}","helperId":"helper-1"}}""")
        }.status)
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/${crew.id}/stop").status)
        assertEquals(TaskStatus.CANCELLED, rows.getValue(crew.taskId!!).status)
        assertEquals(TaskStatus.CANCELLED, rows.getValue(crew.helpers.single().taskId!!).status)

        snapshot = snapshot.copy(achievements = listOf(
            Achievement("ore_a", points = 1, objectives = listOf(AchievementObjective("gathering", "ore", 100, 0))),
            Achievement("ore_b", points = 1, objectives = listOf(AchievementObjective("gathering", "ore", 100, 0)))))
        val goals = com.artifactsmmo.engine.progression.ProgressionPlanner().plan(snapshot, configs.progression()).goals
        val slices = goals.joinToString(",") { """{"goalId":"${it.id}","character":"crafter","previewCapturedAtMillis":1000,"maxActions":10,"acknowledgeExecution":true}""" }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/progression/execution/campaigns/approve").status)
        assertEquals(HttpStatusCode.BadRequest, c.post("/api/progression/execution/campaigns/approve") {
            contentType(ContentType.Application.Json); setBody("""{"slices":[$slices],"maxActions":15}""")
        }.status)
        val oldRows = rows.size
        val multi = c.post("/api/progression/execution/campaigns/approve") {
            contentType(ContentType.Application.Json); setBody("""{"slices":[$slices],"maxActions":15,"acknowledgeExecution":true}""")
        }
        assertEquals(HttpStatusCode.OK, multi.status, multi.bodyAsText())
        val campaign = service.state().campaigns.single()
        assertEquals(oldRows, rows.size, "paused campaign approval only persists frozen intent")
        assertEquals(HttpStatusCode.BadRequest, c.post("/api/progression/execution/${campaign.runIds.first()}/resume").status)
        assertEquals(HttpStatusCode.OK, c.get("/api/progression/execution").status)
        assertEquals(oldRows, rows.size, "GET cannot schedule")
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/campaigns/${campaign.id}/resume").status)
        service.tick()
        val active = service.state().runs.single { it.id == service.state().campaigns.single().activeRunId }
        assertTrue(service.allowed(rows.getValue(active.taskId!!)))
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/campaigns/${campaign.id}/pause").status)
        assertFalse(service.allowed(rows.getValue(active.taskId!!)))
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/campaigns/${campaign.id}/resume").status)
        assertTrue(service.allowed(rows.getValue(active.taskId!!)))
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/execution/campaigns/${campaign.id}/stop").status)
        assertEquals(TaskStatus.CANCELLED, rows.getValue(active.taskId!!).status)
        assertEquals(oldRows + 1, rows.size)
    }

    @Test fun `progression requires auth and saving preview policy never touches queue or workers`() = testApplication {
        var captures = 0
        val store = Memory()
        val service = ProgressionService(TypedConfigs(store), {
            captures++
            ProgressionSnapshot(1_000, GameStatus("9.0.0", GameSeason(9, "Season")),
                listOf(Achievement("done", "2026-11-29T00:00:00Z", points = 1,
                    objectives = listOf(AchievementObjective("task", total = 1, progress = 1)))),
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), Bank(50, 0, 3500, 0), emptyMap(), emptyMap())
        }, clock = { 1_000L })
        val backend = object : ApiBackend {
            override val configStore = store
            override val queue: TaskQueue = untouched()
            override val settings: CharacterSettingsStore = untouched()
            override val engine: Engine? = null
            override val progression = service
        }
        application { module(null, backend, cfg) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/progression").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/progression/refresh").status)
        val c = createClient { install(HttpCookies) }
        c.post("/api/login") { contentType(ContentType.Application.Json); setBody("""{"key":"test-key"}""") }
        assertEquals(HttpStatusCode.OK, c.get("/api/progression").status)
        assertEquals(0, captures)
        val saved = c.put("/api/progression/config") {
            contentType(ContentType.Application.Json); setBody("""{"enabled":true,"levelSpread":5}""")
        }
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertTrue(saved.bodyAsText().contains("\"mode\":\"dry_run\""))
        assertTrue(saved.bodyAsText().contains("\"queueCoverageComplete\":true"))
        assertTrue(saved.bodyAsText().contains("\"existingWork\":[]"))
        assertTrue(saved.bodyAsText().contains("\"offerings\":[]"))
        assertEquals(1, captures)
        assertEquals(HttpStatusCode.OK, c.post("/api/progression/refresh").status)
        assertEquals(1, captures)
        assertEquals(HttpStatusCode.NotFound, c.post("/api/progression/execute").status)
        assertEquals(HttpStatusCode.BadRequest, c.put("/api/progression/config") {
            contentType(ContentType.Application.Json); setBody("""{"levelSpread":-1}""")
        }.status)
    }

    @Test fun `engine-down campaign configuration is still editable`() = testApplication {
        val backend = object : ApiBackend {
            override val configStore = Memory()
            override val queue: TaskQueue = untouched()
            override val settings: CharacterSettingsStore = untouched()
            override val engine: Engine? = null
        }
        application { module(null, backend, cfg) }
        val c = createClient { install(HttpCookies) }
        c.post("/api/login") { contentType(ContentType.Application.Json); setBody("""{"key":"test-key"}""") }
        val result = c.put("/api/progression/config") {
            contentType(ContentType.Application.Json); setBody("""{"enabled":false,"equipmentCrafter":"crafter","levelSpread":3}""")
        }
        assertEquals(HttpStatusCode.OK, result.status)
        assertTrue(result.bodyAsText().contains("\"equipmentCrafter\":\"crafter\""))
        assertTrue(result.bodyAsText().contains("Engine not running"))
    }
}
