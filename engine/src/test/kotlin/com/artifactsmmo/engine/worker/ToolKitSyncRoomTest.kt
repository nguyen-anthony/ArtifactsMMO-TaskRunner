package com.artifactsmmo.engine.worker

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.InventorySlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

@OptIn(kotlin.time.ExperimentalTime::class)
class ToolKitSyncRoomTest {
    private fun slots(vararg filled: Pair<String, Int>, total: Int = 20) =
        (filled.mapIndexed { i, (code, qty) -> InventorySlot(i + 1, code, qty) } +
            (filled.size until total).map { InventorySlot(it + 1, "", 0) })

    @Test
    fun keepsTenPercentSlackAndNeedsFreeSlots() {
        // 176 max, 175 used (food-filled boss inventory): no room at all.
        assertEquals(true, toolRoom(character(176, slots("cooked_bass" to 135, "earth_boost_potion" to 40))) <= 0)
        // 100 max, 50 used, 18 free slots: 100 - 50 - 10 slack = 40 units, capped by slots.
        assertEquals(18, toolRoom(character(100, slots("a" to 25, "b" to 25))))
        // 100 max, 85 used: 5 units left above the slack.
        assertEquals(5, toolRoom(character(100, slots("a" to 85))))
        // Banking 10 units first frees room.
        assertEquals(15, toolRoom(character(100, slots("a" to 85)), depositedUnits = 10))
    }

    private fun character(max: Int, slots: List<InventorySlot>) = Character(
        name = "Ront", account = "account", skin = "skin", level = 12, xp = 0, maxXp = 100,
        gold = 0, speed = 0,
        miningLevel = 1, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 1, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 1, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 1, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 1, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 1, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 1, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 1, alchemyXp = 0, alchemyMaxXp = 100,
        hp = 185, maxHp = 185, haste = 0, criticalStrike = 0, wisdom = 0,
        prospecting = 0, initiative = 0, threat = 0,
        attackFire = 0, attackEarth = 0, attackWater = 0, attackAir = 0,
        dmg = 0, dmgFire = 0, dmgEarth = 0, dmgWater = 0, dmgAir = 0,
        resFire = 0, resEarth = 0, resWater = 0, resAir = 0,
        x = 0, y = 0, layer = "overworld", mapId = 1, cooldown = 0,
        cooldownExpiration = Instant.fromEpochMilliseconds(0),
        weaponSlot = "", runeSlot = "", shieldSlot = "", helmetSlot = "",
        bodyArmorSlot = "", legArmorSlot = "", bootsSlot = "", ring1Slot = "",
        ring2Slot = "", amuletSlot = "", artifact1Slot = "", artifact2Slot = "",
        artifact3Slot = "", utility1Slot = "", utility1SlotQuantity = 0,
        utility2Slot = "", utility2SlotQuantity = 0, bagSlot = "",
        task = "", taskType = "", taskProgress = 0, taskTotal = 0,
        inventoryMaxItems = max, inventory = slots,
    )
}
