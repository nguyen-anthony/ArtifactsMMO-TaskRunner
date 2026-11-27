package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.Item

/**
 * Character-level gate for using/equipping an item. The item's `level` condition is
 * authoritative: it can be lower than the item level (greater_health_potion is level 40 but
 * usable at character level 35+, `level gt 34`). Items without one fall back to the item level.
 */
object ItemLevel {
    fun usableAt(char: Character, item: Item): Boolean = usableAt(char.level, item)

    fun usableAt(level: Int, item: Item): Boolean {
        val conditions = item.conditions.orEmpty().filter { it.code == "level" }
        if (conditions.isEmpty()) return item.level <= level
        return conditions.all { c ->
            when (c.operator) {
                "gt" -> level > c.value
                "lt" -> level < c.value
                "eq" -> level == c.value
                "ne" -> level != c.value
                else -> true
            }
        }
    }
}
