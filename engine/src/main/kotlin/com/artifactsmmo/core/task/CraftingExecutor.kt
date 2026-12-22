package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.SimpleItem

/**
 * Executes crafting task loops (weaponcrafting, gearcrafting, jewelrycrafting, misc).
 *
 * Two modes:
 * - RECYCLE: withdraw from bank and craft the user-chosen quantity, recycle all of them
 *   immediately at the workshop, then use the recovered materials to craft again — repeat
 *   entirely from inventory with no further bank trips until no materials remain.
 * - BANK: craft a target quantity of items and deposit them to the bank.
 *   Loops until target reached or out of materials.
 *
 * Both modes:
 * - Batch crafting based on inventory capacity
 * - Check inventory first, then withdraw deficit from bank
 * - Return OutOfMaterials when no more ingredients available
 */
class CraftingExecutor(private val helper: ActionHelper) {

    /**
     * Inventory capacity units kept free when sizing a batch to withdraw, on top of the
     * ingredients themselves. Reaching the workshop after withdrawing may require a bank-trip
     * pickup along the way (a teleport potion, a gold/key gate) — with the inventory packed
     * completely full by the ingredient withdrawal, that pickup has nowhere to go and the
     * whole task fails ("can't reach workshop", inventory full). Small and fixed rather than
     * computed from the actual route, since the route may change (bank state, achievements).
     */
    private val RESERVED_INVENTORY_HEADROOM = 4

    /**
     * Execute a single step of the crafting loop.
     * A "step" may involve: withdrawing materials, moving to workshop, crafting a batch,
     * and recycling (RECYCLE) or depositing (BANK).
     *
     * [previousChar] may be supplied by the caller when it already holds a fresh
     * [Character] from the previous iteration, skipping the leading refreshCharacter call.
     */
    suspend fun executeStep(
        characterName: String,
        task: TaskType.Craft,
        onStatus: (String) -> Unit,
        previousChar: Character? = null
    ): StepResult {
        var char = previousChar ?: helper.refreshCharacter(characterName)

        // Look up the recipe for the target item
        val targetItem = try {
            helper.getItem(task.itemCode)
        } catch (e: Exception) {
            return StepResult.Error("Failed to look up item ${task.itemCode}: ${e.message}")
        }
        val recipe = targetItem.craft
            ?: return StepResult.Error("Item ${task.itemCode} has no crafting recipe")
        // Items produced per craft action (e.g. 4 cookies). Task quantities and progress are
        // in items; the game's craft quantity is in actions.
        val yieldPerCraft = (recipe.quantity ?: 1).coerceAtLeast(1)

        // Calculate how many we can craft from available materials.
        // RECYCLE subsequent batches (craftedSoFar > 0): only inventory — no bank access.
        // All other cases: inventory + bank.
        val useInventoryOnly = task.mode == CraftMode.RECYCLE && task.craftedSoFar > 0

        // Fix A: fetch all bank quantities in one paginated call instead of one call
        // per ingredient. All getBankQty() lookups in this step read from this snapshot.
        val bankSnapshot: Map<String, Int> = if (useInventoryOnly) emptyMap()
                                             else loadBankSnapshot()

        val ingredientAvailability = recipe.items.map { ingredient ->
            val invQty  = helper.getItemQuantity(char, ingredient.code)
            val bankQty = bankSnapshot[ingredient.code] ?: 0
            IngredientInfo(ingredient.code, ingredient.quantity, invQty, bankQty)
        }

        var maxCraftableTotal = ingredientAvailability.minOf { (it.invQty + it.bankQty) / it.qtyPerCraft }

        if (maxCraftableTotal <= 0) {
            // Before giving up, check if any missing ingredients can be bought from an NPC.
            // First pass: determine how many crafts are affordable via NPC sources.
            data class NpcCandidate(
                val purchase: ActionHelper.NpcPurchaseInfo,
                val affordableCrafts: Int
            )
            val npcCandidates = mutableListOf<NpcCandidate>()

            for (ingredient in recipe.items) {
                val invQty  = helper.getItemQuantity(char, ingredient.code)
                val bankQty = bankSnapshot[ingredient.code] ?: 0
                val owned   = invQty + bankQty
                if (owned >= ingredient.quantity) continue // already have enough of this one

                val sources = try {
                    helper.findNpcSources(ingredient.code)
                } catch (_: Exception) { emptyList() }

                // Pick the first affordable source and compute how many crafts it supports
                val source = sources.firstOrNull { s ->
                    helper.canAffordNpcPurchase(char, s.copy(quantityNeeded = ingredient.quantity - owned))
                }
                if (source == null) {
                    onStatus("No materials available for ${task.itemName}")
                    return StepResult.OutOfMaterials
                }

                // How many of this ingredient we can buy with available currency
                val currencyAvailable = if (source.currency == "gold") {
                    char.gold
                } else {
                    helper.getItemQuantity(char, source.currency) +
                    (bankSnapshot[source.currency] ?: 0)
                }
                val buyableQty       = currencyAvailable / source.priceEach
                val totalAffordable  = owned + buyableQty
                val affordableCrafts = totalAffordable / ingredient.quantity

                npcCandidates.add(NpcCandidate(
                    purchase = source.copy(quantityNeeded = 0), // quantity set in second pass
                    affordableCrafts = affordableCrafts
                ))
            }

            if (npcCandidates.isEmpty()) {
                onStatus("No materials available for ${task.itemName}")
                return StepResult.OutOfMaterials
            }

            // maxCraftableTotal is now bounded by what NPC purchases can cover
            maxCraftableTotal = npcCandidates.minOf { it.affordableCrafts }
            if (maxCraftableTotal <= 0) {
                onStatus("Cannot afford NPC materials for ${task.itemName}")
                return StepResult.OutOfMaterials
            }

            // Second pass: compute the actual batch size, then buy exactly that much
            val remaining = when (task.mode) {
                CraftMode.BANK    -> craftsFor((task.targetQuantity - task.craftedSoFar).coerceAtLeast(1), yieldPerCraft)
                CraftMode.RECYCLE -> firstRecycleBatchCap(task, yieldPerCraft)
            }
            val spacePerCraft = maxOf(recipe.items.sumOf { it.quantity }, yieldPerCraft)
            val freeSlots = (char.inventoryMaxItems - char.inventory.sumOf { it.quantity } - RESERVED_INVENTORY_HEADROOM).coerceAtLeast(0)
            val batchByInventory = maxOf(1, freeSlots / spacePerCraft)
            val batchSize = minOf(maxCraftableTotal, remaining, batchByInventory)

            for (candidate in npcCandidates) {
                val ingredient = recipe.items.first { it.code == candidate.purchase.itemCode }
                val invQty  = helper.getItemQuantity(char, ingredient.code)
                val bankQty = bankSnapshot[ingredient.code] ?: 0
                val owned   = invQty + bankQty
                val purchaseQty = (batchSize * ingredient.quantity) - owned

                if (purchaseQty <= 0) continue

                val purchase = candidate.purchase.copy(quantityNeeded = purchaseQty)

                if (purchase.currency != "gold") {
                    val totalCurrencyNeeded = purchase.priceEach * purchase.quantityNeeded
                    val ok = helper.ensureNpcCurrencyInInventory(characterName, purchase.currency, totalCurrencyNeeded)
                    if (!ok) {
                        onStatus("Not enough ${purchase.currency} to buy ${purchase.itemCode} from NPC")
                        return StepResult.OutOfMaterials
                    }
                }
                onStatus("Buying ${purchase.quantityNeeded}x ${purchase.itemCode} from NPC ${purchase.npcCode} (${purchase.costLabel})...")
                try {
                    helper.npcBuy(characterName, purchase.npcCode, purchase.itemCode, purchase.quantityNeeded)
                } catch (e: IllegalStateException) {
                    onStatus("Cannot buy ${purchase.itemCode}: ${e.message}")
                    return StepResult.OutOfMaterials
                }
            }

            // Fix B: re-evaluate after NPC purchases using a fresh character fetch (necessary
            // since gold/currency just changed) but re-read bank quantities from a refreshed
            // snapshot rather than calling getBankItemQuantity() per ingredient.
            char = helper.refreshCharacter(characterName)
            val postNpcBankSnapshot = loadBankSnapshot()
            maxCraftableTotal = recipe.items.minOf { ingredient ->
                val invQty  = helper.getItemQuantity(char, ingredient.code)
                val bankQty = postNpcBankSnapshot[ingredient.code] ?: 0
                (invQty + bankQty) / ingredient.quantity
            }
            if (maxCraftableTotal <= 0) {
                onStatus("No materials available for ${task.itemName} even after NPC purchase")
                return StepResult.OutOfMaterials
            }
        }

        // Determine how many to craft this batch:
        // - BANK: cap at remaining quantity needed; complete when target reached
        // - RECYCLE: cap the very first batch at targetQuantity; all subsequent batches are
        //   unlimited (they run on recovered materials until nothing is left)
        val remaining = when (task.mode) {
            CraftMode.BANK -> {
                val r = task.targetQuantity - task.craftedSoFar
                if (r <= 0) return StepResult.CraftTaskComplete
                craftsFor(r, yieldPerCraft)
            }
            CraftMode.RECYCLE -> firstRecycleBatchCap(task, yieldPerCraft)
        }

        // Calculate batch size based on inventory capacity. Each craft needs room for its
        // ingredients, and for its output when that is larger (4 cookies from 3 ingredients).
        val spacePerCraft = maxOf(recipe.items.sumOf { it.quantity }, yieldPerCraft)
        val currentInvItems = char.inventory.sumOf { it.quantity }
        // Leave a little headroom below full capacity: if the workshop turns out to need a
        // bank trip on the way (a teleport potion, or a gold/key gate), that trip withdraws
        // 1+ items into inventory — with 0 free capacity, that withdrawal itself fails and
        // the whole task dies stuck ("full inventory, can't reach the workshop"). See
        // RESERVED_INVENTORY_HEADROOM.
        val freeSlots = (char.inventoryMaxItems - currentInvItems - RESERVED_INVENTORY_HEADROOM).coerceAtLeast(0)
        val batchByInventory = maxOf(1, freeSlots / spacePerCraft)

        val batchSize = minOf(maxCraftableTotal, remaining, batchByInventory)

        // Determine what to withdraw from bank (deficit = needed - already in inventory)
        val toWithdraw = mutableListOf<SimpleItem>()
        for (info in ingredientAvailability) {
            val needed = info.qtyPerCraft * batchSize
            val deficit = needed - info.invQty
            if (deficit > 0) {
                val withdrawQty = minOf(deficit, info.bankQty)
                if (withdrawQty > 0) {
                    toWithdraw.add(SimpleItem(info.code, withdrawQty))
                }
            }
        }

        // Withdraw from bank if needed (skipped in RECYCLE subsequent batches — no bank trips)
        // Fix B: bankWithdrawItems() returns an updated Character; carry it forward so the
        // two refreshCharacter() calls that previously followed are no longer needed.
        if (!useInventoryOnly && toWithdraw.isNotEmpty()) {
            onStatus("Withdrawing materials from bank...")
            char = helper.bankWithdrawItems(characterName, toWithdraw)
        }

        // Cooking tools (Season 9): equip the best one, pulling a better one from the bank.
        char = helper.ensureCraftingToolEquipped(characterName, task.skill, char, allowBank = !useInventoryOnly)

        // Move to workshop — use the character we already have (no extra refresh needed).
        val workshop = helper.findNearestWorkshop(char, task.skill)
            ?: return StepResult.Error("No ${task.skill} workshop found")

        if (!helper.isAt(char, workshop.x, workshop.y)) {
            onStatus("Moving to ${task.skill} workshop...")
            char = helper.navigateWithTeleport(characterName, helper.refreshCharacter(characterName), workshop)
        }

        // Recalculate actual craftable from current inventory (after withdrawal + move).
        // char is already up-to-date from the last action response — no refresh needed.
        val actualBatch = recipe.items.minOf { ingredient ->
            helper.getItemQuantity(char, ingredient.code) / ingredient.quantity
        }.let { maxFromInv ->
            minOf(maxFromInv, remaining)
        }

        if (actualBatch <= 0) {
            onStatus("Not enough materials in inventory to craft")
            return StepResult.OutOfMaterials
        }

        // Craft the batch — the response character is threaded forward to avoid
        // a redundant refreshCharacter in handleBankPostCraft.
        val producedItems = actualBatch * yieldPerCraft
        onStatus(if (yieldPerCraft > 1) "Crafting ${actualBatch}x ${task.itemName} (${producedItems} items)..."
                 else "Crafting ${actualBatch}x ${task.itemName}...")
        val craftResult = helper.craftWithBestTool(characterName, task.skill, task.itemCode, actualBatch, char)

        return when (task.mode) {
            CraftMode.RECYCLE -> handleRecyclePostCraft(characterName, task, producedItems, onStatus)
            CraftMode.BANK    -> handleBankPostCraft(characterName, task, producedItems, craftResult.character, onStatus)
        }
    }

    /** Craft actions needed to produce [items] when each action yields [yieldPerCraft]. */
    private fun craftsFor(items: Int, yieldPerCraft: Int): Int = (items + yieldPerCraft - 1) / yieldPerCraft

    /**
     * Return the current bank snapshot from [BankState] via the shared [ActionHelper].
     * No API call — reads directly from the in-memory StateFlow snapshot.
     */
    private fun loadBankSnapshot(): Map<String, Int> =
        helper.getBankSnapshot()

    /**
     * RECYCLE cap (in craft actions): the first batch is limited to the chosen item quantity; a
     * quantity of 0 (or less) means "as many as materials allow". Later batches only use
     * recovered materials.
     */
    private fun firstRecycleBatchCap(task: TaskType.Craft, yieldPerCraft: Int): Int =
        if (task.craftedSoFar == 0 && task.targetQuantity > 0) craftsFor(task.targetQuantity, yieldPerCraft) else Int.MAX_VALUE

    /**
     * After crafting in RECYCLE mode: recycle the crafted items at the same workshop.
     * Recovered materials stay in inventory and feed the next batch automatically.
     */
    private suspend fun handleRecyclePostCraft(
        characterName: String,
        task: TaskType.Craft,
        craftedCount: Int,
        onStatus: (String) -> Unit
    ): StepResult {
        // Recycle the crafted items (we're already at the workshop)
        onStatus("Recycling ${craftedCount}x ${task.itemName}${if (task.enhancedRecycle) " (enhanced)" else ""}...")
        val recycleResult = if (task.enhancedRecycle) {
            try {
                helper.recycle(characterName, task.itemCode, craftedCount, enhanced = true)
            } catch (e: com.artifactsmmo.client.ArtifactsApiException) {
                if (e.errorCode != 492) throw e
                onStatus("Not enough gold for enhanced recycling — recycling normally")
                helper.recycle(characterName, task.itemCode, craftedCount)
            }
        } else {
            helper.recycle(characterName, task.itemCode, craftedCount)
        }

        val recovered = recycleResult.details.items
        if (recovered.isNotEmpty()) {
            val recoveredStr = recovered.joinToString(", ") { "${it.quantity}x ${it.code}" }
            onStatus("Recovered: $recoveredStr")
        }

        return StepResult.Crafted(count = craftedCount, recycled = craftedCount)
    }

    /**
     * After crafting in BANK mode: deposit crafted items to bank.
     * [postCraftChar] is the character returned by the craft action response —
     * its inventory already reflects the crafted items so no extra refresh is needed.
     */
    private suspend fun handleBankPostCraft(
        characterName: String,
        task: TaskType.Craft,
        craftedCount: Int,
        postCraftChar: com.artifactsmmo.client.models.Character,
        onStatus: (String) -> Unit
    ): StepResult {
        val craftedQty = helper.getItemQuantity(postCraftChar, task.itemCode)
        if (craftedQty > 0) {
            onStatus("Depositing ${craftedQty}x ${task.itemName} to bank...")
            helper.bankDepositItems(characterName, listOf(SimpleItem(task.itemCode, craftedQty)))
        }

        val newTotal = task.craftedSoFar + craftedCount
        return if (newTotal >= task.targetQuantity) {
            onStatus("Completed! Crafted ${task.targetQuantity}x ${task.itemName}")
            StepResult.CraftTaskComplete
        } else {
            // Thread the deposit response character to the next iteration.
            StepResult.Crafted(count = craftedCount)
        }
    }

    /**
     * Tracks availability info for a single ingredient.
     */
    private data class IngredientInfo(
        val code: String,
        val qtyPerCraft: Int,
        val invQty: Int,
        val bankQty: Int
    )
}
