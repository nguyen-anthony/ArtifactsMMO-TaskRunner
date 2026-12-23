package com.artifactsmmo.client.services

import com.artifactsmmo.client.ArtifactsMMOClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class AchievementServiceTest {
    @Test fun `account achievement retains objective progress rewards and unknown fields`() = runTest {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/accounts/account/achievements", request.url.encodedPath)
            respond("""{"data":[{"code":"pearls","name":"Pearls","points":1,"objectives":[
                {"type":"gathering","target":"small_pearls","total":500,"progress":125}],
                "rewards":{"gold":1000,"items":null},"future_field":true}],"total":1,"page":1,"pages":1,"size":25}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        ArtifactsMMOClient(token = "test", engine = engine).use { client ->
            val achievement = client.account.getAccountAchievements("account", size = 25).data.single()
            assertEquals(125, achievement.objectives!!.single().progress)
            assertEquals(1000, achievement.rewards!!.gold)
            assertFalse(achievement.isCompleted)
        }
    }

    @Test fun `legacy achievement shape has unknown not zero progress`() = runTest {
        val engine = MockEngine { respond("""{"data":[{"code":"legacy"}],"page":1,"pages":1,"total":1}""",
            HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        ArtifactsMMOClient(token = "test", engine = engine).use { client ->
            val a = client.account.getAccountAchievements("account").data.single()
            assertNull(a.points)
            assertNull(a.objectives)
        }
    }
}
