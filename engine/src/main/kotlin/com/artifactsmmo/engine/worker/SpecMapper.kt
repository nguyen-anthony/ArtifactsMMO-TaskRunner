package com.artifactsmmo.engine.worker

import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.GearOptimizer
import com.artifactsmmo.core.task.StatGearOptimizer
import com.artifactsmmo.core.task.TaskType
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.domain.task.GearFocus
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.core.task.CraftMode as LegacyCraftMode
import com.artifactsmmo.core.task.DropStrategy as LegacyDropStrategy

/**
 * Converts the persisted [TaskSpec] into the legacy in-memory [TaskType] that the existing
 * executors understand. This lets us keep the tuned executor logic as-is while the queue,
 * worker and persistence are new.
 */
object SpecMapper {
    fun toLegacy(spec: TaskSpec, craftedSoFar: Int = 0, recycledSoFar: Int = 0): TaskType = when (spec) {
        is TaskSpec.Gather -> TaskType.Gather(
            skill = spec.skill, resourceCode = spec.resourceCode, resourceName = spec.resourceName,
            targetItemCode = spec.targetItemCode, targetItemName = spec.targetItemName,
            cookBeforeDeposit = spec.cookBeforeDeposit,
            gearFocus = when (spec.gearFocus) {
                GearFocus.AUTO -> null
                GearFocus.PROSPECTING -> StatGearOptimizer.Focus.PROSPECTING
                GearFocus.WISDOM -> StatGearOptimizer.Focus.WISDOM
            },
            keepItems = spec.keepItems,
        )
        is TaskSpec.Fight -> TaskType.Fight(
            monsterCode = spec.monsterCode, monsterName = spec.monsterName,
            equipActions = spec.equip.map { ActionHelper.EquipAction(it.slot, it.itemCode, it.source) },
            utilityActions = spec.utilities.map { GearOptimizer.UtilityEquipAction(it.slot, it.itemCode, it.quantity, it.source) },
            loadoutOptimized = spec.loadoutOptimized,
            dropStrategies = spec.dropStrategies.mapValues { LegacyDropStrategy.valueOf(it.value.name) },
            defaultDropStrategy = LegacyDropStrategy.valueOf(spec.defaultDropStrategy.name),
            discardItems = spec.discardItems, keepItems = spec.keepItems,
        )
        is TaskSpec.Craft -> TaskType.Craft(
            skill = spec.skill, itemCode = spec.itemCode, itemName = spec.itemName,
            mode = LegacyCraftMode.valueOf(spec.mode.name), targetQuantity = spec.targetQuantity,
            craftedSoFar = craftedSoFar, enhancedRecycle = spec.enhancedRecycle,
        )
        is TaskSpec.TaskMaster -> TaskType.TaskMaster(spec.taskType)
        is TaskSpec.BankWithdraw -> TaskType.BankWithdraw(spec.itemCode, spec.itemName, spec.quantity)
        is TaskSpec.BankRecycle -> TaskType.BankRecycle(spec.itemCode, spec.itemName, spec.quantity, spec.craftSkill, recycledSoFar)
        is TaskSpec.BankDelete -> TaskType.BankDelete(spec.itemCode, spec.itemName, spec.quantity, recycledSoFar)
        is TaskSpec.BankUse -> TaskType.BankUse(spec.itemCode, spec.itemName, spec.quantity, recycledSoFar)
        is TaskSpec.BankExpand -> TaskType.BankExpand(spec.count, spec.maxCost, recycledSoFar)
        is TaskSpec.TaskExchange -> TaskType.TaskExchange(spec.count, spec.keepCoins, recycledSoFar)
        is TaskSpec.InventoryDeposit -> TaskType.InventoryDeposit(spec.itemCode, spec.itemName, spec.quantity)
        is TaskSpec.InventoryRecycle -> TaskType.InventoryRecycle(spec.itemCode, spec.itemName, spec.quantity, spec.craftSkill)
        is TaskSpec.BulkBankWithdraw -> TaskType.BulkBankWithdraw(spec.items.map { SimpleItem(it.code, it.quantity) })
        is TaskSpec.BulkInventoryDeposit -> TaskType.BulkInventoryDeposit(spec.items.map { SimpleItem(it.code, it.quantity) })
        is TaskSpec.GoldDeposit -> TaskType.GoldTransfer(deposit = true, quantity = spec.quantity)
        is TaskSpec.GoldWithdraw -> TaskType.GoldTransfer(deposit = false, quantity = spec.quantity)
        is TaskSpec.NpcBuy -> TaskType.NpcBuy(spec.npcCode, spec.npcName, spec.items.map { SimpleItem(it.code, it.quantity) })
        is TaskSpec.EventGather -> TaskType.EventGather(
            eventCode = spec.eventCode, resourceCode = spec.resourceCode, resourceName = spec.resourceName,
            skill = spec.skill, eventMapX = spec.map.x, eventMapY = spec.map.y, eventMapLayer = spec.map.layer,
        )
        is TaskSpec.EventNpc -> TaskType.EventNpc(
            eventCode = spec.eventCode, npcCode = spec.npcCode, npcName = spec.npcName,
            eventMapX = spec.map.x, eventMapY = spec.map.y, eventMapLayer = spec.map.layer,
            itemsToSell = spec.sell.map { SimpleItem(it.code, it.quantity) },
            itemsToBuy = spec.buy.map { SimpleItem(it.code, it.quantity) },
        )
        is TaskSpec.EventFight -> TaskType.EventFight(
            eventCode = spec.eventCode, monsterCode = spec.monsterCode, monsterName = spec.monsterName,
            eventMapX = spec.map.x, eventMapY = spec.map.y, eventMapLayer = spec.map.layer,
            equipActions = spec.equip.map { ActionHelper.EquipAction(it.slot, it.itemCode, it.source) },
            utilityActions = spec.utilities.map { GearOptimizer.UtilityEquipAction(it.slot, it.itemCode, it.quantity, it.source) },
            dropStrategies = spec.dropStrategies.mapValues { LegacyDropStrategy.valueOf(it.value.name) },
            defaultDropStrategy = LegacyDropStrategy.valueOf(spec.defaultDropStrategy.name),
            discardItems = spec.discardItems, keepItems = spec.keepItems,
        )
        is TaskSpec.BossFight -> error("Boss fights need group context; use SpecMapper.bossFight")
        is TaskSpec.DailyOffering -> error("Daily offerings have a dedicated executor")
        is TaskSpec.ToolKitSync -> error("Tool kit sync has a dedicated executor")
        is TaskSpec.CampaignRun -> error("Campaign runs require the guarded campaign executor")
        is TaskSpec.GeSell, is TaskSpec.GeBuy, is TaskSpec.GeBuyOrder, is TaskSpec.GeCancel, is TaskSpec.GeClaim ->
            error("Grand Exchange tasks have a dedicated executor")
    }

    /**
     * Legacy boss task for one group member. [participants] is only non-empty for the
     * initiator (it names them in the fight request).
     */
    fun bossFight(
        spec: TaskSpec.BossFight, character: String, initiator: String,
        isInitiator: Boolean, participants: List<String>,
    ): TaskType.BossFight {
        val plan = spec.plans[character]
        return TaskType.BossFight(
            monsterCode = spec.monsterCode, monsterName = spec.monsterName,
            initiatorName = initiator, participantNames = if (isInitiator) participants else emptyList(),
            isInitiator = isInitiator,
            equipActions = plan?.equip.orEmpty().map { ActionHelper.EquipAction(it.slot, it.itemCode, it.source) },
            utilityActions = plan?.utilities.orEmpty().map { GearOptimizer.UtilityEquipAction(it.slot, it.itemCode, it.quantity, it.source) },
            reservePotions = plan?.reservePotions.orEmpty(),
            foodCode = plan?.foodCode, foodQuantity = plan?.foodQuantity ?: 0,
            transitionCosts = plan?.transitionCosts.orEmpty(), spareKeys = plan?.spareKeys.orEmpty(),
            raidCode = spec.raidCode, scheduledStartAtMillis = spec.scheduledStartAtMillis,
            scheduledEndAtMillis = spec.scheduledEndAtMillis,
            eventCode = spec.eventCode, eventMapX = spec.eventMap?.x, eventMapY = spec.eventMap?.y,
            eventMapLayer = spec.eventMap?.layer,
            dropStrategies = spec.dropStrategies.mapValues { LegacyDropStrategy.valueOf(it.value.name) },
            defaultDropStrategy = LegacyDropStrategy.valueOf(spec.defaultDropStrategy.name),
        )
    }
}
