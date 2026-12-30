package com.artifactsmmo.engine.worker

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.GearOptimizer

/**
 * A fight task's plan only lists the slots it changed. When another task (e.g. an event fight)
 * swaps gear in between, resuming must restore the whole loadout the task was prepared with,
 * not just the planned delta — so the full gear is snapshotted in [RunState.fightGear].
 */
internal object FightGearRestore {

    /** Every gear slot -> item worn (empty slots omitted). */
    fun snapshot(char: Character, equippedIn: (Character, String) -> String): Map<String, String> =
        GearOptimizer.GEAR_SLOTS.mapNotNull { s -> equippedIn(char, s.slot).takeIf { it.isNotEmpty() }?.let { s.slot to it } }
            .toMap()

    /**
     * Equip actions that bring [current] back to [target]; empty when every target item is worn
     * (ring/artifact copies may sit in a different slot of the same kind).
     */
    fun restoreActions(current: Map<String, String>, target: Map<String, String>): List<ActionHelper.EquipAction> {
        val worn = current.values.groupingBy { it }.eachCount()
        val wanted = target.values.groupingBy { it }.eachCount()
        val complete = wanted.all { (code, n) -> (worn[code] ?: 0) >= n }
        if (complete) return emptyList()
        return target.filter { (slot, code) -> current[slot] != code }
            .map { (slot, code) -> ActionHelper.EquipAction(slot, code, "bank") }
    }
}
