package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.models.SimpleEffect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoopUtilityRelevanceTest {
    private val fireBoss = mapOf("fire" to 100, "earth" to 0, "water" to 0, "air" to 0)
    private val earthWeapon = mapOf("earth" to 30)

    @Test
    fun resistancePotionForAnElementTheBossDoesNotUseIsIrrelevant() {
        assertNull(CoopOptimizer.utilityRelevance(potion("water_res_potion", "boost_res_water" to 10), fireBoss, earthWeapon))
        assertNotNull(CoopOptimizer.utilityRelevance(potion("fire_res_potion", "boost_res_fire" to 10), fireBoss, earthWeapon))
    }

    @Test
    fun allElementResistanceIsValuedByTheBossAttackItCovers() {
        val diabolic = potion(
            "diabolic_elixir",
            "boost_res_fire" to 12, "boost_res_earth" to 12, "boost_res_water" to 12, "boost_res_air" to 12
        )
        val fireRes = potion("fire_res_potion", "boost_res_fire" to 10)
        val diabolicValue = CoopOptimizer.utilityRelevance(diabolic, fireBoss, earthWeapon)!!
        val fireResValue = CoopOptimizer.utilityRelevance(fireRes, fireBoss, earthWeapon)!!
        assertTrue(diabolicValue > fireResValue)
    }

    @Test
    fun elementalDamagePotionMustMatchThePlannedWeapon() {
        assertNull(CoopOptimizer.utilityRelevance(potion("fire_boost_potion", "boost_dmg_fire" to 12), fireBoss, earthWeapon))
        assertNotNull(CoopOptimizer.utilityRelevance(potion("earth_boost_potion", "boost_dmg_earth" to 12), fireBoss, earthWeapon))
        assertNull(CoopOptimizer.utilityRelevance(potion("earth_boost_potion", "boost_dmg_earth" to 12), fireBoss, emptyMap()))
    }

    @Test
    fun healingPotionsAreAlwaysRelevant() {
        assertNotNull(CoopOptimizer.utilityRelevance(potion("health_splash_potion", "splash_restore" to 150), fireBoss, emptyMap()))
    }

    @Test
    fun teamWhoseTankSurvivesOutranksHigherDamageTeamWhoseTankDies() {
        // Boss 3000 HP: 300 team damage -> 10 turns; 600 team damage -> 5 turns.
        val survives = CoopOptimizer.teamGearScore(tankEffectiveHp = 12.0, teamDamage = 300.0, monsterHp = 3000.0)
        val dies = CoopOptimizer.teamGearScore(tankEffectiveHp = 4.0, teamDamage = 600.0, monsterHp = 3000.0)
        val survivesMoreDamage = CoopOptimizer.teamGearScore(tankEffectiveHp = 12.0, teamDamage = 400.0, monsterHp = 3000.0)
        assertTrue(survives > dies)
        assertTrue(survivesMoreDamage > survives)
        // No combat XP: drops/sec = damage × drop multiplier, but survival still comes first.
        val prospecting = CoopOptimizer.teamGearScore(tankEffectiveHp = 12.0, teamDamage = 380.0, monsterHp = 3000.0, dropMultiplier = 1.12)
        assertTrue(prospecting > CoopOptimizer.teamGearScore(tankEffectiveHp = 12.0, teamDamage = 400.0, monsterHp = 3000.0))
        assertTrue(CoopOptimizer.teamGearScore(tankEffectiveHp = 4.0, teamDamage = 600.0, monsterHp = 3000.0, dropMultiplier = 1.5) < survives)
    }

    @Test
    fun raidTeamsOnlyNeedToSurviveTheTurnLimit() {
        // 1.2M HP raid: nobody kills it, so uncapped every team "dies" and damage decides.
        val cap = CoopOptimizer.raidRoundCap(3)
        assertEquals(25.0, cap)
        val lastsTheRaid = CoopOptimizer.teamGearScore(tankEffectiveHp = 26.0, teamDamage = 200.0, monsterHp = 1_200_000.0, roundCap = cap)
        val glassCannon = CoopOptimizer.teamGearScore(tankEffectiveHp = 12.0, teamDamage = 400.0, monsterHp = 1_200_000.0, roundCap = cap)
        val sturdier = CoopOptimizer.teamGearScore(tankEffectiveHp = 18.0, teamDamage = 150.0, monsterHp = 1_200_000.0, roundCap = cap)
        assertTrue(lastsTheRaid > glassCannon)
        assertTrue(sturdier > glassCannon)
    }

    private fun potion(code: String, vararg effects: Pair<String, Int>) = Item(
        name = code, code = code, level = 1, type = "utility", subtype = "potion", description = "",
        effects = effects.map { SimpleEffect(it.first, it.second, "") }, tradeable = true
    )

    @Test
    fun greaterHealingRuneCountsAsBothSelfAndAuraHealAndOutranksTheBasicRunes() {
        val basic = rune("healing_rune", "healing" to 5)
        val aura = rune("healing_aura_rune", "healing_aura" to 10)
        val greater = rune("greater_healing_rune", "healing_aura" to 12, "healing" to 8)
        val self = CoopOptimizer.RuneCategory.SELF_HEAL
        val allies = CoopOptimizer.RuneCategory.AURA_HEAL

        assertEquals(setOf(self, allies), CoopOptimizer.classifyRune(greater))
        assertEquals(setOf(self), CoopOptimizer.classifyRune(basic))
        assertEquals(setOf(allies), CoopOptimizer.classifyRune(aura))
        assertTrue(CoopOptimizer.runeCategoryValue(greater, self) > CoopOptimizer.runeCategoryValue(basic, self))
        assertTrue(CoopOptimizer.runeCategoryValue(greater, allies) > CoopOptimizer.runeCategoryValue(aura, allies))
    }

    private fun rune(code: String, vararg effects: Pair<String, Int>) =
        potion(code, *effects).copy(type = "rune", subtype = "", level = 20)
}
