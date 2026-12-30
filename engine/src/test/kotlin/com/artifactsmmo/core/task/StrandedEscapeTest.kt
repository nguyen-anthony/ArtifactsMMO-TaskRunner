package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.engine.progression.ProgressionSnapshotReaderTest
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** Stranded behind a gold gate with no potion: lose a fight to respawn at spawn, then bank. */
@OptIn(kotlin.time.ExperimentalTime::class)
class StrandedEscapeTest {
    private val json = Json { encodeDefaults = true }
    private val cooldown = """{"total_seconds":0,"remaining_seconds":0,"started_at":"1970-01-01T00:00:00Z","expiration":"1970-01-01T00:00:00Z","reason":"test"}"""
    private val worm = Monster("Duskworm", "duskworm", 50, "boss", 60000, 4, 0, 0, 0, 0, 0, 0, 0, 0, 1, emptyList(), 0, 1, emptyList())

    private fun tile(id: Int, x: Int, y: Int, content: MapContent?, transition: MapTransition? = null) =
        MapInfo(id, "t$id", "", x, y, "overworld", MapAccess("standard"), MapInteraction(content, transition))

    // Mainland: bank (0,0) + free gate (1,0) to the isle. Isle: gate (0,10) back costs 1000 gold; duskworm at (1,10).
    private val maps = listOf(
        tile(1, 0, 0, MapContent("bank", "bank")),
        tile(2, 1, 0, null, MapTransition(3, 0, 10, "overworld")),
        tile(3, 0, 10, null, MapTransition(2, 1, 0, "overworld", listOf(Condition(code = "gold", operator = "cost", value = 1000)))),
        tile(4, 1, 10, MapContent("monster", "duskworm")),
    )

    private fun run(
        winsInSim: Int, gold: Int,
        block: suspend (ActionHelper, Character) -> Character? = { h, c -> h.navigateToBank("reila", c) },
    ): Pair<Character?, List<String>> {
        var char = ProgressionSnapshotReaderTest().character().copy(
            name = "reila", x = 1, y = 10, layer = "overworld", gold = gold, hp = 900, maxHp = 1000, weaponSlot = "wrathsword",
            inventoryMaxItems = 100, inventory = (0 until 5).map { InventorySlot(it, "", 0) },
        )
        val posts = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val headers = headersOf(HttpHeaders.ContentType, "application/json")
            fun ok(body: String) = respond("""{"data":$body}""", HttpStatusCode.OK, headers)
            fun charJson() = json.encodeToString(Character.serializer(), char)
            when {
                request.method == HttpMethod.Get && path.startsWith("/characters/") -> ok(charJson())
                request.method == HttpMethod.Get && path == "/monsters/duskworm" -> ok(json.encodeToString(Monster.serializer(), worm))
                path.startsWith("/simulation") ->
                    ok("""{"results":[],"wins":$winsInSim,"losses":${20 - winsInSim},"winrate":${winsInSim * 5.0}}""")
                path.endsWith("/action/unequip") -> {
                    posts += "unequip"
                    char = char.copy(weaponSlot = "", inventory = listOf(InventorySlot(0, "wrathsword", 1)) + char.inventory.drop(1))
                    ok("""{"cooldown":$cooldown,"items":[],"character":${charJson()}}""")
                }
                path.endsWith("/action/fight") -> {
                    posts += "fight"
                    char = char.copy(x = 0, y = 0, hp = 1)
                    ok("""{"cooldown":$cooldown,"fight":{"result":"loss","turns":100,"opponent":"duskworm","logs":[],"characters":[{"character_name":"reila","xp":0,"gold":0,"drops":[],"final_hp":0}]},"characters":[${charJson()}]}""")
                }
                else -> error("Unexpected ${request.method.value} $path")
            }
        }
        val client = ArtifactsMMOClient(token = "t", baseUrl = "http://test", engine = engine, characterCacheTtlMillis = 0)
        val result = kotlinx.coroutines.runBlocking {
            val cache = ContentCache(client.content).apply { setMaps(maps) }
            val helper = ActionHelper(client, cache, BankState(client, this))
            block(helper, char)
        }
        client.close()
        return result to posts
    }

    @Test
    fun strandedCharacterLosesAFightToRespawnNextToABank() = runTest {
        val (char, posts) = run(winsInSim = 0, gold = 100)
        assertEquals(0 to 0, char!!.x to char.y)
        assertEquals(listOf("fight"), posts, "a likely loss needs no unequip")
    }

    @Test
    fun likelyWinUnequipsTheWeaponBeforeFighting() = runTest {
        val (_, posts) = run(winsInSim = 20, gold = 100)
        assertEquals(listOf("unequip", "fight"), posts)
    }

    @Test
    fun enoughCarriedGoldPaysTheGateInsteadOfDying() = runTest {
        val (escaped, posts) = run(winsInSim = 0, gold = 1000) { h, c -> h.escapeIfStranded("reila", c) }
        assertEquals(null, escaped, "a payable gate means not stranded")
        assertEquals(emptyList(), posts)
    }
}
