package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.Monster
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(kotlin.time.ExperimentalTime::class)
class LoadoutHeuristicTest {
    @Test
    fun elementalDamageBonusScalesAttackFromDifferentGearSlot() {
        val base = character(attackEarth = 100, dmgEarth = 0)
        val synergized = base.copy(dmgEarth = 50)
        val monster = monster(resEarth = 0)
        val baseScore = GearOptimizer.evaluateLoadout(base, monster)
        val synergyScore = GearOptimizer.evaluateLoadout(synergized, monster)

        assertTrue(synergyScore.expectedDamage > baseScore.expectedDamage)
        assertTrue(synergyScore.combatRatio > baseScore.combatRatio)
    }

    @Test
    fun resistanceAndHpIncreaseSurvivability() {
        val base = character(maxHp = 100, resEarth = 0)
        val defensive = base.copy(maxHp = 150, resEarth = 50)
        val monster = monster(attackEarth = 100)
        val baseScore = GearOptimizer.evaluateLoadout(base, monster)
        val defensiveScore = GearOptimizer.evaluateLoadout(defensive, monster)

        assertTrue(defensiveScore.effectiveHp > baseScore.effectiveHp)
    }

    @Test
    fun actingFirstSavesTheMonstersLastHit() {
        // 100 dmg vs 1000 HP = 10 hits; the monster hits 10 times if it acts first, 9 if we do.
        val monster = monster(attackEarth = 10, initiative = 50)
        val slow = GearOptimizer.evaluateLoadout(character(maxHp = 1000, initiative = 0), monster)
        val fast = GearOptimizer.evaluateLoadout(character(maxHp = 1000, initiative = 100), monster)

        assertEquals(0.10, slow.hpLostFraction, 1e-9)
        assertEquals(0.09, fast.hpLostFraction, 1e-9)
        assertTrue(fast.cycleSeconds < slow.cycleSeconds)
    }

    @Test
    fun loadoutThatWouldNearlyDieIsNotSafe() {
        val monster = monster(attackEarth = 90, hp = 1000)
        val heuristic = GearOptimizer.evaluateLoadout(character(maxHp = 1000), monster)

        assertFalse(heuristic.safe)
    }

    @Test
    fun cycleSecondsAppliesHasteRecoveryAndMinimums() {
        // 20 turns -> 40s, 10% haste -> 36s; 30% of 1000 HP = 300 HP rested at 5 HP/s -> 60s.
        assertEquals(96.0, GearOptimizer.cycleSeconds(20.0, 10, 0.30, 1000, foodAvailable = false), 1e-9)
        // With food: one 3s eat per full heal -> 0.30 × 3s.
        assertEquals(36.9, GearOptimizer.cycleSeconds(20.0, 10, 0.30, 1000, foodAvailable = true), 1e-9)
        // Fight cooldown floor 5s, rest floor 3s.
        assertEquals(8.0, GearOptimizer.cycleSeconds(1.0, 0, 0.01, 1000, foodAvailable = false), 1e-9)
        // No HP lost -> no recovery.
        assertEquals(5.0, GearOptimizer.cycleSeconds(1.0, 0, 0.0, 1000, foodAvailable = false), 1e-9)
    }

    @Test
    fun foodMakesProspectingBootsWorthTheExtraDamageTaken() {
        // Cultist alchemist sims at L50: cultist_boots 20.8 turns, 765/1910 HP lost, 470 PP;
        // enchanter_boots 20.7 turns, 945/1860 HP lost, 590 PP (both 7 haste).
        fun rank(turns: Double, lost: Int, maxHp: Int, pp: Int, food: Boolean) = GearOptimizer.rankSeconds(
            GearOptimizer.cycleSeconds(turns, 7, lost.toDouble() / maxHp, maxHp, food), pp, dropFocus = true,
        )
        assertTrue(rank(20.7, 945, 1860, 590, food = true) < rank(20.8, 765, 1910, 470, food = true))
        assertTrue(rank(20.7, 945, 1860, 590, food = false) > rank(20.8, 765, 1910, 470, food = false))
    }

    @Test
    fun simulatedScoreRanksFasterKillAboveEqualWinRate() {
        val slow = GearOptimizer.GearScore(1.0, 20.0, 0, 0, cycleSeconds = 90.0)
        val fast = GearOptimizer.GearScore(1.0, 22.0, 0, 0, cycleSeconds = 80.0)
        assertTrue(fast > slow)
    }

    @Test
    fun noXpFightsRankProspectingIntoTheTimePerDrop() {
        // Imp (L28) gives L41+ characters no XP; enchanter pants (+120 PP) beat a 0.3s-faster
        // loadout because 12% more drops outweighs 6% slower kills.
        assertTrue(GearOptimizer.noCombatXp(charLevel = 41, monsterLevel = 28))
        assertFalse(GearOptimizer.noCombatXp(charLevel = 37, monsterLevel = 28))
        fun score(cycle: Double, pp: Int, focus: Boolean) = GearOptimizer.GearScore(
            1.0, 2.0, pp, 0, cycleSeconds = cycle,
            rankSeconds = GearOptimizer.rankSeconds(cycle, pp, focus), dropFocus = focus,
        )
        assertTrue(score(5.3, 325, focus = true) > score(5.0, 205, focus = true))
        // With XP on the table, speed decides (within tolerance prospecting+wisdom ties).
        assertTrue(score(5.0, 205, focus = false) < score(5.3, 325, focus = false)) // tie -> more PP
        assertTrue(score(4.0, 205, focus = false) > score(8.0, 325, focus = false))
        // Prospecting doesn't rescue a much slower loadout.
        assertTrue(score(5.0, 205, focus = true) > score(7.0, 325, focus = true))
    }

    @Test
    fun heuristicUsesDropFocusOnlyWithoutXp() {
        val monster = monster(hp = 100).copy(level = 28)
        val farmer = character().copy(level = 42, prospecting = 300)
        val leveler = character().copy(level = 30, prospecting = 300)
        val f = GearOptimizer.evaluateLoadout(farmer, monster)
        val l = GearOptimizer.evaluateLoadout(leveler, monster)
        assertEquals(f.cycleSeconds / 1.3, f.rankSeconds, 1e-9)
        assertEquals(l.cycleSeconds, l.rankSeconds, 1e-9)
    }

    private fun monster(attackEarth: Int = 0, resEarth: Int = 0, hp: Int = 1000, initiative: Int = 0) = Monster(
        name = "Monster", code = "monster", level = 1, type = "normal", hp = hp,
        attackFire = 0, attackEarth = attackEarth, attackWater = 0, attackAir = 0,
        resFire = 0, resEarth = resEarth, resWater = 0, resAir = 0,
        criticalStrike = 0, initiative = initiative, minGold = 0, maxGold = 0, drops = emptyList()
    )

    @Test
    fun runeSelfHealLowersHpLostSoAStrongerRuneRanksFaster() {
        // 100 dmg vs 1200 HP = 12 hits -> 4 heals; monster hits 50 per turn.
        val monster = monster(attackEarth = 50, hp = 1200)
        val basic = rune("healing_rune", 5)
        val greater = rune("greater_healing_rune", 8)
        val withBasic = character(maxHp = 1000).applyItemDelta(null, basic)
        val withGreater = withBasic.applyItemDelta(basic, greater)

        assertEquals(5, withBasic.selfHealing)
        assertEquals(8, withGreater.selfHealing)
        val none = GearOptimizer.evaluateLoadout(character(maxHp = 1000), monster)
        val b = GearOptimizer.evaluateLoadout(withBasic, monster)
        val g = GearOptimizer.evaluateLoadout(withGreater, monster)
        assertEquals(0.60, none.hpLostFraction, 1e-9)
        assertEquals(0.40, b.hpLostFraction, 1e-9)   // 600 - 4 x 50
        assertEquals(0.28, g.hpLostFraction, 1e-9)   // 600 - 4 x 80
        assertTrue(g.cycleSeconds < b.cycleSeconds)
        assertTrue(g.effectiveHp > b.effectiveHp)
    }

    private fun rune(code: String, healing: Int) = com.artifactsmmo.client.models.Item(
        name = code, code = code, level = 20, type = "rune", subtype = "", description = "",
        effects = listOf(com.artifactsmmo.client.models.SimpleEffect("healing", healing, "")), tradeable = true,
    )

    private fun character(
        attackEarth: Int = 100,
        dmgEarth: Int = 0,
        maxHp: Int = 100,
        resEarth: Int = 0,
        initiative: Int = 0
    ) = Character(
        name = "Character", account = "account", skin = "skin", level = 1, xp = 0, maxXp = 100,
        gold = 0, speed = 0,
        miningLevel = 1, miningXp = 0, miningMaxXp = 100,
        woodcuttingLevel = 1, woodcuttingXp = 0, woodcuttingMaxXp = 100,
        fishingLevel = 1, fishingXp = 0, fishingMaxXp = 100,
        weaponcraftingLevel = 1, weaponcraftingXp = 0, weaponcraftingMaxXp = 100,
        gearcraftingLevel = 1, gearcraftingXp = 0, gearcraftingMaxXp = 100,
        jewelrycraftingLevel = 1, jewelrycraftingXp = 0, jewelrycraftingMaxXp = 100,
        cookingLevel = 1, cookingXp = 0, cookingMaxXp = 100,
        alchemyLevel = 1, alchemyXp = 0, alchemyMaxXp = 100,
        hp = maxHp, maxHp = maxHp, haste = 0, criticalStrike = 0, wisdom = 0,
        prospecting = 0, initiative = initiative, threat = 0,
        attackFire = 0, attackEarth = attackEarth, attackWater = 0, attackAir = 0,
        dmg = 0, dmgFire = 0, dmgEarth = dmgEarth, dmgWater = 0, dmgAir = 0,
        resFire = 0, resEarth = resEarth, resWater = 0, resAir = 0,
        x = 0, y = 0, layer = "overworld", mapId = 1, cooldown = 0,
        cooldownExpiration = Instant.fromEpochMilliseconds(0),
        weaponSlot = "", runeSlot = "", shieldSlot = "", helmetSlot = "",
        bodyArmorSlot = "", legArmorSlot = "", bootsSlot = "", ring1Slot = "",
        ring2Slot = "", amuletSlot = "", artifact1Slot = "", artifact2Slot = "",
        artifact3Slot = "", utility1Slot = "", utility1SlotQuantity = 0,
        utility2Slot = "", utility2SlotQuantity = 0, bagSlot = "",
        task = "", taskType = "", taskProgress = 0, taskTotal = 0,
        inventoryMaxItems = 100
    )
}
