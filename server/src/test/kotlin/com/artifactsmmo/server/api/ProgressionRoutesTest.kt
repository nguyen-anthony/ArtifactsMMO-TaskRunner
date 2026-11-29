package com.artifactsmmo.server.api

import com.artifactsmmo.client.models.*
import com.artifactsmmo.engine.Engine
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.progression.ProgressionService
import com.artifactsmmo.engine.progression.ProgressionSnapshot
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
