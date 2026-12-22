package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsApiException
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.client.utils.CharacterUtils
import kotlin.time.Clock

/**
 * True when ANY planned utility potion has run dry (slot empty or holding something else)
 * with no copies left in inventory, and the bank can supply it — the boss-fight restock
 * trigger. Per potion, not all-or-nothing: the tank's health potions can run out while a
 * boost potion in the other slot still has stock.
 */
internal suspend fun anyPlannedPotionExhausted(
    planned: List<GearOptimizer.UtilityEquipAction>,
    equipped: (slot: String) -> Pair<String, Int>,
    inventoryQty: (code: String) -> Int,
    bankQty: suspend (code: String) -> Int,
): Boolean = planned.any { p ->
    val (code, qty) = equipped(p.slot)
    (code != p.itemCode || qty == 0) && inventoryQty(p.itemCode) == 0 && bankQty(p.itemCode) > 0
}

/**
 * Executes fighting task loops.
 *
 * Loop: move to monster -> fight -> heal if needed -> repeat
 *       when inventory full -> handle drops per strategy, bank non-food, keep food on hand
 *
 * Drop strategies (per cookable drop):
 *   - COOK_AND_USE: cook and keep on hand for healing (default)
 *   - COOK_AND_BANK: cook then deposit to bank
 *   - BANK_RAW: deposit raw without cooking
 *
 * Healing priority:
 *   1. Eat cooked food from inventory (COOK_AND_USE drops only)
 *   2. Cook raw food from inventory (COOK_AND_USE drops only), then eat
 *   3. Withdraw cooked food from bank, then eat
 *   4. Rest as last resort
 */
class FightingExecutor(private val helper: ActionHelper) {

    /** Cached cookable drop info per monster, populated once per monster type. */
    private val monsterCookableCache = mutableMapOf<String, List<ActionHelper.CookableDropInfo>>()

    /**
     * Tracks which monster code each character's weapon has already been optimised for.
     * Keyed by character name so multiple characters sharing this executor instance do not
     * incorrectly skip each other's weapon-check — previously a single shared var caused
     * character A's optimisation to suppress character B's check.
     */
    private val weaponOptimisedForMonster = mutableMapOf<String, String?>()

    /**
     * Forget the per-character weapon check. Called whenever a task is (re)claimed: anything
     * that ran in between (e.g. gathering equips a pickaxe as the weapon) may have changed gear.
     */
    fun forgetLoadout(characterName: String) {
        weaponOptimisedForMonster.remove(characterName)
    }

    /** Gear optimizer — used by TaskMaster and the re-optimize button. */
    val gearOptimizer = GearOptimizer(helper)

    /** Learned food-eaten / loot-gained per fight, used to size food loads ([FoodPlanner]). */
    val fightRates = FightRateTracker()

    private companion object {
        /** Cooked COOK_AND_USE food kept per item on a bank visit before rates are learned. */
        const val LEGACY_FOOD_TO_KEEP = 25
    }

    /**
     * Run a full gear+weapon+utility optimization for TaskMaster use.
     * Delegates to [GearOptimizer.optimizeWithCacheHint] which reuses cached results
     * across similarly-leveled characters when possible.
     */
    suspend fun optimizeGearForMonster(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        monsterCode: String
    ): GearOptimizer.OptimizationResult {
        return gearOptimizer.optimizeWithCacheHint(char, monsterCode)
    }

    /**
     * Optimize and apply the loadout for [monsterCode]: bank the inventory (keeping what the
     * plan uses), equip gear and utilities, bank swapped-out gear, then mark it optimized.
     * Returns the plan (callers pass its utilities to the fight loop for refills), or null if
     * optimization failed. Individual swap failures are reported and tolerated.
     */
    suspend fun prepareLoadoutForMonster(
        characterName: String,
        monsterCode: String,
        onStatus: (String) -> Unit,
    ): GearOptimizer.OptimizationResult? {
        onStatus("Optimizing loadout for $monsterCode...")
        val char = helper.refreshCharacter(characterName)
        val result = try {
            optimizeGearForMonster(characterName, char, monsterCode)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            onStatus("Optimization failed: ${e.message}")
            return null
        }
        return applyLoadout(characterName, monsterCode, result, onStatus)
    }

    /**
     * Apply an already computed loadout: bank the inventory (keeping what the plan uses),
     * equip gear and utilities, bank swapped-out gear, then mark it optimized.
     */
    suspend fun applyLoadout(
        characterName: String,
        monsterCode: String,
        result: GearOptimizer.OptimizationResult,
        onStatus: (String) -> Unit,
    ): GearOptimizer.OptimizationResult {
        val char = helper.refreshCharacter(characterName)
        val plannedUtilityCodes = result.utilityActions.filter { it.quantity > 0 }.map { it.itemCode }.toSet()
        val keep = result.equipActions.filter { it.source == "inventory" }.map { it.itemCode }.toSet() +
            plannedUtilityCodes
        tolerate(onStatus, "Pre-task deposit") {
            onStatus("Depositing inventory before $monsterCode...")
            helper.depositInventoryExcept(characterName, keep, char)
        }

        if (result.equipActions.isNotEmpty()) {
            onStatus("Swapping ${result.equipActions.size} equipment piece(s) for $monsterCode...")
            tolerate(onStatus, "Equip swap") { helper.retrieveAndEquipItems(characterName, result.equipActions) }
        } else {
            onStatus("Gear already optimal for $monsterCode")
        }

        if (result.utilityActions.isNotEmpty()) {
            onStatus("Applying ${result.utilityActions.size} utility potion(s) for $monsterCode...")
            tolerate(onStatus, "Utility equip") { helper.retrieveAndEquipUtilities(characterName, result.utilityActions) }
        }

        // Gear swapped out from inventory lands back in inventory; bank it. The character is
        // normally still at the bank from the deposit above, so this costs no walk.
        tolerate(onStatus, "Post-swap deposit") { helper.depositInventoryExcept(characterName, plannedUtilityCodes) }

        gearOptimizer.markOptimized(characterName, monsterCode)
        return result
    }

    private suspend fun tolerate(onStatus: (String) -> Unit, what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            onStatus("$what failed: ${e.message}")
        }
    }

    /**
     * Execute a single iteration of the fight loop.
     *
     * [previousChar] may be supplied by the caller when it already holds a fresh
     * [Character] from the previous iteration's fight response. When provided the
     * leading GET /characters/{name} fetch is skipped entirely.
     */
    suspend fun executeStep(
        characterName: String,
        task: TaskType.Fight,
        onStatus: (String) -> Unit,
        previousChar: com.artifactsmmo.client.models.Character? = null
    ): StepResult {
        // Use the character threaded from the previous tick's fight response when available.
        var char = previousChar ?: helper.refreshCharacter(characterName)

        // ── One-time weapon optimisation per monster target ──
        // Runs once per character when a new monster code is encountered, then skips on every
        // subsequent iteration to avoid per-fight overhead.
        // This is a fast heuristic fallback — Fight tasks assigned via the wizard already have
        // gear+weapon optimized. The check here catches Fight tasks assigned externally or after
        // gear changes since assignment.
        if (!task.loadoutOptimized && weaponOptimisedForMonster[characterName] != task.monsterCode) {
            weaponOptimisedForMonster[characterName] = task.monsterCode
            onStatus("Checking best weapon for ${task.monsterName}...")
            val weaponSwap = try {
                gearOptimizer.findBestWeapon(char, task.monsterCode)
            } catch (_: Exception) { null }

            when {
                weaponSwap == null -> {
                    onStatus("Current weapon is optimal for ${task.monsterName}")
                }
                weaponSwap.itemCode.isEmpty() -> {
                    // No combat weapons owned — unequip the gathering tool so it isn't
                    // used as a combat weapon (e.g. fishing net vs red slimes)
                    onStatus("No combat weapons available — unequipping gathering tool...")
                    try { char = helper.unequip(characterName, "weapon") } catch (_: Exception) {}
                }
                else -> {
                    onStatus("Switching to ${weaponSwap.itemCode} (better vs ${task.monsterName})...")
                    char = helper.retrieveAndEquipItems(characterName, listOf(weaponSwap))
                }
            }
        }

        // Discover cookable drops for this monster (cached after first call), split by strategy
        val drops = dropLists(task, getCookableDrops(task.monsterCode, char))

        // Check if inventory is full: delete discarded drops in place first; bank only if still crowded
        if (helper.isInventoryFull(char)) {
            char = helper.discardFromInventory(characterName, char, drops.discard, onStatus)
            if (helper.isInventoryFull(char, DropDiscard.RESUME_BELOW)) {
                onStatus("Inventory full, handling...")
                return handleFullInventory(characterName, task.monsterCode, drops, onStatus)
            }
        }

        // Heal once HP is down to what the next fight could cost (legacy: below 90%).
        val healNow = FoodPlanner.shouldHeal(char.hp, char.maxHp, fightRates.get(characterName, task.monsterCode), helper.foodConfig)
            ?: !CharacterUtils.hasEnoughHP(char, FoodPlanner.LEGACY_HEAL_BELOW)
        if (healNow) {
            return handleHealing(characterName, char, task.monsterCode, drops, onStatus)
        }

        char = refillPlannedUtilities(characterName, char, task.utilityActions, onStatus)

        // Find monster location and move there (handles underground/interior transitions)
        val monsterMap = helper.findNearest(char, "monster", task.monsterCode)
            ?: return helper.locationMissing("monster", task.monsterCode)

        if (!helper.isAt(char, monsterMap.x, monsterMap.y) || char.layer != monsterMap.layer) {
            onStatus("Moving to ${task.monsterName}...")
            char = helper.navigateWithTeleport(characterName, char, monsterMap)
        }

        onStatus("Fighting ${task.monsterName}... (HP: ${char.hp}/${char.maxHp})")

        return try {
            val result = helper.fight(characterName)
            val fight = result.fight
            val charResult = fight.characters.find { it.characterName == characterName }
            // The updated Character is in result.characters — thread it to the next tick.
            val updatedChar = result.characters.find { it.name == characterName }

            if (fight.result == "win") {
                val drops = charResult?.drops?.joinToString(", ") { "${it.quantity}x ${it.code}" } ?: ""
                fightRates.recordFight(
                    characterName, task.monsterCode,
                    lootUnits = charResult?.drops?.sumOf { it.quantity } ?: 0,
                    hpLost = (char.hp - (updatedChar?.hp ?: char.hp)).coerceAtLeast(0),
                )
                val xp = charResult?.xp ?: 0
                val gold = charResult?.gold ?: 0
                onStatus("Won! +${xp} XP, +${gold} gold${if (drops.isNotEmpty()) ", drops: $drops" else ""}")
                StepResult.FightWon(xp, gold, updatedChar)
            } else {
                fightRates.recordLoss(characterName, task.monsterCode)
                onStatus("Lost fight against ${task.monsterName}")
                StepResult.FightLost("Lost to ${task.monsterName}")
            }
        } catch (e: ArtifactsApiException) {
            if (e.errorCode == 486) {
                StepResult.Waiting
            } else throw e
        }
    }

    /**
     * Tops up the task's planned utility potions once a slot is at or below
     * [CoopOptimizer.UTILITY_REEQUIP_THRESHOLD] (the game empties a slot that runs dry), from
     * inventory first, then the bank. Without this a fight task equips utilities once at start
     * and fights on without them once they're used up. No-op when nothing can be gained, so a
     * potion that is out everywhere doesn't cause a bank trip every step.
     */
    internal suspend fun refillPlannedUtilities(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        utilityActions: List<GearOptimizer.UtilityEquipAction>,
        onStatus: (String) -> Unit,
    ): com.artifactsmmo.client.models.Character {
        val planned = helper.alignUtilitySlots(char, utilityActions)
        if (planned.isEmpty()) return char
        fun equippedQty(a: GearOptimizer.UtilityEquipAction) =
            if (helper.getEquippedInSlot(char, a.slot) == a.itemCode) helper.getEquippedUtilityQuantity(char, a.slot) else 0
        var freeQty = (char.inventoryMaxItems - char.inventory.sumOf { it.quantity }).coerceAtLeast(0)
        val withdraw = linkedMapOf<String, Int>()
        val invLeft = mutableMapOf<String, Int>()
        val refills = mutableListOf<GearOptimizer.UtilityEquipAction>()
        for (a in planned) {
            val equipped = equippedQty(a)
            if (equipped > CoopOptimizer.UTILITY_REEQUIP_THRESHOLD) continue
            val target = a.quantity.coerceAtMost(CoopOptimizer.UTILITY_MAX_QUANTITY)
            val inInventory = invLeft.getOrPut(a.itemCode) { helper.getItemQuantity(char, a.itemCode) }
            val fromInventory = inInventory.coerceAtMost(target - equipped).coerceAtLeast(0)
            invLeft[a.itemCode] = inInventory - fromInventory
            val fromBank = (target - equipped - fromInventory)
                .coerceAtMost(helper.getBankItemQuantity(a.itemCode) - (withdraw[a.itemCode] ?: 0))
                .coerceAtMost(freeQty)
                .coerceAtLeast(0)
            if (fromInventory <= 0 && fromBank <= 0) continue
            if (fromBank > 0) {
                withdraw[a.itemCode] = (withdraw[a.itemCode] ?: 0) + fromBank
                freeQty -= fromBank
            }
            refills += a.copy(quantity = target, source = "inventory")
        }
        if (refills.isEmpty()) return char
        onStatus("Refilling utility potions: ${refills.joinToString { "${it.slot}=${it.itemCode} (${equippedQty(it)} left)" }}...")
        return try {
            if (withdraw.isNotEmpty()) {
                onStatus("Withdrawing ${withdraw.entries.joinToString { "${it.value}x ${it.key}" }} from bank...")
                helper.bankWithdrawItems(characterName, withdraw.map { SimpleItem(it.key, it.value) })
            }
            helper.retrieveAndEquipUtilities(characterName, refills)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onStatus("Utility refill failed: ${e.message}")
            helper.refreshCharacter(characterName)
        }
    }

    /**
     * Get the drop strategy for a raw item code, falling back to the task's default.
     */
    private fun getDropStrategy(task: TaskType.Fight, rawCode: String): DropStrategy {
        return task.dropStrategies[rawCode] ?: task.defaultDropStrategy
    }

    /**
     * Get cookable drops for a monster, filtering by character's cooking level.
     */
    private suspend fun getCookableDrops(
        monsterCode: String,
        char: com.artifactsmmo.client.models.Character
    ): List<ActionHelper.CookableDropInfo> {
        if (!monsterCookableCache.containsKey(monsterCode)) {
            monsterCookableCache[monsterCode] = helper.findCookableDrops(monsterCode)
        }
        val cookingLevel = CharacterUtils.getSkillLevel(char, "cooking") ?: 0
        return monsterCookableCache[monsterCode]!!.filter {
            it.cookingLevelRequired <= cookingLevel && it.useLevelRequired <= char.level
        }
    }

    /**
     * Build the set of item codes we consider "food" (raw + cooked) to keep on hand.
     * Only includes COOK_AND_USE drops.
     */
    private fun buildFoodCodes(cookAndUseDrops: List<ActionHelper.CookableDropInfo>): Set<String> {
        val codes = mutableSetOf<String>()
        for (info in cookAndUseDrops) {
            codes.add(info.rawCode)
            codes.add(info.cookedCode)
        }
        return codes
    }

    /** Drops for the current monster, split by drop strategy. */
    private data class DropLists(
        val cookAndUse: List<ActionHelper.CookableDropInfo>,
        val cookAndBank: List<ActionHelper.CookableDropInfo>,
        val bankRaw: List<ActionHelper.CookableDropInfo>,
        val foodCodes: Set<String>,
        /** Drops deleted instead of banked (account list + task discards - task keeps). */
        val discard: Set<String> = emptySet(),
    )

    private fun dropLists(task: TaskType.Fight, allCookableDrops: List<ActionHelper.CookableDropInfo>): DropLists {
        val byStrategy = allCookableDrops.groupBy { getDropStrategy(task, it.rawCode) }
        val cookAndUse = byStrategy[DropStrategy.COOK_AND_USE].orEmpty()
        return DropLists(
            cookAndUse,
            byStrategy[DropStrategy.COOK_AND_BANK].orEmpty(),
            byStrategy[DropStrategy.BANK_RAW].orEmpty(),
            buildFoodCodes(cookAndUse),
            DropDiscard.codes(helper.discardConfig, gathering = false, task.discardItems, task.keepItems),
        )
    }

    /**
     * Internal entry point for [EventExecutor] to invoke the healing logic without
     * going through the full [executeStep] (which requires a map-cache monster lookup).
     */
    internal suspend fun handleEventHealing(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        task: TaskType.Fight,
        onStatus: (String) -> Unit
    ): StepResult {
        val drops = dropLists(task, getCookableDrops(task.monsterCode, char))
        return handleHealing(characterName, char, task.monsterCode, drops, onStatus)
    }

    /** Event fights share the regular heal timing (learned per character and monster). */
    internal fun eventShouldHeal(characterName: String, monsterCode: String, char: com.artifactsmmo.client.models.Character): Boolean =
        FoodPlanner.shouldHeal(char.hp, char.maxHp, fightRates.get(characterName, monsterCode), helper.foodConfig)
            ?: !CharacterUtils.hasEnoughHP(char, FoodPlanner.LEGACY_HEAL_BELOW)

    /** Delete this fight's discarded drops from inventory (event fights call this on a full inventory). */
    internal suspend fun discardDrops(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        task: TaskType.Fight,
        onStatus: (String) -> Unit,
    ): com.artifactsmmo.client.models.Character = helper.discardFromInventory(
        characterName, char,
        DropDiscard.codes(helper.discardConfig, gathering = false, task.discardItems, task.keepItems), onStatus,
    )

    /** Event fights' full-inventory handling: cook drops, deposit loot, top food up to target. */
    internal suspend fun handleEventFullInventory(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        task: TaskType.Fight,
        onStatus: (String) -> Unit
    ): StepResult {
        val drops = dropLists(task, getCookableDrops(task.monsterCode, char))
        return handleFullInventory(characterName, task.monsterCode, drops, onStatus)
    }

    /** Heal per unit when [code] is food this character may eat in combat, else null. */
    private suspend fun combatHeal(char: com.artifactsmmo.client.models.Character, code: String): Int? {
        if (code in ActionHelper.FOOD_EXCLUDED_FROM_COMBAT) return null
        val item = try { helper.contentCache.getItemOrNull(code) } catch (_: Exception) { null } ?: return null
        if (item.type != "consumable" || !ItemLevel.usableAt(char, item)) return null
        return item.effects.firstOrNull { it.code == "heal" }?.value?.takeIf { it > 0 }
    }

    /** Units of inventory treated as loot room: [ActionHelper.isInventoryFull] trips at 90%. */
    private fun usableUnits(char: com.artifactsmmo.client.models.Character) = (char.inventoryMaxItems * 0.9).toInt()

    /**
     * Food units to carry from the bank for this character and monster ([FoodPlanner]), given
     * [nonFoodKept] units of inventory that stay after the bank visit. Null until rates are learned.
     */
    private fun foodTarget(
        characterName: String,
        monsterCode: String,
        char: com.artifactsmmo.client.models.Character,
        nonFoodKept: Int,
    ): Int? = FoodPlanner.target(usableUnits(char) - nonFoodKept, fightRates.get(characterName, monsterCode), helper.foodConfig)

    /** Eat enough of the best inventory food to cover [hpMissing]; null when there's none. */
    private suspend fun eatFromInventory(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        monsterCode: String,
        onStatus: (String) -> Unit,
    ): StepResult? {
        val (foodCode, healAmount, available) = helper.findBestFoodInInventory(char) ?: return null
        val qty = minOf(available, maxOf(1, (char.maxHp - char.hp) / healAmount))
        onStatus("Eating ${qty}x $foodCode (heals $healAmount each)...")
        val useResult = helper.useItem(characterName, foodCode, qty)
        fightRates.recordFoodEaten(characterName, monsterCode, qty)
        onStatus("Healed! HP: ${useResult.character.hp}/${useResult.character.maxHp}")
        return StepResult.Rested
    }

    /**
     * Handle healing when HP is low.
     * Priority: eat inventory food > cook raw food then eat (COOK_AND_USE only) >
     * bank visit (deposit loot + restock food) then eat > rest
     */
    private suspend fun handleHealing(
        characterName: String,
        char: com.artifactsmmo.client.models.Character,
        monsterCode: String,
        drops: DropLists,
        onStatus: (String) -> Unit
    ): StepResult {
        val hpMissing = char.maxHp - char.hp
        val cfg = helper.foodConfig

        // 0. Resting off a small wound costs no more time than eating, and saves the food.
        if (cfg.restWhenCheaper && FoodPlanner.restIsCheaper(hpMissing, foodUnits = 1)) {
            onStatus("Resting off $hpMissing HP (cheaper than eating)...")
            helper.rest(characterName)
            return StepResult.Rested
        }

        // 1. Try to eat cooked food from inventory
        eatFromInventory(characterName, char, monsterCode, onStatus)?.let { return it }

        // 2. Try to cook raw food from inventory (only COOK_AND_USE drops)
        for (info in drops.cookAndUse) {
            val rawQty = helper.getItemQuantity(char, info.rawCode)
            if (rawQty >= info.rawPerCraft) {
                val craftQty = rawQty / info.rawPerCraft
                onStatus("Cooking ${craftQty}x ${info.cookedCode} (from ${craftQty * info.rawPerCraft}x ${info.rawCode})...")
                val workshop = helper.findNearestWorkshop(char, "cooking")
                if (workshop != null) {
                    helper.navigateWithTeleport(characterName, char, workshop)
                    helper.craft(characterName, info.cookedCode, craftQty)

                    // Now eat
                    val qty = minOf(craftQty, maxOf(1, hpMissing / info.healAmount))
                    onStatus("Eating ${qty}x ${info.cookedCode}...")
                    val useResult = helper.useItem(characterName, info.cookedCode, qty)
                    fightRates.recordFoodEaten(characterName, monsterCode, qty)
                    onStatus("Healed! HP: ${useResult.character.hp}/${useResult.character.maxHp}")
                    return StepResult.Rested
                }
            }
        }

        // 3. Out of food: one bank visit deposits the loot and restocks food, then eat — unless
        //    the bank has no food, or resting costs less than this heal's share of the trip.
        val bankFood = helper.findBestFoodInBank(char)
        if (bankFood == null) {
            onStatus("HP low (${char.hp}/${char.maxHp}), no food available, resting...")
            helper.rest(characterName)
            return StepResult.Rested
        }
        if (cfg.restWhenCheaper) {
            val unitsPerTrip = foodTarget(characterName, monsterCode, char, nonFoodKept = 0)
            val bank = helper.findNearestBank(char)
            if (unitsPerTrip != null && bank != null) {
                val tiles = kotlin.math.abs(bank.x - char.x) + kotlin.math.abs(bank.y - char.y)
                val tripSeconds = 2 * tiles * TeleportAdvisor.SECONDS_PER_TILE + 2 * FoodPlanner.USE_SECONDS
                val units = maxOf(1, kotlin.math.ceil(hpMissing.toDouble() / bankFood.second).toInt())
                if (FoodPlanner.restIsCheaper(hpMissing, units, tripSeconds, unitsPerTrip)) {
                    onStatus("Out of food; resting off $hpMissing HP (cheaper than a bank trip)...")
                    helper.rest(characterName)
                    return StepResult.Rested
                }
            }
        }
        val restocked = bankVisit(characterName, monsterCode, drops, hpMissing, onStatus)
        eatFromInventory(characterName, restocked, monsterCode, onStatus)?.let { return it }

        // 4. Last resort: rest
        onStatus("HP low (${restocked.hp}/${restocked.maxHp}), no food available, resting...")
        helper.rest(characterName)
        return StepResult.Rested
    }

    /**
     * Handle full inventory during fighting: cook drops, then a bank visit that deposits loot
     * and tops food back up.
     * - COOK_AND_USE drops: cook, keep on hand for healing
     * - COOK_AND_BANK drops: cook, then deposit to bank
     * - BANK_RAW drops: deposit raw to bank
     * - Non-food items: bank per deposit rules
     */
    private suspend fun handleFullInventory(
        characterName: String,
        monsterCode: String,
        drops: DropLists,
        onStatus: (String) -> Unit
    ): StepResult {
        var char = helper.refreshCharacter(characterName)
        var totalCrafted = 0

        // Collect all drops that need cooking (COOK_AND_USE + COOK_AND_BANK)
        val dropsToCook = drops.cookAndUse + drops.cookAndBank

        if (dropsToCook.any { helper.getItemQuantity(char, it.rawCode) >= it.rawPerCraft }) {
            val workshop = helper.findNearestWorkshop(char, "cooking")
            if (workshop != null) {
                onStatus("Moving to cooking workshop...")
                helper.navigateWithTeleport(characterName, char, workshop)
                char = helper.refreshCharacter(characterName)

                for (info in dropsToCook) {
                    val rawQty = helper.getItemQuantity(char, info.rawCode)
                    val craftQty = rawQty / info.rawPerCraft
                    if (craftQty > 0) {
                        onStatus("Cooking ${craftQty}x ${info.cookedCode} (from ${craftQty * info.rawPerCraft}x ${info.rawCode})...")
                        helper.craft(characterName, info.cookedCode, craftQty)
                        totalCrafted += craftQty
                    }
                }
            }
        }

        bankVisit(characterName, monsterCode, drops, hpMissing = null, onStatus)
        return if (totalCrafted > 0) StepResult.CraftedAndBanked(totalCrafted) else StepResult.Banked
    }

    /**
     * One bank visit = full resupply: deposit loot (keeping food up to the learned target) and,
     * once rates are learned, top food back up to that target so the next trip is needed only
     * when food and loot room run out together. [hpMissing] is set when the visit is for
     * healing: without learned rates it withdraws enough to heal plus a 25-unit buffer (legacy).
     * Returns the refreshed character.
     */
    private suspend fun bankVisit(
        characterName: String,
        monsterCode: String,
        drops: DropLists,
        hpMissing: Int?,
        onStatus: (String) -> Unit,
    ): com.artifactsmmo.client.models.Character {
        var char = helper.refreshCharacter(characterName)
        // Discarded drops are deleted, never deposited.
        char = helper.discardFromInventory(characterName, char, drops.discard, onStatus)
        val plan = planDeposit(characterName, monsterCode, char, drops)
        if (plan.deposits.isNotEmpty()) {
            onStatus("Banking ${plan.deposits.sumOf { it.quantity }} items...")
            helper.bankDepositItems(characterName, plan.deposits)
            char = helper.refreshCharacter(characterName)
        }

        val carried = mutableMapOf<String, Int>()
        for (slot in char.inventory) {
            if (slot.quantity > 0 && combatHeal(char, slot.code) != null) carried.merge(slot.code, slot.quantity, Int::plus)
        }
        val target = plan.foodTarget
        // Healing visits must leave with at least enough to heal; before rates are learned they
        // add the legacy 25-unit carry buffer.
        val healBuffer = if (target == null) 25 else 0
        var need: Int? = when {
            target != null && target > carried.values.sum() -> target - carried.values.sum()
            hpMissing != null -> null // sized per chosen food below
            else -> return char
        }

        var free = (char.inventoryMaxItems - char.inventory.sumOf { it.quantity }).coerceAtLeast(0)
        if (free == 0) return char

        // Same food as carried first (fewer slots), then this monster's cooked drops, then the best in the bank.
        val candidates = linkedSetOf<String>()
        carried.keys.sortedByDescending { carried[it] }.forEach { candidates += it }
        drops.cookAndUse.forEach { candidates += it.cookedCode }
        helper.findBestFoodInBank(char)?.let { candidates += it.first }

        val withdraw = mutableListOf<SimpleItem>()
        for (code in candidates) {
            if (free <= 0) break
            val heal = combatHeal(char, code) ?: continue
            val bankQty = helper.getBankItemQuantity(code)
            if (bankQty <= 0) continue
            val left = need ?: (maxOf(1, hpMissing!! / heal) + healBuffer)
            val qty = minOf(bankQty, left, free)
            if (qty <= 0) continue
            withdraw += SimpleItem(code, qty)
            need = left - qty
            free -= qty
            if (need <= 0) break
        }
        if (withdraw.isEmpty()) return char
        onStatus("Restocking food: ${withdraw.joinToString { "${it.quantity}x ${it.code}" }}" +
            (target?.let { " (target $it)" } ?: "") + "...")
        helper.bankWithdrawItems(characterName, withdraw)
        return helper.refreshCharacter(characterName)
    }

    private data class DepositPlan(val deposits: List<SimpleItem>, val foodTarget: Int?)

    /**
     * Decide what a bank visit deposits. Food is kept up to [foodTarget] units total (best heal
     * first); before rates are learned, COOK_AND_USE cooked food is kept up to 25 per item and
     * other usable food is kept in full (legacy behaviour).
     */
    private suspend fun planDeposit(
        characterName: String,
        monsterCode: String,
        char: com.artifactsmmo.client.models.Character,
        drops: DropLists,
    ): DepositPlan {
        val cookAndBankCookedCodes = drops.cookAndBank.map { it.cookedCode }.toSet()
        val bankRawCodes = drops.bankRaw.map { it.rawCode }.toSet()
        val cookedUseCodes = drops.cookAndUse.map { it.cookedCode }.toSet()

        val deposits = mutableListOf<SimpleItem>()
        val food = mutableListOf<Triple<String, Int, Int>>() // code, heal, qty
        var nonFoodKept = 0
        for (slot in char.inventory) {
            if (slot.quantity <= 0) continue
            when {
                slot.code in cookAndBankCookedCodes || slot.code in bankRawCodes ->
                    deposits += SimpleItem(slot.code, slot.quantity)
                // Raw COOK_AND_USE food that couldn't be cooked: bank it.
                slot.code in drops.foodCodes && slot.code !in cookedUseCodes ->
                    deposits += SimpleItem(slot.code, slot.quantity)
                else -> {
                    // Protect usable food so bank-withdrawn healing food isn't deposited straight back.
                    val heal = combatHeal(char, slot.code)
                        ?: drops.cookAndUse.firstOrNull { it.cookedCode == slot.code }?.healAmount
                    if (heal != null) {
                        food += Triple(slot.code, heal, slot.quantity)
                        continue
                    }
                    val shouldDeposit = try { helper.shouldDepositItem(char, slot.code) } catch (_: Exception) { true }
                    if (shouldDeposit) deposits += SimpleItem(slot.code, slot.quantity) else nonFoodKept += slot.quantity
                }
            }
        }

        val target = foodTarget(characterName, monsterCode, char, nonFoodKept)
        if (target == null) {
            for ((code, _, qty) in food) {
                if (code in cookedUseCodes && qty > LEGACY_FOOD_TO_KEEP) deposits += SimpleItem(code, qty - LEGACY_FOOD_TO_KEEP)
            }
        } else {
            var keep = target
            for ((code, _, qty) in food.sortedByDescending { it.second }) {
                val kept = minOf(qty, keep)
                keep -= kept
                if (qty > kept) deposits += SimpleItem(code, qty - kept)
            }
        }
        return DepositPlan(deposits, target)
    }
    /**
     * Execute a single boss-fight iteration.
     *
     * Every member independently restocks, heals and moves to the boss tile. There is no
     * in-process handshake: the game state is the source of truth.
     *
     * Initiator path (task.isInitiator = true): once on the tile and healthy, look up each
     * participant via the API and fire `fight(participants)` only when all of them are on
     * the tile, healthy and off cooldown; otherwise return [StepResult.Waiting] and re-check.
     *
     * Participant path (task.isInitiator = false): once on the tile and healthy, do nothing
     * (return [StepResult.Waiting]) so the initiator always finds it idle. The fight cooldown
     * the server applies is waited out at the start of the next step.
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun executeBossStep(
        characterName: String,
        task: TaskType.BossFight,
        onStatus: (String) -> Unit,
        previousChar: com.artifactsmmo.client.models.Character? = null
    ): StepResult {
        var char = previousChar ?: helper.refreshCharacter(characterName)
        // Participants pick up the cooldown from fights the initiator fired on their behalf.
        if (char.cooldownExpiration > Clock.System.now()) {
            onStatus("Waiting out cooldown...")
            helper.waitForCooldown(char.cooldownExpiration)
        }

        // ── Restock check — evaluate BEFORE healing so we don't waste a rest action ──
        // Conditions that require leaving the dungeon for a full bank resupply:
        //   1. Inventory is full of loot (no room for boss drops)
        //   2. Both utility slots are empty AND no inventory reserves remain
        //   3. No food left AND HP is too low to fight safely
        // Planned utilities, re-aligned to the slots that already hold them (utility slots are
        // interchangeable — see ActionHelper.alignUtilitySlots).
        val plannedUtilities = helper.alignUtilitySlots(char, task.utilityActions)
        // Planned utility potions waiting in inventory for a refill are supplies, not loot.
        val protectedCodes = task.reservePotions.keys + setOfNotNull(task.foodCode) +
            plannedUtilities.map { it.itemCode } + TeleportAdvisor.RETURN_POTION_PREFERENCE
        val nonProtectedUsed = char.inventory
            .filter { it.quantity > 0 && it.code !in protectedCodes && !helper.isTool(it.code) }
            .sumOf { it.quantity }
        val totalUsed = char.inventory.filter { it.quantity > 0 }.sumOf { it.quantity }
        val inventoryFull = totalUsed >= char.inventoryMaxItems && nonProtectedUsed > 0

        // task.utilityActions is the source of truth for boss/raid utilities. Do not infer
        // intent from the currently equipped slots: they can be empty after a failed prior
        // provisioning attempt. An empty utility plan means utilities are not required.
        // Only restock for a potion the bank can actually supply, otherwise fight with what
        // we have (a trip that brings nothing back would loop forever).
        val potionsExhausted = anyPlannedPotionExhausted(
            plannedUtilities,
            equipped = { slot -> helper.getEquippedInSlot(char, slot) to helper.getEquippedUtilityQuantity(char, slot) },
            inventoryQty = { helper.getItemQuantity(char, it) },
            bankQty = { helper.getBankItemQuantity(it) },
        )

        val noFood = helper.findBestFoodInInventory(char) == null
        val hpTooLow = !CharacterUtils.hasEnoughHP(char, 0.75)
        // A bank trip only helps low HP if it can actually bring planned food back.
        // Without restockable food the trip heals nothing, and the next step would
        // send the character straight back to the bank again (infinite bank/teleport loop).
        val bankFoodQty = task.foodCode?.let { helper.getBankItemQuantity(it) } ?: 0
        val foodRestockable = task.foodCode != null && task.foodQuantity > 0 && bankFoodQty > 0
        val needsFoodRestock = noFood && hpTooLow && foodRestockable

        raidTrace(task, onStatus) {
            "step role=${if (task.isInitiator) "initiator" else "participant"} " +
                "pos=(${char.x},${char.y},${char.layer}) hp=${char.hp}/${char.maxHp} cooldown=${char.cooldown}s " +
                "inv=$totalUsed/${char.inventoryMaxItems} nonProtected=$nonProtectedUsed " +
                "food=${task.foodCode ?: "none"} invFood=${!noFood} bankFood=$bankFoodQty " +
                "utilities=${plannedUtilities.joinToString { "${it.slot}=${it.itemCode}:" +
                    "${helper.getEquippedInSlot(char, it.slot)}x${helper.getEquippedUtilityQuantity(char, it.slot)}" }.ifEmpty { "none" }} " +
                "flags[inventoryFull=$inventoryFull potionsExhausted=$potionsExhausted noFood=$noFood " +
                "hpTooLow=$hpTooLow foodRestockable=$foodRestockable]"
        }

        if (inventoryFull || potionsExhausted || needsFoodRestock) {
            val reason = when {
                inventoryFull -> "inventory full of loot"
                potionsExhausted -> "utility potions exhausted"
                else -> "no food and HP too low"
            }
            raidTrace(task, onStatus) { "restock decision: $reason" }
            onStatus("Restock needed ($reason) — heading to bank...")
            return StepResult.NeedsRestock
        }

        // ── Heal from inventory food only (no bank trips inside the dungeon) ──
        if (!CharacterUtils.hasEnoughHP(char, 0.75)) {
            val bestFood = helper.findBestFoodInInventory(char)
            if (bestFood != null) {
                val (foodCode, healAmount, available) = bestFood
                val hpMissing = char.maxHp - char.hp
                val qty = minOf(available, maxOf(1, hpMissing / healAmount))
                onStatus("Eating ${qty}x $foodCode (heals $healAmount each)...")
                val useResult = helper.useItem(characterName, foodCode, qty)
                fightRates.recordFoodEaten(characterName, task.monsterCode, qty)
                onStatus("Healed! HP: ${useResult.character.hp}/${useResult.character.maxHp}")
                return StepResult.Rested
            }
            // No food in inventory — rest as last resort
            onStatus("HP low (${char.hp}/${char.maxHp}), no food in inventory, resting...")
            helper.rest(characterName)
            return StepResult.Rested
        }

        // ── Utility slot re-equip from inventory ───────────────────────────────
        // Driven by the PLAN, not the current slots: a slot that ran dry is emptied by the
        // game, so it must still be refilled from inventory reserves. Refill when the planned
        // potion is missing or at/below the re-equip threshold — before moving to the tile.
        val reequipActions = mutableListOf<GearOptimizer.UtilityEquipAction>()
        for (planned in helper.alignUtilitySlots(char, task.utilityActions)) {
            val equippedCode = helper.getEquippedInSlot(char, planned.slot)
            val equippedQty = if (equippedCode == planned.itemCode) helper.getEquippedUtilityQuantity(char, planned.slot) else 0
            if (equippedQty > CoopOptimizer.UTILITY_REEQUIP_THRESHOLD) continue
            val inInventory = helper.getItemQuantity(char, planned.itemCode)
            if (inInventory <= 0) continue
            val newQty = (equippedQty + inInventory).coerceAtMost(CoopOptimizer.UTILITY_MAX_QUANTITY)
            onStatus("Refilling ${planned.slot} (${planned.itemCode}: $equippedQty → $newQty)...")
            reequipActions.add(GearOptimizer.UtilityEquipAction(planned.slot, planned.itemCode, newQty, "inventory"))
        }
        if (reequipActions.isNotEmpty()) {
            char = helper.retrieveAndEquipUtilities(characterName, reequipActions)
        }

        // Navigate to boss tile
        val monsterMap = bossTile(char, task)
            ?: return if (task.raidCode != null) helper.locationMissing("raid", task.raidCode)
            else helper.locationMissing("monster", task.monsterCode)

        if (!helper.isAt(char, monsterMap.x, monsterMap.y) || char.layer != monsterMap.layer) {
            onStatus("Moving to ${task.monsterName}...")
            raidTrace(task, onStatus) { "navigating to raid tile (${monsterMap.x},${monsterMap.y},${monsterMap.layer})" }
            char = helper.navigateWithTeleport(characterName, char, monsterMap)
            raidTrace(task, onStatus) { "arrived at (${char.x},${char.y},${char.layer})" }
        }

        // Raid teams travel and provision ahead of the UTC opening, but must not engage
        // the rendezvous/fight action before the raid phase starts. This gate must live
        // AFTER navigation so early dispatch genuinely stages the team at the raid tile.
        if (task.raidCode != null && task.scheduledStartAtMillis != null &&
            Clock.System.now().toEpochMilliseconds() < task.scheduledStartAtMillis) {
            val remainingSec = (task.scheduledStartAtMillis - Clock.System.now().toEpochMilliseconds()) / 1000
            onStatus("Raid ${task.monsterName} is staged; waiting for scheduled start (${remainingSec}s)...")
            return StepResult.Waiting
        }

        if (task.isInitiator) {
            // ── Initiator path ──────────────────────────────────────────────────
            if (task.participantNames.isNotEmpty()) {
                val notReady = participantsNotReady(task, monsterMap)
                if (notReady.isNotEmpty()) {
                    onStatus("Waiting for participants: ${notReady.joinToString(", ")}")
                    raidTrace(task, onStatus) { "participants not ready: ${notReady.joinToString(", ")}" }
                    return StepResult.Waiting
                }
            }

            onStatus("Fighting ${task.monsterName} (boss)... (HP: ${char.hp}/${char.maxHp})")
            raidTrace(task, onStatus) { "calling fight(initiator=$characterName, participants=${task.participantNames})" }
            return try {
                val result = helper.fight(characterName, participants = task.participantNames)
                val fight = result.fight
                val charResult = fight.characters.find { it.characterName == characterName }
                val updatedChar = result.characters.find { it.name == characterName }
                raidTrace(task, onStatus) {
                    "fight returned result=${fight.result} turns=${fight.turns} " +
                        result.characters.joinToString { "${it.name} hp=${it.hp}/${it.maxHp}" }
                }

                if (fight.result == "win") {
                    val drops = charResult?.drops?.joinToString(", ") { "${it.quantity}x ${it.code}" } ?: ""
                    // The initiator sees everyone's drops; record them for each member's food sizing.
                    for (c in fight.characters) {
                        fightRates.recordFight(c.characterName, task.monsterCode, c.drops.sumOf { it.quantity })
                    }
                    val xp = charResult?.xp ?: 0
                    val gold = charResult?.gold ?: 0
                    onStatus("Won! +${xp} XP, +${gold} gold${if (drops.isNotEmpty()) ", drops: $drops" else ""}")
                    StepResult.FightWon(xp, gold, updatedChar)
                } else {
                    onStatus("Lost boss fight against ${task.monsterName}")
                    StepResult.FightLost("Lost to ${task.monsterName}")
                }
            } catch (e: com.artifactsmmo.client.ArtifactsApiException) {
                raidTrace(task, onStatus) { "fight call failed: code=${e.errorCode} message=${e.message}" }
                // 567 means the raid phase is not active yet (or has just ended). The
                // scheduler owns final cleanup; wait so it can receive raid_ended or its
                // 60-second fallback poll can restore the interrupted tasks.
                if (e.errorCode == 486 || (task.raidCode != null && e.errorCode == 567)) {
                    StepResult.Waiting
                } else throw e
            }
        } else {
            // ── Participant path ─────────────────────────────────────────────────
            // On the tile and healthy: stay idle so the initiator finds us ready.
            onStatus("On site for ${task.monsterName}, waiting for ${task.initiatorName ?: "initiator"} to start the fight...")
            return StepResult.Waiting
        }
    }

    /**
     * Participants that cannot join a fight right now, with the reason. Uses fresh API
     * lookups so it reflects the real game state (the fight call fails with 486 if anyone
     * is off the tile).
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun participantsNotReady(task: TaskType.BossFight, tile: com.artifactsmmo.client.models.MapInfo): List<String> =
        task.participantNames.mapNotNull { name ->
            val p = try {
                helper.refreshCharacter(name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return@mapNotNull "$name (lookup failed: ${e.message})"
            }
            when {
                !helper.isAt(p, tile.x, tile.y) || p.layer != tile.layer -> "$name (not on tile)"
                !CharacterUtils.hasEnoughHP(p, 0.75) -> "$name (HP ${p.hp}/${p.maxHp})"
                p.cooldownExpiration > Clock.System.now() -> "$name (on cooldown)"
                else -> null
            }
        }

    /**
     * Full resupply trip for a boss fight loop. Called when [StepResult.NeedsRestock]
     * is returned by [executeBossStep].
     *
     * Single bank trip that:
     *  1. Deposits all loot (keeps reserve potions, food, and dungeon keys)
     *  2. Refills reserve potions to their target quantities
     *  3. Re-equips utility slots to 100
     *  4. Withdraws transition costs + spare keys for re-entry
     *  5. Withdraws food: the learned load ([FoodPlanner]) once fights were observed, else
     *     the planned [CoopOptimizer.FOOD_BUFFER]
     *  6. Heals (food, then rest) if HP is still below 75%
     *  7. Returns; the next boss step navigates back to the tile (consuming keys at the transition)
     */
    suspend fun restockForBossFight(
        characterName: String,
        task: TaskType.BossFight,
        onStatus: (String) -> Unit
    ): Boolean {
        var char = helper.refreshCharacter(characterName)

        // Navigate to bank (exits dungeon if character is still inside; uses a held
        // return teleport potion when it saves significant time)
        onStatus("Restocking — heading to bank...")
        char = try {
            helper.navigateToBank(characterName, char)
        } catch (e: IllegalStateException) {
            onStatus("No bank found — cannot restock")
            return false
        }

        // 1. Deposit all loot — keep reserve potions, planned utility potions, food, keys and
        //    the tool kit (banking tools here just makes the tool-kit sync fetch them back)
        val keepCodes = task.reservePotions.keys +
            task.utilityActions.filter { it.quantity > 0 }.map { it.itemCode } +
            setOfNotNull(task.foodCode) +
            task.transitionCosts.keys +
            task.spareKeys.keys +
            TeleportAdvisor.RETURN_POTION_PREFERENCE
        val lootToDeposit = char.inventory
            .filter { it.quantity > 0 && it.code !in keepCodes && !helper.isTool(it.code) }
            .map { com.artifactsmmo.client.models.SimpleItem(it.code, it.quantity) }
        if (lootToDeposit.isNotEmpty()) {
            onStatus("Depositing ${lootToDeposit.sumOf { it.quantity }} loot items...")
            helper.bankDepositItems(characterName, lootToDeposit)
            char = helper.refreshCharacter(characterName)
        }

        // 2. Refill reserve potions to target quantities
        if (task.reservePotions.isNotEmpty()) {
            onStatus("Restocking reserve potions...")
            helper.withdrawReservePotions(characterName, task.reservePotions)
            char = helper.refreshCharacter(characterName)
        }

        // 3. Restore utilities from the TASK PLAN, including slots that are completely
        // empty or currently contain the wrong potion. The old implementation only looked
        // at currently equipped codes, so an empty slot could never recover.
        val utilityRestoreActions = helper.alignUtilitySlots(char, task.utilityActions).map { planned ->
            planned.copy(
                quantity = CoopOptimizer.UTILITY_MAX_QUANTITY,
                source = if (helper.getItemQuantity(char, planned.itemCode) > 0) "inventory" else "bank"
            )
        }.filter { planned ->
            helper.getEquippedInSlot(char, planned.slot) != planned.itemCode ||
                helper.getEquippedUtilityQuantity(char, planned.slot) < CoopOptimizer.UTILITY_MAX_QUANTITY
        }
        if (utilityRestoreActions.isNotEmpty()) {
            onStatus("Restoring ${utilityRestoreActions.size} planned utility slot(s)...")
            char = helper.retrieveAndEquipUtilities(characterName, utilityRestoreActions)
        }

        // Validate provisioning before continuing. Utilities are best-effort: if a planned
        // potion is unavailable after the bank trip, log it and continue with the loadout
        // that was successfully equipped. The restock predicate deliberately does not loop
        // for a plan that has no equipped utility remaining.
        char = helper.refreshCharacter(characterName)
        val missingUtilities = helper.alignUtilitySlots(char, task.utilityActions).filter { planned ->
            helper.getEquippedInSlot(char, planned.slot) != planned.itemCode ||
                helper.getEquippedUtilityQuantity(char, planned.slot) <= 0
        }
        if (missingUtilities.isNotEmpty()) {
            val expected = missingUtilities.joinToString { "${it.slot}=${it.itemCode}" }
            onStatus("Utility potion unavailable after restock: $expected — continuing without it")
        }

        // 4. Transition keys (entry cost + spare).
        //    Gold costs are NOT stocked from bank — gold is on the character and deducted
        //    automatically by the server at transition time. Only item costs are restocked.
        val allKeys = (task.transitionCosts.entries + task.spareKeys.entries)
            .filter { it.key != "gold" }   // skip gold — not a bank-withdrawable item
            .groupBy({ it.key }, { it.value })
            .mapValues { (_, values) -> values.sum() }
        if (allKeys.isNotEmpty()) {
            val keyWithdrawals = mutableListOf<com.artifactsmmo.client.models.SimpleItem>()
            for ((code, needed) in allKeys) {
                val inInv = helper.getItemQuantity(char, code)
                val deficit = needed - inInv
                if (deficit > 0) {
                    val bankQty = helper.getBankItemQuantity(code)
                    val toWithdraw = deficit.coerceAtMost(bankQty)
                    if (toWithdraw > 0) keyWithdrawals.add(com.artifactsmmo.client.models.SimpleItem(code, toWithdraw))
                }
            }
            if (keyWithdrawals.isNotEmpty()) {
                onStatus("Restocking dungeon keys (${keyWithdrawals.joinToString { "${it.quantity}x ${it.code}" }})...")
                helper.bankWithdrawItems(characterName, keyWithdrawals)
            }
        }

        // 5. Food: the learned load (food and loot room run out together), else the planned buffer.
        if (task.foodCode != null && task.foodQuantity > 0) {
            char = helper.refreshCharacter(characterName)
            val currentFood = helper.getItemQuantity(char, task.foodCode)
            val otherUnits = char.inventory.filter { it.code != task.foodCode }.sumOf { it.quantity }
            // Same 10% slack as regular fights, so a stray item doesn't trip the full check at once.
            val learned = FoodPlanner.target(
                usableUnits(char) - otherUnits, fightRates.get(characterName, task.monsterCode), helper.foodConfig,
            )
            val wanted = learned ?: task.foodQuantity
            val toWithdraw = (wanted - currentFood)
                .coerceAtMost(helper.getBankItemQuantity(task.foodCode))
                .coerceAtMost(char.inventoryMaxItems - char.inventory.sumOf { it.quantity })
            if (toWithdraw > 0) {
                onStatus("Restocking food (${toWithdraw}x ${task.foodCode}${learned?.let { ", target $it" } ?: ""})...")
                helper.bankWithdrawItems(characterName, listOf(com.artifactsmmo.client.models.SimpleItem(task.foodCode, toWithdraw)))
            } else if (learned != null && currentFood > learned) {
                // Over-stocked (older loads or a smaller learned target): return the excess for loot room.
                val excess = currentFood - learned
                onStatus("Banking ${excess}x surplus ${task.foodCode} (target $learned)...")
                helper.bankDepositItems(characterName, listOf(com.artifactsmmo.client.models.SimpleItem(task.foodCode, excess)))
            }
        }

        // 6. Heal before returning. A restock triggered by low HP must not hand the character
        // back to the encounter still wounded, or the next step would trigger it again.
        char = helper.refreshCharacter(characterName)
        if (!CharacterUtils.hasEnoughHP(char, 0.75)) {
            val bestFood = helper.findBestFoodInInventory(char)
            if (bestFood != null) {
                val (foodCode, healAmount, available) = bestFood
                val qty = minOf(available, maxOf(1, (char.maxHp - char.hp) / healAmount))
                onStatus("Eating ${qty}x $foodCode before returning (HP: ${char.hp}/${char.maxHp})...")
                char = helper.useItem(characterName, foodCode, qty).character
                fightRates.recordFoodEaten(characterName, task.monsterCode, qty)
            }
            if (!CharacterUtils.hasEnoughHP(char, 0.75)) {
                onStatus("Resting before returning (HP: ${char.hp}/${char.maxHp})...")
                char = helper.rest(characterName)
            }
        }
        raidTrace(task, onStatus) {
            "restock done hp=${char.hp}/${char.maxHp} inv=${char.inventory.sumOf { it.quantity }}/${char.inventoryMaxItems} " +
                "food=${task.foodCode?.let { "$it x${helper.getItemQuantity(char, it)}" } ?: "none"}"
        }

        // 7. Don't walk back here: the next boss step navigates to the tile. Returning control
        // to the worker now lets higher-priority work (e.g. a raid) preempt between the bank
        // trip and the long walk back.
        onStatus("Restock complete — returning to ${task.monsterName}...")
        return true
    }

    /**
     * Where the boss is fought: the stored event tile for event-spawned bosses (the map cache
     * doesn't know event overlays), the raid tile for raids, else the nearest monster tile.
     */
    private suspend fun bossTile(char: com.artifactsmmo.client.models.Character, task: TaskType.BossFight): com.artifactsmmo.client.models.MapInfo? {
        if (task.eventMapX != null && task.eventMapY != null) {
            return com.artifactsmmo.client.models.MapInfo(
                mapId = 0, name = "", skin = "",
                x = task.eventMapX, y = task.eventMapY, layer = task.eventMapLayer ?: "overworld",
                access = com.artifactsmmo.client.models.MapAccess(type = "standard"),
                interactions = com.artifactsmmo.client.models.MapInteraction()
            )
        }
        return if (task.raidCode != null) helper.findNearest(char, "raid", task.raidCode)
        else helper.findNearest(char, "monster", task.monsterCode)
    }

    /** Verbose diagnostics for scheduled raids only (normal boss loops stay quiet). */
    private inline fun raidTrace(task: TaskType.BossFight, onStatus: (String) -> Unit, message: () -> String) {
        if (task.raidCode != null) onStatus("[raid ${task.raidCode}] ${message()}")
    }
}
