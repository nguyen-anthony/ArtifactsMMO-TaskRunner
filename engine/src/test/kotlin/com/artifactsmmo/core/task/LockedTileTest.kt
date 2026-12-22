package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsMMOClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LockedTileTest {
    private val maps = """{"data":[
      {"map_id":1,"name":"Lab","skin":"","x":0,"y":0,"layer":"interior","access":{"type":"standard"},
       "interactions":{"content":{"type":"monster","code":"cultist_alchemist"}}},
      {"map_id":2,"name":"Rosenblood House","skin":"","x":1,"y":0,"layer":"interior",
       "access":{"type":"conditional","conditions":[{"code":"clean_the_lab","operator":"achievement_unlocked","value":1}]},
       "interactions":{"content":{"type":"monster","code":"rosenblood"}}}
    ],"total":2,"page":1,"size":100,"pages":1}"""

    private fun client(): ArtifactsMMOClient {
        val engine = MockEngine {
            respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound,
                headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine)
    }

    @Test
    fun lockedTileReportsItsAchievementAndUnlocksOnUpdate() = runTest {
        val file = File.createTempFile("maps", ".json").apply { writeText(maps); deleteOnExit() }
        val cache = ContentCache(client().content)
        cache.preWarmMaps(emptySet(), file)

        assertNull(cache.findMapByContent("monster", "rosenblood"))
        assertEquals(listOf("clean_the_lab"), cache.missingAchievementsFor("monster", "rosenblood"))
        assertEquals(emptyList(), cache.missingAchievementsFor("monster", "cultist_alchemist"))

        assertTrue(cache.updateAchievements(setOf("clean_the_lab")))
        assertNotNull(cache.findMapByContent("monster", "rosenblood"))
        assertEquals(emptyList(), cache.missingAchievementsFor("monster", "rosenblood"))
    }

    @Test
    fun lockedBossFailsWithTheReasonInsteadOfRetrying() = runTest {
        val file = File.createTempFile("maps", ".json").apply { writeText(maps); deleteOnExit() }
        val client = client()
        val cache = ContentCache(client.content).apply { preWarmMaps(emptySet(), file) }
        val helper = ActionHelper(client, cache, BankState(client, this))

        val locked = helper.locationMissing("monster", "rosenblood")
        assertIs<StepResult.Failed>(locked)
        assertTrue(locked.reason.contains("clean_the_lab"), locked.reason)
        assertIs<StepResult.Error>(helper.locationMissing("monster", "nonexistent"))
    }
}
