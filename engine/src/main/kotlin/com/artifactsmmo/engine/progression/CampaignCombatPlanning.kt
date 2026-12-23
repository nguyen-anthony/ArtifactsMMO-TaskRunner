package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.Monster
import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.GearOptimizer
import com.artifactsmmo.core.task.LocalFightSimulator
import kotlin.random.Random

/** Owned-gear loadout and predicted solo win rate at full HP. */
data class CombatLoadout(val gear: Map<String, String>, val winRate: Double)

/** Fight advice is injectable so tests never depend on the live simulation endpoint. */
interface CombatAdvisor {
    /** Best loadout from equipped, inventory and [bank] gear only; never purchases or crafts. */
    suspend fun loadout(char: Character, monster: Monster, bank: Map<String, Int>): CombatLoadout?
    /** Predicted win rate for the character exactly as equipped, at full HP. */
    suspend fun winRate(char: Character, monster: Monster): Double
}

internal object CampaignCombatPlanning {
    /** Solo-fightable monsters only; bosses and raids need group plans. */
    val SOLO_TYPES = setOf("normal", "elite")

    fun monsterFor(s: ProgressionSnapshot, type: String, target: String): Monster {
        val eventCodes = s.events.map { it.content.code }.toSet()
        val monster = if (type == "combat_kill") s.monsters.singleOrNull { it.code == target }
            else s.monsters.filter { m -> m.drops.any { it.code == target } && m.type in SOLO_TYPES && m.code !in eventCodes }
                .minWithOrNull(compareBy<Monster> { it.level }.thenBy { m -> m.drops.single { it.code == target }.rate }.thenBy { it.code })
        requireNotNull(monster) { "No ordinary monster for $target; bosses, raids and event monsters are not supported yet" }
        require(monster.type in SOLO_TYPES) { "${monster.code} is a ${monster.type}; group boss and raid plans are not supported yet" }
        return monster
    }

    /** Equipment slots the plan may change. Utility, rune and artifact slots are never touched. */
    val SLOTS = listOf("weapon", "shield", "helmet", "body_armor", "leg_armor", "boots", "ring1", "ring2", "amulet")

    fun equipped(char: Character, slot: String): String = when (slot) {
        "weapon" -> char.weaponSlot; "shield" -> char.shieldSlot; "helmet" -> char.helmetSlot
        "body_armor" -> char.bodyArmorSlot; "leg_armor" -> char.legArmorSlot; "boots" -> char.bootsSlot
        "ring1" -> char.ring1Slot; "ring2" -> char.ring2Slot; "amulet" -> char.amuletSlot
        else -> error("Unsupported slot $slot")
    }
}

/** Production advisor: the existing gear optimizer, with utilities ignored and win rates re-checked. */
internal class DefaultCombatAdvisor(private val helper: ActionHelper) : CombatAdvisor {
    override suspend fun loadout(char: Character, monster: Monster, bank: Map<String, Int>): CombatLoadout? {
        val result = GearOptimizer(helper).optimize(char, monster.code, bank)
        val gear = CampaignCombatPlanning.SLOTS.associateWith { slot ->
            result.targetLoadout[slot] ?: CampaignCombatPlanning.equipped(char, slot)
        }
        val rate = helper.simulateFightWithSlotOverrides(char, monster.code, gear.filterValues { it.isNotEmpty() }, 100).winrate
        return CombatLoadout(gear, rate)
    }

    override suspend fun winRate(char: Character, monster: Monster): Double {
        val local = LocalFightSimulator.simulate(char, monster, 200, Random(char.name.hashCode() xor monster.code.hashCode()))
        return if (!local.effectsIgnored) local.winRate
        else helper.simulateFightWithSlotOverrides(char, monster.code, emptyMap(), 100).winrate
    }
}
