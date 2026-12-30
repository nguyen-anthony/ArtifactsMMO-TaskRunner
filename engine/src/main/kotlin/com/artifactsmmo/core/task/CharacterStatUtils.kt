package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.models.StorageEffect

/** Rune effect: restores this % of max HP every 3 of the character's turns. */
const val HEALING_EFFECT = "healing"

/** Self-heal % from equipped gear (healing_rune 5, greater_healing_rune 8). */
val Character.selfHealing: Int get() = effects.filter { it.code == HEALING_EFFECT }.sumOf { it.value }

/**
 * Returns a copy of this [Character] with stats modified by removing [removedItem]'s
 * effects and adding [addedItem]'s effects. Pass null for either to apply only one side.
 *
 * Used by [GearOptimizer] to build a modified character for local simulation without
 * making any API calls.
 */
@OptIn(kotlin.time.ExperimentalTime::class)
fun Character.applyItemDelta(removedItem: Item?, addedItem: Item?): Character {
    var maxHp            = this.maxHp
    var attackFire       = this.attackFire
    var attackEarth      = this.attackEarth
    var attackWater      = this.attackWater
    var attackAir        = this.attackAir
    var resFire          = this.resFire
    var resEarth         = this.resEarth
    var resWater         = this.resWater
    var resAir           = this.resAir
    var dmg              = this.dmg
    var dmgFire          = this.dmgFire
    var dmgEarth         = this.dmgEarth
    var dmgWater         = this.dmgWater
    var dmgAir           = this.dmgAir
    var criticalStrike   = this.criticalStrike
    var haste            = this.haste
    var initiative       = this.initiative
    var threat           = this.threat
    var wisdom           = this.wisdom
    var prospecting      = this.prospecting
    var inventoryMaxItems = this.inventoryMaxItems

    fun applyEffects(item: Item, sign: Int) {
        for (effect in item.effects) {
            when (effect.code) {
                "hp"              -> maxHp             += effect.value * sign
                "attack_fire"     -> attackFire        += effect.value * sign
                "attack_earth"    -> attackEarth       += effect.value * sign
                "attack_water"    -> attackWater       += effect.value * sign
                "attack_air"      -> attackAir         += effect.value * sign
                "res_fire"        -> resFire            += effect.value * sign
                "res_earth"       -> resEarth           += effect.value * sign
                "res_water"       -> resWater           += effect.value * sign
                "res_air"         -> resAir             += effect.value * sign
                "dmg"             -> dmg                += effect.value * sign
                "dmg_fire"        -> dmgFire            += effect.value * sign
                "dmg_earth"       -> dmgEarth           += effect.value * sign
                "dmg_water"       -> dmgWater           += effect.value * sign
                "dmg_air"         -> dmgAir             += effect.value * sign
                "critical_strike" -> criticalStrike     += effect.value * sign
                "haste"           -> haste              += effect.value * sign
                "initiative"      -> initiative         += effect.value * sign
                "threat"          -> threat             += effect.value * sign
                "wisdom"          -> wisdom             += effect.value * sign
                "prospecting"     -> prospecting        += effect.value * sign
                "inventory_space" -> inventoryMaxItems  += effect.value * sign
            }
        }
    }

    removedItem?.let { applyEffects(it, -1) }
    addedItem?.let   { applyEffects(it, +1) }

    // Rune self-heal lives in the character's effect list (see [Character.selfHealing]).
    fun healingOf(item: Item?) = item?.effects?.filter { it.code == HEALING_EFFECT }?.sumOf { it.value } ?: 0
    val healingDelta = healingOf(addedItem) - healingOf(removedItem)
    val effects = if (healingDelta == 0) this.effects else {
        val healing = selfHealing + healingDelta
        this.effects.filter { it.code != HEALING_EFFECT } +
            listOfNotNull(if (healing > 0) StorageEffect(HEALING_EFFECT, healing) else null)
    }

    return this.copy(
        effects           = effects,
        maxHp             = maxHp,
        attackFire        = attackFire,
        attackEarth       = attackEarth,
        attackWater       = attackWater,
        attackAir         = attackAir,
        resFire           = resFire,
        resEarth          = resEarth,
        resWater          = resWater,
        resAir            = resAir,
        dmg               = dmg,
        dmgFire           = dmgFire,
        dmgEarth          = dmgEarth,
        dmgWater          = dmgWater,
        dmgAir            = dmgAir,
        criticalStrike    = criticalStrike,
        haste             = haste,
        initiative        = initiative,
        threat            = threat,
        wisdom            = wisdom,
        prospecting       = prospecting,
        inventoryMaxItems = inventoryMaxItems
    )
}
