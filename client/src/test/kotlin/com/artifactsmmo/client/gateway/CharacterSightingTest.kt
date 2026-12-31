package com.artifactsmmo.client.gateway

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CharacterSightingTest {
    private fun data(s: String) = Json.parseToJsonElement(s).jsonObject["data"]

    @Test fun `action response gives position and the action`() {
        val d = data("""{"data":{"cooldown":{"total_seconds":5,"started_at":"2026-01-01T00:00:00Z","expiration":"2026-01-01T00:00:05Z","reason":"movement"},
            "destination":{"x":2,"y":0},
            "characters":[{"name":"Ront","x":2,"y":0,"layer":"overworld","skin":"men1","cooldown_expiration":"2026-01-01T00:00:05Z"}]}}""")
        val s = CharacterSighting.from(d, 7).single()
        assertEquals("Ront", s.name); assertEquals(2, s.x); assertEquals("movement", s.reason)
        assertEquals("2026-01-01T00:00:00Z", s.startedAt); assertEquals("men1", s.skin); assertEquals(7, s.stamp)
    }

    @Test fun `plain character list has no action`() {
        val d = data("""{"data":[{"name":"A","x":0,"y":1,"layer":"interior","cooldown_expiration":"x"},{"name":"B","x":3,"y":4,"cooldown_expiration":"x"}]}""")
        val all = CharacterSighting.from(d, 1)
        assertEquals(listOf("A", "B"), all.map { it.name })
        assertEquals("overworld", all[1].layer)
        assertNull(all[0].reason)
    }
}
