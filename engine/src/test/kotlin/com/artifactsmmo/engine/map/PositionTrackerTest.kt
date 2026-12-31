package com.artifactsmmo.engine.map

import com.artifactsmmo.client.gateway.CharacterSighting
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PositionTrackerTest {
    private fun see(name: String, x: Int, y: Int, stamp: Long, reason: String? = null, started: String? = null, layer: String = "overworld") =
        CharacterSighting(name, x, y, layer, "skin", reason, started, null, stamp)

    @Test fun `tracks moves with the previous tile and ignores older sightings`() = runTest {
        val t = PositionTracker({ setOf("Ront") })
        val got = mutableListOf<CharacterPosition>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { t.updates.toList(got) }
        t.observe(listOf(see("Ront", 0, 0, 1)))
        t.observe(listOf(see("Ront", 2, 0, 3, "movement", "t1")))
        t.observe(listOf(see("Ront", 0, 0, 2))) // stale GET that was in flight during the move
        t.observe(listOf(see("Stranger", 5, 5, 4)))
        val p = t.snapshot().single()
        assertEquals(2, p.x); assertEquals(0, p.fromX); assertEquals("movement", p.reason)
        assertEquals(2, got.size)
        job.cancel()
    }

    @Test fun `a new action on the same tile is an update, a plain re-read is not`() = runTest {
        val t = PositionTracker({ setOf("Ront") })
        val got = mutableListOf<CharacterPosition>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { t.updates.toList(got) }
        t.observe(listOf(see("Ront", 1, 1, 1)))
        t.observe(listOf(see("Ront", 1, 1, 2, "gathering", "t1")))
        t.observe(listOf(see("Ront", 1, 1, 3)))
        assertEquals(listOf(null, "gathering"), got.map { it.reason })
        assertEquals("gathering", t.snapshot().single().reason)
        job.cancel()
    }
}
