package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.core.task.BankState
import com.artifactsmmo.engine.worker.CharacterSettings
import com.artifactsmmo.engine.worker.CharacterSettingsStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.*
import kotlin.time.Instant

class ProgressionSnapshotReaderTest {
    @Test fun `capture is GET-only accepts empty bank and caches public catalogs`() = runTest {
        val paths = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method, "Snapshot must not perform game actions")
            val path = request.url.encodedPath
            paths += path
            fun page(rows: String, total: Int = 1) = """{"data":$rows,"total":$total,"page":1,"pages":1,"size":25}"""
            val achievement = """[{"code":"ore","points":1,"objectives":[{"type":"gathering","target":"ore","total":100,"progress":10}]}]"""
            val body = when (path) {
                "/" -> """{"data":{"version":"9.0.0","season":{"number":9,"name":"Season"}}}"""
                "/items" -> page("""[{"name":"Ore","code":"ore","level":1,"type":"resource","subtype":"","description":"","tradeable":true}]""")
                "/resources" -> page("""[{"name":"Ore","code":"ore_rocks","skill":"mining","level":1,"drops":[]}]""")
                "/monsters" -> page("""[{"name":"Chicken","code":"chicken","level":1,"type":"normal","hp":10,"attack_fire":0,"attack_earth":0,"attack_water":0,"attack_air":0,"res_fire":0,"res_earth":0,"res_water":0,"res_air":0,"critical_strike":0,"initiative":0,"effects":[],"min_gold":0,"max_gold":0,"drops":[]}]""")
                "/achievements", "/accounts/account/achievements" -> page(achievement)
                "/my/details" -> """{"data":{"username":"account"}}"""
                "/my/characters" -> """{"data":[${Json.encodeToString(Character.serializer(), character())}]}"""
                "/my/bank" -> """{"data":{"slots":50,"expansions":0,"next_expansion_cost":3500,"gold":0}}"""
                "/events", "/events/active", "/npcs/items", "/my/bank/items", "/my/pending_items" -> page("[]", 0)
                else -> error("Unexpected upstream read: $path")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val settings = object : CharacterSettingsStore {
            override suspend fun get(name: String) = CharacterSettings(name)
            override suspend fun put(settings: CharacterSettings) = error("Snapshot must not change settings")
        }
        ArtifactsMMOClient(token = "mock-token", engine = engine).use { client ->
            val reader = ProgressionSnapshotReader(client, BankState(client, backgroundScope), settings, { emptyMap() })
            val snapshot = reader.capture()
            assertTrue(snapshot.bankItems.isEmpty())
            assertEquals(40, snapshot.characters.single().levels["combat"])
            assertEquals(32, snapshot.characters.single().levels["jewelrycrafting"])
            reader.capture()
            assertEquals(1, paths.count { it == "/items" })
            assertEquals(1, paths.count { it == "/achievements" })
            assertEquals(2, paths.count { it == "/my/bank/items" })
            assertEquals(2, paths.count { it == "/accounts/account/achievements" })
        }
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private fun character() = Character(
        name = "crafter", account = "account", skin = "skin", level = 40, xp = 0, maxXp = 100,
        gold = 0, speed = 0,
        miningLevel = 40, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 40, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 20, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 32, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 32, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 32, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 30, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 40, alchemyXp = 0, alchemyMaxXp = 100,
        hp = 100, maxHp = 100, haste = 0, criticalStrike = 0, wisdom = 0,
        prospecting = 0, initiative = 0, threat = 0,
        attackFire = 0, attackEarth = 0, attackWater = 0, attackAir = 0,
        dmg = 0, dmgFire = 0, dmgEarth = 0, dmgWater = 0, dmgAir = 0,
        resFire = 0, resEarth = 0, resWater = 0, resAir = 0,
        x = 0, y = 0, layer = "overworld", mapId = 1, cooldown = 0,
        cooldownExpiration = Instant.fromEpochMilliseconds(0),
        weaponSlot = "", runeSlot = "", shieldSlot = "", helmetSlot = "",
        bodyArmorSlot = "", legArmorSlot = "", bootsSlot = "", ring1Slot = "",
        ring2Slot = "", amuletSlot = "", artifact1Slot = "", artifact2Slot = "",
        artifact3Slot = "", utility1Slot = "", utility1SlotQuantity = 0,
        utility2Slot = "", utility2SlotQuantity = 0, bagSlot = "",
        task = "", taskType = "", taskProgress = 0, taskTotal = 0, inventoryMaxItems = 100,
    )
}
