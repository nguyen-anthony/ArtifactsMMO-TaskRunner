package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Condition
import com.artifactsmmo.client.models.Item
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ItemLevelTest {

    private fun item(level: Int, conditions: List<Condition>) = Item(
        name = "x", code = "x", level = level, type = "utility", subtype = "potion",
        description = "", tradeable = true, conditions = conditions,
    )

    @Test
    fun levelConditionBelowItemLevelAllowsLowerCharacters() {
        val greaterHealth = item(40, listOf(Condition(code = "level", operator = "gt", value = 34)))
        assertTrue(ItemLevel.usableAt(35, greaterHealth))
        assertTrue(ItemLevel.usableAt(37, greaterHealth))
        assertFalse(ItemLevel.usableAt(34, greaterHealth))
    }

    @Test
    fun withoutLevelConditionTheItemLevelApplies() {
        val skillGated = item(20, listOf(Condition(code = "mining_level", operator = "gt", value = 19)))
        assertFalse(ItemLevel.usableAt(19, skillGated))
        assertTrue(ItemLevel.usableAt(20, skillGated))
    }
}
