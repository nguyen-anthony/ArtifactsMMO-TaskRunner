package com.artifactsmmo.client.services

import com.artifactsmmo.client.ArtifactsMMOClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class RecycleRequestTest {
    @Test
    fun `enhanced recycling is sent in the request body`() = runTest {
        val bodies = mutableListOf<String>()
        val engine = MockEngine { req ->
            bodies += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            respond("""{"error":{"code":492,"message":"gold"}}""", HttpStatusCode(492, "x"),
                headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val actions = ArtifactsMMOClient(token = "t", engine = engine).actions
        runCatching { actions.recycle("a", "copper_dagger", 2, enhanced = true) }
        val sent = Json.parseToJsonElement(bodies.single()).jsonObject
        assertEquals(true, sent["enhanced"]?.jsonPrimitive?.boolean)
        assertEquals("copper_dagger", sent["code"]?.jsonPrimitive?.content)
    }
}
