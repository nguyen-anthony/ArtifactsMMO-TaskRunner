package com.artifactsmmo.engine.worker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FightGearRestoreTest {
    private val prepared = mapOf(
        "weapon" to "desert_whip", "helmet" to "desert_wrap", "boots" to "adamantite_boots",
        "ring1" to "ruby_ring", "ring2" to "topaz_ring", "rune" to "greater_healing_rune",
    )

    @Test
    fun restoresSlotsOutsideTheOriginalPlanDeltaAfterAnEventSwap() {
        // The UI plan only changed the weapon; an event fight then swapped boots and rune.
        val afterEvent = prepared + mapOf("boots" to "cultist_boots", "rune" to "healing_rune")

        val actions = FightGearRestore.restoreActions(afterEvent, prepared)

        assertEquals(
            setOf("boots" to "adamantite_boots", "rune" to "greater_healing_rune"),
            actions.map { it.slot to it.itemCode }.toSet(),
        )
    }

    @Test
    fun ringsInSwappedSlotsCountAsRestored() {
        val swapped = prepared + mapOf("ring1" to "topaz_ring", "ring2" to "ruby_ring")

        assertTrue(FightGearRestore.restoreActions(swapped, prepared).isEmpty())
    }
}
