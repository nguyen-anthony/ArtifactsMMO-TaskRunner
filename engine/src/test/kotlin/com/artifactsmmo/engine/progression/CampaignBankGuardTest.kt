package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.core.task.BankReservations
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CampaignBankGuardTest {
    @Test fun `shared bank boundary blocks competing consumer before POST and releases on pause stop`() = runTest {
        var posts = 0
        var reads = 0
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Post) { posts++; error("Protected stock must not be withdrawn") }
            reads++
            assertEquals("/my/bank/items", request.url.encodedPath)
            assertEquals("ore", request.url.parameters["item_code"])
            respond("""{"data":[{"code":"ore","quantity":5}],"page":1,"pages":1,"total":1}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        ArtifactsMMOClient(engine = engine).use { client ->
            val reservations = BankReservations()
            val guard = CampaignBankGuard(client, reservations)
            client.bank.beforeWithdrawItems = guard::check
            reservations.reserve("campaign:1", setOf("crafter"), mapOf("ore" to 4), mapOf("ore" to 5))
            assertFailsWith<IllegalArgumentException> { client.bank.withdrawItems("helper", listOf(SimpleItem("ore", 2))) }
            assertEquals(0, posts)
            assertEquals(1, reads)
            guard.check("crafter", listOf(SimpleItem("ore", 4))) // owner can consume its own claim
            assertEquals(1, reads)
            guard.check("helper", listOf(SimpleItem("ore", 1))) // surplus stays available
            assertEquals(2, reads)
            reservations.release("campaign:1")
            guard.check("helper", listOf(SimpleItem("ore", 5)))
            assertEquals(2, reads)
        }
    }
}
