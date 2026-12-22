package com.artifactsmmo.server.api

import com.artifactsmmo.domain.task.MemberPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EntryKeyShortfallTest {
    private val plans = listOf("Ront", "Shella", "Reila").associateWith {
        MemberPlan(transitionCosts = mapOf("lich_tomb_key" to 1, "gold" to 500))
    }

    @Test
    fun rejectsAGroupWithoutEnoughKeys() {
        assertEquals(
            "not enough dungeon keys: lich_tomb_key (need 3, have 1)",
            entryKeyShortfall(plans, bank = emptyMap(), carried = mapOf("Ront" to mapOf("lich_tomb_key" to 1))),
        )
    }

    @Test
    fun countsBankAndCarriedKeysAndIgnoresGold() {
        assertNull(
            entryKeyShortfall(plans, bank = mapOf("lich_tomb_key" to 2), carried = mapOf("Reila" to mapOf("lich_tomb_key" to 1))),
        )
    }
}
