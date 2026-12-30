package com.artifactsmmo.core.task

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharedGearTest {
    private val rune = "greater_healing_rune"
    private val config = SharedGearConfig(priority = listOf("Ront", "Shella", "Reila"))

    @Test
    fun codesIncludeRunesAndExplicitItemsOnlyWhenEnabled() {
        val c = config.copy(items = listOf("skullforged_ring"))
        assertEquals(setOf("skullforged_ring", rune), SharedGear.codes(c, listOf(rune)))
        assertEquals(setOf("skullforged_ring"), SharedGear.codes(c.copy(runes = false), listOf(rune)))
        assertTrue(SharedGear.codes(c.copy(enabled = false), listOf(rune)).isEmpty())
    }

    @Test
    fun releasesOnlySlotsHoldingSharedItems() {
        val equipped = mapOf("weapon" to "fishing_net", "rune" to rune, "ring1" to "mithril_ring", "ring2" to "")
        assertEquals(listOf("rune"), SharedGear.releaseSlots(equipped, setOf(rune)))
    }

    @Test
    fun lastBankCopyIsHiddenWhileAHigherPriorityCharacterFights() {
        val bank = mapOf(rune to 1)
        assertEquals(setOf(rune), SharedGear.hiddenFor(config, "Shella", setOf(rune), bank, setOf("Ront", "Shella"), SharedGearHolders()))
        // The top character always sees it, and lower ones only lose it to higher fighters.
        assertTrue(SharedGear.hiddenFor(config, "Ront", setOf(rune), bank, setOf("Ront", "Shella"), SharedGearHolders()).isEmpty())
        assertTrue(SharedGear.hiddenFor(config, "Shella", setOf(rune), bank, setOf("Shella", "Reila"), SharedGearHolders()).isEmpty())
    }

    @Test
    fun higherFighterAlreadyHoldingACopyDoesNotClaimTheBankOne() {
        val holders = SharedGearHolders(held = mapOf("Ront" to mapOf(rune to 1)))
        assertTrue(SharedGear.hiddenFor(config, "Shella", setOf(rune), mapOf(rune to 1), setOf("Ront"), holders).isEmpty())
    }

    @Test
    fun spareCopiesStayVisibleAndPerItemPriorityOverrides() {
        assertTrue(SharedGear.hiddenFor(config, "Shella", setOf(rune), mapOf(rune to 2), setOf("Ront"), SharedGearHolders()).isEmpty())
        val reilaFirst = config.copy(itemPriority = mapOf(rune to listOf("Reila", "Ront")))
        assertTrue(SharedGear.hiddenFor(reilaFirst, "Reila", setOf(rune), mapOf(rune to 1), setOf("Ront"), SharedGearHolders()).isEmpty())
        assertEquals(setOf(rune), SharedGear.hiddenFor(reilaFirst, "Shella", setOf(rune), mapOf(rune to 1), setOf("Ront"), SharedGearHolders()))
    }

    @Test
    fun unlistedCharactersShareTheLowestRank() {
        val c = SharedGearConfig()
        assertTrue(SharedGear.hiddenFor(c, "A", setOf(rune), mapOf(rune to 1), setOf("B"), SharedGearHolders()).isEmpty())
    }
}
