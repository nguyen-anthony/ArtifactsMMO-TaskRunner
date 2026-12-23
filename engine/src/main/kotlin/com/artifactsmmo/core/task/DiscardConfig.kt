package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.models.SimpleItem
import kotlinx.serialization.Serializable

/**
 * Account-wide drop discard list (config kind `discard`, key [KEY]): items characters delete
 * instead of carrying them to the bank (e.g. feather and raw_chicken when farming chickens for eggs).
 * Fight tasks can add their own discards or keep an item from this list ([DropDiscard.codes]).
 */
@Serializable
data class DiscardConfig(
    val items: List<String> = emptyList(),
    /** Apply to fights (regular, event, Task Master monster tasks). */
    val fights: Boolean = true,
    /** Apply to gathering. */
    val gathering: Boolean = true,
) {
    fun sanitized() = copy(items = items.map(String::trim).filter(String::isNotEmpty).distinct())

    companion object { const val KEY = "default" }
}

object DropDiscard {
    /**
     * After deleting discards on a full inventory, keep going without a bank trip only when
     * usage drops below this share of capacity (otherwise the next action would trip again).
     */
    const val RESUME_BELOW = 0.8

    /** Item types never deleted, whatever the lists say (gear, potions, food, currencies). */
    private val PROTECTED_TYPES = setOf(
        "weapon", "helmet", "shield", "body_armor", "amulet", "leg_armor", "boots", "ring",
        "rune", "artifact", "utility", "consumable", "currency", "bag",
    )

    /** Codes to discard: the account list (when it applies) plus the task's own, minus the task's keeps. */
    fun codes(config: DiscardConfig, gathering: Boolean, taskDiscard: Collection<String> = emptyList(), taskKeep: Collection<String> = emptyList()): Set<String> {
        val account = if (if (gathering) config.gathering else config.fights) config.items else emptyList()
        return (account + taskDiscard).toSet() - taskKeep.toSet()
    }

    /** True when an item of this type may be deleted (unknown items are kept). */
    fun deletable(item: Item?): Boolean = item != null && item.type !in PROTECTED_TYPES && item.subtype != "tool"

    /** Inventory stacks to delete (one delete action each). */
    fun stacks(char: Character, codes: Set<String>, deletable: (String) -> Boolean): List<SimpleItem> =
        char.inventory.filter { it.quantity > 0 && it.code in codes }
            .groupBy { it.code }
            .filterKeys(deletable)
            .map { (code, slots) -> SimpleItem(code, slots.sumOf { it.quantity }) }
}
