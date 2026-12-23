package com.artifactsmmo.engine.worker

import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.BankReservations
import com.artifactsmmo.core.task.BankReserver
import com.artifactsmmo.core.task.GearOptimizer
import com.artifactsmmo.core.task.TaskType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimeFightLoadoutTest {

    private val bank = mapOf("ring_of_the_adept" to 3, "gold_ring" to 4, "small_health_potion" to 50)
    private val ledger = BankReservations()
    private val reserver = object : BankReserver {
        override fun reserve(owner: String, characters: Set<String>, items: Map<String, Int>) =
            ledger.reserve(owner, characters, items, bank)
        override fun release(owner: String) { ledger.release(owner) }
    }

    /** Fake optimizer: takes up to two adept rings still unclaimed, fills the rest with gold rings. */
    private val optimize: suspend (String, String) -> GearOptimizer.OptimizationResult = { name, _ ->
        val adept = minOf(2, ledger.available(setOf(name), bank)["ring_of_the_adept"] ?: 0)
        delay(5_000) // optimization takes a while; concurrent planners must not overlap
        val rings = List(adept) { "ring_of_the_adept" } + List(2 - adept) { "gold_ring" }
        result(rings.mapIndexed { i, code -> ActionHelper.EquipAction("ring${i + 1}", code, "bank") })
    }

    @Test
    fun concurrentPlansDoNotShareScarceItems() = runTest {
        val loadout = RuntimeFightLoadout(reserver, optimize)
        val plans = listOf("Ront", "Shella", "Olivia").mapIndexed { i, name ->
            async { name to loadout.plan(name, 100L + i, "owlbear") }
        }.awaitAll().toMap()

        val adeptPlanned = plans.values.sumOf { r -> r.equipActions.count { it.itemCode == "ring_of_the_adept" } }
        assertEquals(3, adeptPlanned, "only 3 adept rings exist: $plans")
        assertEquals(0, ledger.available(setOf("nobody"), bank)["ring_of_the_adept"] ?: 0)
    }

    @Test
    fun runtimePlanSuppliesUtilitiesAndMarksOptimized() = runTest {
        val potion = GearOptimizer.UtilityEquipAction("utility1", "small_health_potion", 20, "bank")
        val loadout = RuntimeFightLoadout(reserver) { _, _ -> result(emptyList(), listOf(potion)) }
        val fight = TaskType.Fight("owlbear", "Owlbear")
        loadout.plan("Ront", 7L, "owlbear")

        val applied = loadout.applyTo("Ront", 7L, fight)
        assertTrue(applied.loadoutOptimized)
        assertEquals(listOf(potion), applied.utilityActions)
        assertFalse(loadout.applyTo("Ront", 8L, fight).loadoutOptimized, "another task keeps its own spec")
        assertEquals(20, ledger.all().single().items["small_health_potion"])

        loadout.forget("Ront", 7L)
        assertFalse(loadout.applyTo("Ront", 7L, fight).loadoutOptimized)
    }

    private fun result(
        equip: List<ActionHelper.EquipAction>,
        utilities: List<GearOptimizer.UtilityEquipAction> = emptyList(),
    ): GearOptimizer.OptimizationResult {
        val score = GearOptimizer.GearScore(1.0, 3.0, 0, 0)
        return GearOptimizer.OptimizationResult(equip, utilities, score, score, emptyList())
    }
}
