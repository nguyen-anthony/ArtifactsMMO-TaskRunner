package com.artifactsmmo.core.task

import kotlinx.serialization.Serializable

/**
 * Scarce combat gear shared between characters (config kind `shared_gear`, key [KEY]).
 *
 * - Shared items worn by a character starting a gathering/crafting task go back to the bank,
 *   so fight planners can see them (items worn by another character are invisible to them).
 * - When fights compete for the bank copies, characters earlier in [priority] (or the item's
 *   [itemPriority] override) get them first; lower-priority fighters plan with the next best.
 */
@Serializable
data class SharedGearConfig(
    val enabled: Boolean = true,
    /** Treat every rune as shared (runes do nothing for gathering/crafting). */
    val runes: Boolean = true,
    /** Extra shared item codes (any gear slot). */
    val items: List<String> = emptyList(),
    /** Character names, highest priority first. Unlisted characters share the lowest rank. */
    val priority: List<String> = emptyList(),
    /** Per-item priority override (item code -> character names, highest first). */
    val itemPriority: Map<String, List<String>> = emptyMap(),
) {
    fun sanitized(): SharedGearConfig {
        fun clean(l: List<String>) = l.map(String::trim).filter(String::isNotEmpty).distinct()
        return copy(
            items = clean(items),
            priority = clean(priority),
            itemPriority = itemPriority.mapKeys { it.key.trim() }.filterKeys(String::isNotEmpty)
                .mapValues { clean(it.value) }.filterValues { it.isNotEmpty() },
        )
    }

    companion object { const val KEY = "default" }
}

/** Who holds which shared items right now (equipped + inventory), refreshed periodically. */
data class SharedGearHolders(
    val held: Map<String, Map<String, Int>> = emptyMap(),
    /** Characters whose Task Master task is a monster task (their task_master runs fight). */
    val monsterTaskers: Set<String> = emptySet(),
)

object SharedGear {
    /** Worker task types that fight (task_master only when the character holds a monster task). */
    val FIGHT_TASK_TYPES = setOf("fight", "boss_fight", "event_fight")

    /** Shared item codes: the explicit list plus every rune code when [SharedGearConfig.runes]. */
    fun codes(config: SharedGearConfig, runeCodes: Collection<String>): Set<String> =
        if (!config.enabled) emptySet() else config.items.toSet() + (if (config.runes) runeCodes else emptyList())

    /** Gear slots (slot -> item code) holding a shared item, in slot order. */
    fun releaseSlots(equipped: Map<String, String>, shared: Set<String>): List<String> =
        equipped.filter { (_, code) -> code.isNotEmpty() && code in shared }.keys.toList()

    /** Unequipping needs a free inventory slot and spare capacity. */
    fun hasRoomToUnequip(char: com.artifactsmmo.client.models.Character): Boolean =
        char.inventory.any { it.code.isEmpty() || it.quantity <= 0 } &&
            char.inventory.sumOf { it.quantity } < char.inventoryMaxItems

    /** Priority rank of [character] for [code] (lower = first); unlisted = [Int.MAX_VALUE]. */
    fun rank(config: SharedGearConfig, code: String, character: String): Int {
        val order = config.itemPriority[code] ?: config.priority
        return order.indexOf(character).takeIf { it >= 0 } ?: Int.MAX_VALUE
    }

    /**
     * Shared codes whose bank copies [character] must not plan with: every copy is spoken for
     * by a higher-priority character currently fighting who doesn't already hold one.
     */
    fun hiddenFor(
        config: SharedGearConfig,
        character: String,
        shared: Set<String>,
        bank: Map<String, Int>,
        fighters: Set<String>,
        holders: SharedGearHolders,
    ): Set<String> {
        if (!config.enabled) return emptySet()
        return shared.filterTo(HashSet()) { code ->
            val copies = bank[code] ?: 0
            if (copies <= 0) return@filterTo false
            val mine = rank(config, code, character)
            val claimants = fighters.count { f ->
                f != character && rank(config, code, f) < mine && (holders.held[f]?.get(code) ?: 0) <= 0
            }
            copies <= claimants
        }
    }
}
