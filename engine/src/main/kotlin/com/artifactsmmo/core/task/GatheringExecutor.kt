package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsApiException
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.SimpleItem

/**
 * Executes gathering task loops (mining, woodcutting, fishing, alchemy).
 *
 * Loop: ensure tool equipped -> check for tool upgrade -> move to resource -> gather ->
 *       when inventory full -> handle based on task config -> return to resource
 *
 * Three modes:
 *  - Raw deposit: gather and bank (default)
 *  - Specific crafted item (targetItemCode set): gather ingredients, craft target, bank
 *  - Cook before deposit (fishing only): gather fish, cook, bank
 */
class GatheringExecutor(private val helper: ActionHelper) {

    /** Track last upgrade check time per character (epoch millis). */
    private val lastUpgradeCheck = mutableMapOf<String, Long>()

    /** How often to check for tool upgrades (10 minutes). */
    private val upgradeCheckIntervalMs = 10 * 60 * 1000L

    /**
     * Execute a single iteration of the gathering loop.
     *
     * [previousChar] may be supplied by the caller when it already holds a fresh
     * [Character] from the previous iteration's action response (e.g. the gather
     * cooldown response). When provided the leading GET /characters/{name} fetch is
     * skipped entirely, saving one data endpoint call per tick.
     *
     * Returns a result describing what happened.
     */
    suspend fun executeStep(
        characterName: String,
        task: TaskType.Gather,
        onStatus: (String) -> Unit,
        previousChar: com.artifactsmmo.client.models.Character? = null
    ): StepResult {
        // Use the character threaded from the previous tick's action response when available;
        // only fetch from the API on the very first tick or after an error recovery.
        var char = previousChar ?: helper.refreshCharacter(characterName)

        // Check if inventory is full: delete discarded items in place first; bank only if still crowded
        if (helper.isInventoryFull(char)) {
            char = helper.discardFromInventory(
                characterName, char,
                DropDiscard.codes(helper.discardConfig, gathering = true, taskKeep = task.keepItems + listOfNotNull(task.targetItemCode)),
                onStatus,
            )
            if (helper.isInventoryFull(char, DropDiscard.RESUME_BELOW)) {
                onStatus("Inventory full, handling...")
                return handleFullInventory(characterName, task, onStatus)
            }
        }

        // Ensure best tool is equipped — pass the character we already have to avoid
        // the redundant refreshCharacter() inside ensureToolEquipped.
        char = helper.ensureToolEquipped(characterName, task.skill, existingChar = char)

        // Check for tool upgrade from bank materials periodically.
        // lastUpgradeCheck is initialised to System.currentTimeMillis() on first use
        // so the check does NOT fire immediately on the very first tick.
        val now = System.currentTimeMillis()
        val lastCheck = lastUpgradeCheck.getOrPut(characterName) { now }
        if (now - lastCheck >= upgradeCheckIntervalMs) {
            lastUpgradeCheck[characterName] = now
            char = tryUpgradeTool(characterName, char, task.skill, onStatus)
        }

        // For specific crafted items, we need to gather from the right resource.
        // The resourceCode in the task may be a raw ingredient code rather than a resource code.
        // We need to find the resource that drops the needed ingredients.
        val (resourceCode, resourceName) = if (task.targetItemCode != null) {
            val resolved = findNextResourceToGather(char, task, onStatus)
            (resolved?.first ?: task.resourceCode) to (resolved?.second ?: task.resourceName)
        } else {
            task.resourceCode to task.resourceName
        }

        // Find resource location and move there (handles underground/interior transitions)
        val resourceMap = helper.findNearest(char, "resource", resourceCode)
            ?: return StepResult.Error("No $resourceCode locations found on map")

        if (!helper.isAt(char, resourceMap.x, resourceMap.y) || char.layer != resourceMap.layer) {
            onStatus("Moving to $resourceName...")
            char = helper.navigateWithTeleport(characterName, char, resourceMap)
        }

        // Gather
        val totalItems = char.inventory.sumOf { it.quantity }
        val targetLabel = if (task.targetItemName != null) " for ${task.targetItemName}" else ""
        onStatus("Gathering $resourceName$targetLabel... (Inv: $totalItems/${char.inventoryMaxItems})")

        return try {
            val result = helper.gather(characterName)
            val drops = result.details.items.joinToString(", ") { "${it.quantity}x ${it.code}" }
            onStatus("Gathered: $drops (+${result.details.xp} XP)")
            // Thread the character from the action response to the next tick so the caller
            // can pass it as previousChar and skip the redundant refreshCharacter() call.
            StepResult.Gathered(result.details.xp, result.details.items.map { it.code to it.quantity }, result.character)
        } catch (e: ArtifactsApiException) {
            if (e.errorCode == 486) {
                // Still in cooldown, just wait
                StepResult.Waiting
            } else throw e
        }
    }

    /**
     * Run once when a gather task starts.
     * For specific crafted item tasks: checks the bank for leftover raw materials
     * that can be crafted into the target item, withdraws them, crafts, and deposits.
     * For cook-before-deposit tasks: checks bank for leftover raw fish, cooks, deposits.
     */
    suspend fun prepareGatherTask(
        characterName: String,
        task: TaskType.Gather,
        onStatus: (String) -> Unit
    ) {
        if (task.targetItemCode != null) {
            prepareTargetItemTask(characterName, task, onStatus)
        } else if (task.cookBeforeDeposit) {
            prepareCookTask(characterName, onStatus)
        }
        // Raw deposit mode: nothing to prepare
    }

    /**
     * Prepare a specific crafted item task: check bank for leftover ingredients,
     * withdraw, craft, and deposit.
     */
    private suspend fun prepareTargetItemTask(
        characterName: String,
        task: TaskType.Gather,
        onStatus: (String) -> Unit
    ) {
        val targetItem = try {
            helper.getItem(task.targetItemCode!!)
        } catch (_: Exception) { return }

        val craft = targetItem.craft ?: return
        val workshopSkill = craft.skill ?: return

        // Check if bank has all ingredients for at least one craft
        val maxCraftable = craft.items.minOfOrNull { ingredient ->
            helper.getBankItemQuantity(ingredient.code) / ingredient.quantity
        } ?: 0

        if (maxCraftable <= 0) return

        val char = helper.refreshCharacter(characterName)
        val currentItems = char.inventory.sumOf { it.quantity }
        val withdrawList = craft.items.map { SimpleItem(it.code, it.quantity * maxCraftable) }
        val withdrawTotal = withdrawList.sumOf { it.quantity }

        if (currentItems + withdrawTotal > char.inventoryMaxItems) {
            onStatus("Not enough inventory space to process bank leftovers for ${targetItem.name}, skipping")
            return
        }

        onStatus("Withdrawing $withdrawTotal raw materials from bank for ${targetItem.name}...")
        helper.bankWithdrawItems(characterName, withdrawList)

        val workshop = helper.findNearestWorkshop(helper.refreshCharacter(characterName), workshopSkill)
        if (workshop == null) {
            helper.bankDepositItems(characterName, withdrawList)
            return
        }

        onStatus("Crafting ${maxCraftable}x ${targetItem.name} from bank leftovers...")
        helper.navigateWithTeleport(characterName, helper.refreshCharacter(characterName), workshop)
        helper.craft(characterName, targetItem.code, maxCraftable)

        // Deposit crafted items
        val updatedChar = helper.refreshCharacter(characterName)
        val toDeposit = updatedChar.inventory
            .filter { slot -> slot.quantity > 0 }
            .mapNotNull { slot ->
                val type = helper.getItemType(slot.code)
                if (type == "resource" || type == "consumable") SimpleItem(slot.code, slot.quantity) else null
            }

        if (toDeposit.isNotEmpty()) {
            onStatus("Depositing crafted ${targetItem.name}...")
            helper.bankDepositItems(characterName, toDeposit)
        }
    }

    /**
     * Prepare a cook-before-deposit task: check bank for leftover raw fish,
     * cook simple recipes, and deposit.
     */
    private suspend fun prepareCookTask(
        characterName: String,
        onStatus: (String) -> Unit
    ) {
        val char = helper.refreshCharacter(characterName)
        val cookable = helper.findCraftableRefinements(char, "fishing")
            .filter { (item, _) -> item.craft?.items?.size == 1 } // Simple single-ingredient recipes only

        if (cookable.isEmpty()) return

        // Collect the ingredient codes the character actually fishes so we only
        // pull those specific raw items from the bank — not every cooking recipe
        // the character has the level for (e.g. milk buckets, mushrooms, etc.).
        val fishIngredientCodes = cookable.flatMap { (item, _) ->
            item.craft?.items?.map { it.code } ?: emptyList()
        }.toSet()

        // Check bank for leftover raw fish of the same types only
        val bankCookable = helper.findCraftableRefinementsFromBank(char, "fishing")
            .filter { (item, _, _) -> item.craft?.items?.size == 1 }
            .filter { (item, _, _) ->
                item.craft?.items?.all { it.code in fishIngredientCodes } == true
            }

        if (bankCookable.isEmpty()) return

        for ((item, maxQty, withdrawList) in bankCookable) {
            val charNow = helper.refreshCharacter(characterName)
            val withdrawTotal = withdrawList.sumOf { it.quantity }

            if (charNow.inventory.sumOf { it.quantity } + withdrawTotal > charNow.inventoryMaxItems) {
                onStatus("Not enough inventory space to cook bank leftovers for ${item.name}, skipping")
                continue
            }

            onStatus("Withdrawing $withdrawTotal raw fish from bank for ${item.name}...")
            helper.bankWithdrawItems(characterName, withdrawList)
            helper.ensureCraftingToolEquipped(characterName, "cooking", helper.refreshCharacter(characterName), allowBank = true)

            val workshop = helper.findNearestWorkshop(helper.refreshCharacter(characterName), "cooking")
            if (workshop == null) {
                helper.bankDepositItems(characterName, withdrawList)
                continue
            }

            onStatus("Cooking ${maxQty}x ${item.name} from bank leftovers...")
            val atWorkshop = helper.navigateWithTeleport(characterName, helper.refreshCharacter(characterName), workshop)
            helper.craftWithBestTool(characterName, "cooking", item.code, maxQty, atWorkshop)

            val updatedChar = helper.refreshCharacter(characterName)
            val toDeposit = updatedChar.inventory
                .filter { slot -> slot.quantity > 0 }
                .mapNotNull { slot ->
                    val type = helper.getItemType(slot.code)
                    if (type == "resource" || type == "consumable") SimpleItem(slot.code, slot.quantity) else null
                }

            if (toDeposit.isNotEmpty()) {
                onStatus("Depositing cooked ${item.name}...")
                helper.bankDepositItems(characterName, toDeposit)
            }
        }
    }

    /**
     * For specific crafted item tasks with multiple ingredients, determine which
     * resource to gather next based on what's needed vs what's in inventory.
     *
     * Strategy: calculate how many crafts fit in the remaining inventory space,
     * then determine the target quantity for each ingredient. Gather each ingredient
     * to its target before switching to the next — avoids constant back-and-forth.
     *
     * Returns (resourceCode, resourceName) to gather from, or null to use the default.
     */
    private suspend fun findNextResourceToGather(
        char: Character,
        task: TaskType.Gather,
        onStatus: (String) -> Unit
    ): Pair<String, String>? {
        val targetItem = try {
            helper.getItem(task.targetItemCode!!)
        } catch (_: Exception) { return null }

        val craft = targetItem.craft ?: return null
        if (craft.items.size <= 1) return null // Single ingredient, use default resourceCode

        // Use findTaskItemSource to resolve all ingredients to their resource nodes
        val source = try {
            helper.findTaskItemSource(task.targetItemCode!!)
        } catch (_: Exception) { return null }

        if (source == null || source.allIngredients.size <= 1) return null

        // Calculate how many crafts we can fit in the inventory.
        // Total ingredients per craft = sum of all rawPerCraft values.
        val totalPerCraft = source.allIngredients.sumOf { it.rawPerCraft }
        val currentItems = char.inventory.sumOf { it.quantity }
        val freeSlots = char.inventoryMaxItems - currentItems
        // Include what we already have toward the batch
        val alreadyHave = source.allIngredients.sumOf { ingredient ->
            helper.getItemQuantity(char, ingredient.rawItemCode)
        }
        val totalCapacity = freeSlots + alreadyHave
        val batchCrafts = maxOf(1, totalCapacity / totalPerCraft)

        // Determine target quantity for each ingredient in this batch
        // Then find the first ingredient that hasn't reached its target yet
        for (ingredient in source.allIngredients) {
            val target = ingredient.rawPerCraft * batchCrafts
            val have = helper.getItemQuantity(char, ingredient.rawItemCode)
            if (have < target) {
                return ingredient.resourceCode to ingredient.resourceName
            }
        }

        // All ingredients at target — shouldn't happen (inventory would be full),
        // but fall back to the ingredient with the lowest ratio
        var mostNeededResource: Pair<String, String>? = null
        var lowestRatio = Double.MAX_VALUE
        for (ingredient in source.allIngredients) {
            val have = helper.getItemQuantity(char, ingredient.rawItemCode)
            val ratio = have.toDouble() / ingredient.rawPerCraft
            if (ratio < lowestRatio) {
                lowestRatio = ratio
                mostNeededResource = ingredient.resourceCode to ingredient.resourceName
            }
        }
        return mostNeededResource
    }

    /**
     * Check if a better ready-made tool is available in the bank.
     * Craftable tool upgrades are intentionally not checked here — tool crafting
     * is handled by the dedicated crafter character, not by gathering characters.
     */
    /**
     * Task-start tool check: equip the best tool for [skill] from inventory, or withdraw a
     * better one from the bank. Runs on every claim (incl. resumes) so a character never
     * starts gathering with a combat weapon while a usable tool sits in the bank; the
     * periodic check in [executeStep] then catches tools that appear later.
     */
    suspend fun ensureBestTool(characterName: String, skill: String, onStatus: (String) -> Unit): Character {
        lastUpgradeCheck[characterName] = System.currentTimeMillis()
        val char = helper.ensureToolEquipped(characterName, skill)
        return tryUpgradeTool(characterName, char, skill, onStatus)
    }

    private suspend fun tryUpgradeTool(
        characterName: String,
        currentChar: Character,
        skill: String,
        onStatus: (String) -> Unit
    ): Character {
        val readyMade = try {
            helper.findReadyMadeToolInBank(currentChar, skill)
        } catch (_: Exception) { null }

        if (readyMade != null) {
            onStatus("Found ${readyMade.tool.name} in bank! Withdrawing...")
            helper.bankWithdrawItems(characterName, listOf(SimpleItem(readyMade.tool.code, 1)))

            // Equipping over the current weapon unequips it automatically (one action).
            val oldTool = helper.refreshCharacter(characterName).weaponSlot
            var char = helper.equip(characterName, readyMade.tool.code, "weapon")
            // Bank the replaced item only if it's a gathering tool — never combat weapons.
            if (oldTool.isNotEmpty() && runCatching { helper.getItem(oldTool) }.getOrNull()?.subtype == "tool") {
                helper.bankDepositItems(characterName, listOf(SimpleItem(oldTool, 1)))
                char = helper.refreshCharacter(characterName)
            }
            onStatus("Equipped ${readyMade.tool.name}!")
            return char
        }

        return currentChar
    }

    /**
     * Handle a full inventory based on the task configuration.
     */
    private suspend fun handleFullInventory(
        characterName: String,
        task: TaskType.Gather,
        onStatus: (String) -> Unit
    ): StepResult {
        return when {
            // Specific crafted item: craft the target item, then bank
            task.targetItemCode != null -> handleCraftTargetItem(characterName, task, onStatus)
            // Fishing with cook: cook simple fish recipes, then bank
            task.cookBeforeDeposit -> handleCookThenBank(characterName, onStatus)
            // Default: just bank everything
            else -> handleBankOnly(characterName, onStatus)
        }
    }

    /**
     * Bank only: deposit all resources, consumables, and currency.
     */
    private suspend fun handleBankOnly(
        characterName: String,
        onStatus: (String) -> Unit
    ): StepResult {
        onStatus("Banking items...")
        val char = helper.refreshCharacter(characterName)
        val safeTypes = setOf("resource", "currency")
        val itemsToDeposit = mutableListOf<SimpleItem>()
        for (slot in char.inventory) {
            if (slot.quantity <= 0) continue
            val type = helper.getItemType(slot.code)
            if (type in safeTypes) {
                itemsToDeposit.add(SimpleItem(slot.code, slot.quantity))
            }
        }
        if (itemsToDeposit.isNotEmpty()) {
            helper.bankDepositItems(characterName, itemsToDeposit)
        }
        return StepResult.Banked
    }

    /**
     * Craft a specific target item from inventory ingredients, then bank everything.
     */
    private suspend fun handleCraftTargetItem(
        characterName: String,
        task: TaskType.Gather,
        onStatus: (String) -> Unit
    ): StepResult {
        val targetItem = try {
            helper.getItem(task.targetItemCode!!)
        } catch (_: Exception) {
            // Can't look up target item, just bank
            return handleBankOnly(characterName, onStatus)
        }

        val craft = targetItem.craft
        val workshopSkill = craft?.skill
        if (craft == null || workshopSkill == null) {
            return handleBankOnly(characterName, onStatus)
        }

        val char = helper.refreshCharacter(characterName)

        // Calculate how many we can craft from current inventory
        val maxCraftable = craft.items.minOfOrNull { ingredient ->
            helper.getItemQuantity(char, ingredient.code) / ingredient.quantity
        } ?: 0

        var totalCrafted = 0

        // Collect raw ingredient codes so we can keep leftovers
        val rawIngredientCodes = craft.items.map { it.code }.toSet()

        if (maxCraftable > 0) {
            val workshop = helper.findNearestWorkshop(char, workshopSkill)
            if (workshop != null) {
                onStatus("Moving to $workshopSkill workshop to craft ${targetItem.name}...")
                helper.navigateWithTeleport(characterName, char, workshop)

                // Re-check after moving
                val updatedChar = helper.ensureCraftingToolEquipped(
                    characterName, workshopSkill, helper.refreshCharacter(characterName), allowBank = false)
                val actualCraftable = craft.items.minOfOrNull { ingredient ->
                    helper.getItemQuantity(updatedChar, ingredient.code) / ingredient.quantity
                } ?: 0

                if (actualCraftable > 0) {
                    onStatus("Crafting ${actualCraftable}x ${targetItem.name}...")
                    helper.craftWithBestTool(characterName, workshopSkill, targetItem.code, actualCraftable, updatedChar)
                    totalCrafted = actualCraftable
                }
            }
        }

        // Bank everything EXCEPT leftover raw ingredients (keep them for next cycle)
        val updatedChar = helper.refreshCharacter(characterName)
        val safeTypes = setOf("resource", "consumable", "currency")
        val itemsToDeposit = mutableListOf<SimpleItem>()
        for (slot in updatedChar.inventory) {
            if (slot.quantity <= 0) continue
            if (slot.code in rawIngredientCodes) continue // Keep leftovers
            val type = helper.getItemType(slot.code)
            if (type in safeTypes) {
                itemsToDeposit.add(SimpleItem(slot.code, slot.quantity))
            }
        }

        if (itemsToDeposit.isNotEmpty()) {
            onStatus("Banking items (keeping leftover raw materials)...")
            helper.bankDepositItems(characterName, itemsToDeposit)
        } else {
            onStatus("Nothing to bank, keeping leftovers")
        }

        return if (totalCrafted > 0) StepResult.CraftedAndBanked(totalCrafted) else StepResult.Banked
    }

    /**
     * Cook simple fish recipes (single-ingredient only), then bank everything.
     */
    private suspend fun handleCookThenBank(
        characterName: String,
        onStatus: (String) -> Unit
    ): StepResult {
        val char = helper.refreshCharacter(characterName)

        // Find simple cookable items (single ingredient) from inventory
        val cookable = helper.findCraftableRefinements(char, "fishing")
            .filter { (item, _) -> item.craft?.items?.size == 1 }

        var totalCrafted = 0

        if (cookable.isNotEmpty()) {
            val workshop = helper.findNearestWorkshop(char, "cooking")
            if (workshop != null) {
                onStatus("Moving to cooking workshop...")
                helper.navigateWithTeleport(characterName, char, workshop)

                // Re-check after moving
                val updatedChar = helper.ensureCraftingToolEquipped(
                    characterName, "cooking", helper.refreshCharacter(characterName), allowBank = false)
                val updatedCookable = helper.findCraftableRefinements(updatedChar, "fishing")
                    .filter { (item, _) -> item.craft?.items?.size == 1 }

                for ((item, maxQty) in updatedCookable) {
                    onStatus("Cooking ${maxQty}x ${item.name}...")
                    helper.craftWithBestTool(characterName, "cooking", item.code, maxQty, helper.refreshCharacter(characterName))
                    totalCrafted += maxQty
                }
            }
        }

        // Bank everything
        val updatedChar = helper.refreshCharacter(characterName)
        val safeTypes = setOf("resource", "consumable", "currency")
        val itemsToDeposit = mutableListOf<SimpleItem>()
        for (slot in updatedChar.inventory) {
            if (slot.quantity <= 0) continue
            val type = helper.getItemType(slot.code)
            if (type in safeTypes) {
                itemsToDeposit.add(SimpleItem(slot.code, slot.quantity))
            }
        }

        if (itemsToDeposit.isNotEmpty()) {
            onStatus("Banking items...")
            helper.bankDepositItems(characterName, itemsToDeposit)
        }

        return if (totalCrafted > 0) StepResult.CraftedAndBanked(totalCrafted) else StepResult.Banked
    }
}

sealed class StepResult {
    data class Gathered(
        val xp: Int,
        val items: List<Pair<String, Int>>,
        /** Character state returned by the gather action — used to thread to next tick. */
        val character: com.artifactsmmo.client.models.Character? = null
    ) : StepResult()
    data object Banked : StepResult()
    data class CraftedAndBanked(val craftCount: Int) : StepResult()
    data class FightWon(
        val xp: Int,
        val gold: Int,
        /** Character state returned by the fight action — used to thread to next tick. */
        val character: com.artifactsmmo.client.models.Character? = null
    ) : StepResult()
    data class FightLost(val message: String) : StepResult()
    data object Rested : StepResult()
    data object Waiting : StepResult()
    data class Error(val message: String) : StepResult()
    /** Crafting task: successfully crafted (and optionally recycled) items. */
    data class Crafted(
        val count: Int,
        val recycled: Int = 0,
        /** Character state after crafting — used to thread to next tick. */
        val character: com.artifactsmmo.client.models.Character? = null
    ) : StepResult()
    /** Crafting task: ran out of materials in bank + inventory. */
    data object OutOfMaterials : StepResult()
    /** Crafting task (specific mode): target quantity has been reached. */
    data object CraftTaskComplete : StepResult()
    /** Task master: a task was completed and rewards collected. */
    data object TaskMasterTaskCompleted : StepResult()
    /** Task master: current task was cancelled (can't fulfill), will accept new one. */
    data object TaskMasterTaskCancelled : StepResult()
    /** Quick task (BankWithdraw/BankRecycle/InventoryDeposit/InventoryRecycle): task is done, revert to previous. */
    data object QuickTaskComplete : StepResult()
    /** Task master (monsters): no viable task found and no tasks_coins remain to keep cancelling. */
    data object TaskMasterNoViableTask : StepResult()
    /**
     * Fight loop: died [deaths] consecutive times against [monsterName] — the runner should stop
     * (for a plain Fight task) or cancel the current task and try a new one (for TaskMaster).
     */
    data class TooManyDeaths(val monsterName: String, val deaths: Int) : StepResult()
    /** Event task: the spawning event has expired. Runner should revert to previous task. */
    data object EventExpired : StepResult()
    /**
     * Boss fight loop: the character needs a full resupply (food exhausted, potions depleted,
     * or inventory full of loot). Runner will execute a bank restock trip then resume the loop.
     */
    data object NeedsRestock : StepResult()
    /** The task can't be done at all (e.g. invalid target) — stop instead of retrying. */
    data class Failed(val reason: String) : StepResult()
}
