package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsApiException
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.client.models.Drop

private fun Drop.toSimpleItem() = SimpleItem(code, quantity)

/**
 * Executes bank and inventory quick tasks:
 * - BankWithdraw: move to bank, withdraw a specific item, done.
 * - BankRecycle:  in inventory-safe batches: withdraw, recycle at the workshop, bank the
 *                 recovered materials; repeats until the quantity is done.
 * - InventoryDeposit: move to bank, deposit a specific item, done.
 * - InventoryRecycle: move to workshop, recycle, move to bank,
 *                     deposit recovered materials, done.
 *
 * All methods return [StepResult.QuickTaskComplete] on success, which
 * triggers the same previous-task revert as crafting tasks.
 */
class BankExecutor(private val helper: ActionHelper) {

    /**
     * Move to bank and withdraw [quantity] of [task.itemCode].
     */
    suspend fun executeBankWithdraw(
        characterName: String,
        task: TaskType.BankWithdraw,
        onStatus: (String) -> Unit
    ): StepResult {
        onStatus("Moving to bank to withdraw ${task.quantity}x ${task.itemName}...")
        helper.bankWithdrawItems(characterName, listOf(SimpleItem(task.itemCode, task.quantity)))
        onStatus("Withdrew ${task.quantity}x ${task.itemName}")
        return StepResult.QuickTaskComplete
    }

    /**
     * One batch of a bank recycle: clear the inventory, withdraw as many copies as the
     * inventory can safely hold *after* recycling (see [recycleBatchSize]), recycle them at
     * the [TaskType.BankRecycle.craftSkill] workshop, and bank the recovered materials.
     * Returns [StepResult.Crafted] with `recycled = batch` until [TaskType.BankRecycle.quantity]
     * is reached (or the bank runs out), then [StepResult.QuickTaskComplete].
     */
    suspend fun executeBankRecycle(
        characterName: String,
        task: TaskType.BankRecycle,
        onStatus: (String) -> Unit
    ): StepResult {
        val left = task.quantity - task.recycledSoFar
        if (left <= 0) {
            onStatus("Recycle complete: ${task.recycledSoFar}x ${task.itemName}")
            return StepResult.QuickTaskComplete
        }

        val item = helper.getItem(task.itemCode)
        val recipe = item.craft
        if (recipe == null || recipe.skill !in RECYCLABLE_SKILLS) {
            return StepResult.Failed("${task.itemName} can't be recycled (only weapon/gear/jewelry crafts)")
        }
        val perItem = recycleReturnPerItem(recipe.items.sumOf { it.quantity })

        // Bank everything except copies of the item itself (e.g. left from an interrupted batch)
        // so the recovered materials have room.
        var char = helper.depositInventoryExcept(characterName, setOf(task.itemCode))
        val held = helper.getItemQuantity(char, task.itemCode)
        val otherUsed = char.inventory.sumOf { it.quantity } - held
        val inBank = helper.getBankItemQuantity(task.itemCode)
        val batch = recycleBatchSize(left, held + inBank, char.inventoryMaxItems - otherUsed, perItem)
        if (batch <= 0) {
            if (held + inBank <= 0) {
                onStatus("No ${task.itemName} left in the bank (recycled ${task.recycledSoFar}/${task.quantity})")
                return StepResult.OutOfMaterials
            }
            return StepResult.Failed("Not enough inventory space to recycle ${task.itemName}")
        }

        val withdraw = batch - held
        if (withdraw > 0) {
            onStatus("Withdrawing ${withdraw}x ${task.itemName} from bank...")
            char = helper.bankWithdrawItems(characterName, listOf(SimpleItem(task.itemCode, withdraw)))
        }

        val workshop = helper.findNearestWorkshop(char, recipe.skill!!)
            ?: return StepResult.Error("No ${recipe.skill} workshop found")
        if (!helper.isAt(char, workshop.x, workshop.y)) {
            onStatus("Moving to ${recipe.skill} workshop to recycle...")
            helper.navigateWithTeleport(characterName, helper.refreshCharacter(characterName), workshop)
        }

        onStatus("Recycling ${batch}x ${task.itemName} (${task.recycledSoFar + batch}/${task.quantity})...")
        val recovered = helper.recycle(characterName, task.itemCode, batch).details.items
        if (recovered.isNotEmpty()) {
            onStatus("Recovered: ${recovered.joinToString(", ") { "${it.quantity}x ${it.code}" }} — depositing to bank...")
            helper.bankDepositItems(characterName, recovered.map { it.toSimpleItem() })
        }
        return StepResult.Crafted(count = 0, recycled = batch)
    }

    /**
     * One batch of a bank delete: bank everything else, withdraw as many copies as fit, delete
     * them. Returns [StepResult.Crafted] with `recycled = batch` (the progress counter) until
     * [TaskType.BankDelete.quantity] is reached or the bank runs out.
     */
    suspend fun executeBankDelete(
        characterName: String,
        task: TaskType.BankDelete,
        onStatus: (String) -> Unit
    ): StepResult {
        val left = task.quantity - task.deletedSoFar
        if (left <= 0) {
            onStatus("Delete complete: ${task.deletedSoFar}x ${task.itemName}")
            return StepResult.QuickTaskComplete
        }
        var char = helper.depositInventoryExcept(characterName, setOf(task.itemCode))
        val held = helper.getItemQuantity(char, task.itemCode)
        val otherUsed = char.inventory.sumOf { it.quantity } - held
        val inBank = helper.getBankItemQuantity(task.itemCode)
        val batch = deleteBatchSize(left, held + inBank, char.inventoryMaxItems - otherUsed)
        if (batch <= 0) {
            if (held + inBank <= 0) {
                onStatus("No ${task.itemName} left in the bank (deleted ${task.deletedSoFar}/${task.quantity})")
                return StepResult.OutOfMaterials
            }
            return StepResult.Failed("Not enough inventory space to delete ${task.itemName}")
        }
        val withdraw = batch - held
        if (withdraw > 0) {
            onStatus("Withdrawing ${withdraw}x ${task.itemName} from bank...")
            char = helper.bankWithdrawItems(characterName, listOf(SimpleItem(task.itemCode, withdraw)))
        }
        onStatus("Deleting ${batch}x ${task.itemName} (${task.deletedSoFar + batch}/${task.quantity})...")
        helper.deleteItem(characterName, task.itemCode, batch)
        return StepResult.Crafted(count = 0, recycled = batch)
    }

    /**
     * One batch of a bank use: bank everything else, withdraw as many copies as fit, use them
     * all in one action. Same progress contract as [executeBankDelete].
     */
    suspend fun executeBankUse(
        characterName: String,
        task: TaskType.BankUse,
        onStatus: (String) -> Unit
    ): StepResult {
        val left = task.quantity - task.usedSoFar
        if (left <= 0) {
            onStatus("Use complete: ${task.usedSoFar}x ${task.itemName}")
            return StepResult.QuickTaskComplete
        }
        val item = helper.getItem(task.itemCode)
        if (item.type != "consumable") return StepResult.Failed("${task.itemName} isn't a usable consumable")
        var char = helper.depositInventoryExcept(characterName, setOf(task.itemCode))
        val held = helper.getItemQuantity(char, task.itemCode)
        val otherUsed = char.inventory.sumOf { it.quantity } - held
        val inBank = helper.getBankItemQuantity(task.itemCode)
        val batch = deleteBatchSize(left, held + inBank, char.inventoryMaxItems - otherUsed)
        if (batch <= 0) {
            if (held + inBank <= 0) {
                onStatus("No ${task.itemName} left in the bank (used ${task.usedSoFar}/${task.quantity})")
                return StepResult.OutOfMaterials
            }
            return StepResult.Failed("Not enough inventory space to use ${task.itemName}")
        }
        val withdraw = batch - held
        if (withdraw > 0) {
            onStatus("Withdrawing ${withdraw}x ${task.itemName} from bank...")
            char = helper.bankWithdrawItems(characterName, listOf(SimpleItem(task.itemCode, withdraw)))
        }
        onStatus("Using ${batch}x ${task.itemName} (${task.usedSoFar + batch}/${task.quantity})...")
        helper.useItem(characterName, task.itemCode, batch)
        return StepResult.Crafted(count = 0, recycled = batch)
    }

    /**
     * Buy one bank expansion per step: read the next price, top the character's gold up from
     * the bank, buy at the bank. Returns [StepResult.Crafted] with `recycled = 1` (the progress
     * counter) until [TaskType.BankExpand.count] are bought.
     */
    suspend fun executeBankExpand(
        characterName: String,
        task: TaskType.BankExpand,
        onStatus: (String) -> Unit
    ): StepResult {
        if (task.boughtSoFar >= task.count) {
            onStatus("Bought ${task.boughtSoFar} bank expansion(s)")
            return StepResult.QuickTaskComplete
        }
        val bank = helper.getBankDetails()
        val cost = bank.nextExpansionCost
        if (task.maxCost > 0 && cost > task.maxCost) {
            return StepResult.Failed("Next bank expansion costs $cost gold (cap ${task.maxCost}); bought ${task.boughtSoFar}/${task.count}")
        }
        var char = helper.refreshCharacter(characterName)
        val shortfall = cost - char.gold
        if (shortfall > 0) {
            if (bank.gold < shortfall) {
                return StepResult.Failed("Not enough gold for a bank expansion: needs $cost, character ${char.gold} + bank ${bank.gold}")
            }
            onStatus("Withdrawing $shortfall gold for a bank expansion...")
            char = helper.bankWithdrawGold(characterName, shortfall)
        }
        onStatus("Buying bank expansion for $cost gold (${task.boughtSoFar + 1}/${task.count})...")
        helper.buyBankExpansion(characterName, char)
        return StepResult.Crafted(count = 0, recycled = 1)
    }

    /**
     * One trip of a Task Master coin exchange: bank everything but coins, withdraw coins for up
     * to [TASK_EXCHANGE_BATCH] exchanges (never leaving the bank below
     * [TaskType.TaskExchange.keepCoins]), exchange at the nearest Task Master, bank the rewards
     * and leftover coins. Progress = exchanges done (recycled counter).
     */
    suspend fun executeTaskExchange(
        characterName: String,
        task: TaskType.TaskExchange,
        onStatus: (String) -> Unit
    ): StepResult {
        val left = task.count - task.exchangedSoFar
        if (left <= 0) {
            onStatus("Exchanged tasks coins ${task.exchangedSoFar} time(s)")
            return StepResult.QuickTaskComplete
        }
        var char = helper.depositInventoryExcept(characterName, setOf(TASKS_COIN))
        val held = helper.getItemQuantity(char, TASKS_COIN)
        val inBank = helper.getBankItemQuantity(TASKS_COIN)
        val spendable = held + (inBank - task.keepCoins).coerceAtLeast(0)
        val batch = exchangeBatchSize(left, spendable)
        if (batch <= 0) {
            val msg = "Not enough tasks coins: $spendable spendable (inventory $held + bank $inBank, keeping ${task.keepCoins}), " +
                "$TASK_EXCHANGE_COST per exchange; exchanged ${task.exchangedSoFar}/${task.count}"
            if (task.exchangedSoFar == 0) return StepResult.Failed(msg)
            onStatus(msg)
            if (held > 0) helper.bankDepositItems(characterName, listOf(SimpleItem(TASKS_COIN, held)))
            return StepResult.OutOfMaterials
        }
        val withdraw = batch * TASK_EXCHANGE_COST - held
        if (withdraw > 0) {
            onStatus("Withdrawing ${withdraw}x tasks coin from bank...")
            char = helper.bankWithdrawItems(characterName, listOf(SimpleItem(TASKS_COIN, withdraw)))
        }
        val master = helper.findNearest(char, "tasks_master")
            ?: return StepResult.Error("No Task Master found on the map")
        if (!helper.isAt(char, master.x, master.y)) {
            onStatus("Moving to the Task Master...")
            helper.navigateWithTeleport(characterName, helper.refreshCharacter(characterName), master)
        }

        var done = 0
        val rewards = mutableMapOf<String, Int>()
        while (done < batch) {
            val reward = try {
                helper.exchangeTaskCoins(characterName)
            } catch (e: ArtifactsApiException) {
                if (e.errorCode == 478) break  // out of coins (or the cost changed)
                throw e
            }
            done++
            reward.rewards.items.forEach { rewards[it.code] = (rewards[it.code] ?: 0) + it.quantity }
            onStatus("Exchange ${task.exchangedSoFar + done}/${task.count}: " +
                reward.rewards.items.joinToString(", ") { "${it.quantity}x ${it.code}" }.ifEmpty { "nothing" })
        }
        val summary = rewards.entries.joinToString(", ") { "${it.value}x ${it.key}" }
        onStatus("Banking rewards: ${summary.ifEmpty { "none" }}")
        helper.depositInventoryExcept(characterName, emptySet())
        if (done == 0) {
            return StepResult.Failed("Task Master refused the exchange: missing tasks coins (cost may differ from $TASK_EXCHANGE_COST)")
        }
        return StepResult.Crafted(count = 0, recycled = done)
    }

    companion object {
        /** Coins per Task Master exchange (API docs); a 478 reply stops the batch if it differs. */
        const val TASK_EXCHANGE_COST = 6
        const val TASKS_COIN = "tasks_coin"
        /** Exchanges per trip before the rewards are banked. */
        const val TASK_EXCHANGE_BATCH = 10

        /** Exchanges this trip: what's [left], what [spendableCoins] pay for, capped at [TASK_EXCHANGE_BATCH]. */
        fun exchangeBatchSize(left: Int, spendableCoins: Int): Int =
            minOf(left, spendableCoins / TASK_EXCHANGE_COST, TASK_EXCHANGE_BATCH).coerceAtLeast(0)

        /** Only these crafts can be recycled (per the game docs). */
        val RECYCLABLE_SKILLS = setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")

        /** Free inventory units kept on top of the worst-case recovered materials. */
        const val RECYCLE_HEADROOM = 5

        /** Resources returned per recycled item: floor((recipe total − 1) / 5) + 1. */
        fun recycleReturnPerItem(recipeTotal: Int): Int = (recipeTotal - 1).coerceAtLeast(0) / 5 + 1

        /** Gold to move: [requested] (0 or less = all) capped by what's [available]. */
        fun goldAmount(requested: Int, available: Int): Int =
            (if (requested <= 0) available else minOf(requested, available)).coerceAtLeast(0)

        /**
         * Copies to recycle in one batch: limited by what's [left] to do, what's [available]
         * (inventory + bank), and the inventory: the batch is withdrawn first (one unit each)
         * and then replaced by up to [perItem] materials each, which must fit in
         * [freeCapacity] minus [RECYCLE_HEADROOM].
         */
        fun recycleBatchSize(left: Int, available: Int, freeCapacity: Int, perItem: Int): Int {
            val space = freeCapacity - RECYCLE_HEADROOM
            val byInventory = space / maxOf(1, perItem)
            return minOf(left, available, byInventory).coerceAtLeast(0)
        }

        /** Copies to delete in one batch: what's [left], what's [available], what fits in [freeCapacity]. */
        fun deleteBatchSize(left: Int, available: Int, freeCapacity: Int): Int =
            minOf(left, available, freeCapacity).coerceAtLeast(0)
    }

    /**
     * Move to bank and deposit [quantity] of [task.itemCode] from inventory.
     */
    suspend fun executeInventoryDeposit(
        characterName: String,
        task: TaskType.InventoryDeposit,
        onStatus: (String) -> Unit
    ): StepResult {
        onStatus("Depositing ${task.quantity}x ${task.itemName} to bank...")
        helper.bankDepositItems(characterName, listOf(SimpleItem(task.itemCode, task.quantity)))
        onStatus("Deposited ${task.quantity}x ${task.itemName}")
        return StepResult.QuickTaskComplete
    }

    /**
     * Move to workshop for [task.craftSkill], recycle inventory item,
     * move to bank, deposit recovered materials.
     */
    suspend fun executeInventoryRecycle(
        characterName: String,
        task: TaskType.InventoryRecycle,
        onStatus: (String) -> Unit
    ): StepResult {
        // Move to workshop
        var char = helper.refreshCharacter(characterName)
        val workshop = helper.findNearestWorkshop(char, task.craftSkill)
            ?: return StepResult.Error("No ${task.craftSkill} workshop found")

        if (!helper.isAt(char, workshop.x, workshop.y)) {
            onStatus("Moving to ${task.craftSkill} workshop to recycle...")
            helper.navigateWithTeleport(characterName, helper.refreshCharacter(characterName), workshop)
        }

        // Recycle
        onStatus("Recycling ${task.quantity}x ${task.itemName}...")
        val recycleResult = helper.recycle(characterName, task.itemCode, task.quantity)
        val recovered = recycleResult.details.items
        if (recovered.isNotEmpty()) {
            val desc = recovered.joinToString(", ") { "${it.quantity}x ${it.code}" }
            onStatus("Recovered: $desc — depositing to bank...")
        }

        // Deposit recovered materials to bank
        if (recovered.isNotEmpty()) {
            helper.bankDepositItems(characterName, recovered.map { it.toSimpleItem() })
        }

        onStatus("Recycle complete: ${task.itemName}")
        return StepResult.QuickTaskComplete
    }

    /**
     * Move to bank and withdraw multiple items in a single trip.
     */
    suspend fun executeBulkBankWithdraw(
        characterName: String,
        task: TaskType.BulkBankWithdraw,
        onStatus: (String) -> Unit
    ): StepResult {
        onStatus("Moving to bank to withdraw ${task.items.size} items...")
        helper.bankWithdrawItems(characterName, task.items)
        onStatus("Withdrew ${task.items.size} items from bank")
        return StepResult.QuickTaskComplete
    }

    /**
     * Move to bank and deposit multiple items in a single trip.
     */
    suspend fun executeBulkInventoryDeposit(
        characterName: String,
        task: TaskType.BulkInventoryDeposit,
        onStatus: (String) -> Unit
    ): StepResult {
        onStatus("Depositing ${task.items.size} items to bank...")
        helper.bankDepositItems(characterName, task.items)
        onStatus("Deposited ${task.items.size} items to bank")
        return StepResult.QuickTaskComplete
    }

    /** Move to bank and deposit/withdraw gold; quantity 0 = everything available. */
    suspend fun executeGoldTransfer(
        characterName: String,
        task: TaskType.GoldTransfer,
        onStatus: (String) -> Unit
    ): StepResult {
        if (task.deposit) {
            val carried = helper.refreshCharacter(characterName).gold
            val amount = goldAmount(task.quantity, carried)
            if (amount <= 0) { onStatus("No gold to deposit"); return StepResult.QuickTaskComplete }
            onStatus("Depositing $amount gold to bank...")
            helper.bankDepositGold(characterName, amount)
            onStatus("Deposited $amount gold")
        } else {
            val inBank = helper.getBankGold()
            val amount = goldAmount(task.quantity, inBank)
            if (amount <= 0) return StepResult.Failed("No gold in the bank")
            onStatus("Withdrawing $amount gold from bank...")
            helper.bankWithdrawGold(characterName, amount)
            onStatus("Withdrew $amount gold")
        }
        return StepResult.QuickTaskComplete
    }
}
