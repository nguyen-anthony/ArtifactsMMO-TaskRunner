package com.artifactsmmo.domain.task

import kotlin.test.Test
import kotlin.test.assertEquals

class TaskSpecTest {
    @Test
    fun `every spec round-trips through JSON and reports its type`() {
        val specs = listOf(
            TaskSpec.CampaignRun("approved-run"),
            TaskSpec.CampaignRun("approved-run", "helper-1"),
            TaskSpec.Gather("mining", "copper_rocks", targetItemCode = "copper_bar"),
            TaskSpec.Gather("woodcutting", "ash_tree", gearFocus = GearFocus.WISDOM),
            TaskSpec.Fight("chicken", equip = listOf(EquipPlan("weapon", "copper_dagger", "bank")),
                dropStrategies = mapOf("raw_chicken" to DropStrategy.COOK_AND_USE)),
            TaskSpec.Craft("weaponcrafting", "copper_dagger", mode = CraftMode.BANK, targetQuantity = 5),
            TaskSpec.TaskMaster("monsters"),
            TaskSpec.BankWithdraw("copper_ore", 10),
            TaskSpec.BankRecycle("copper_dagger", 1, "weaponcrafting"),
            TaskSpec.BankDelete("feather", 300, "Feather"),
            TaskSpec.BankUse("mushroom_soup", 300, "Mushroom Soup"),
            TaskSpec.BankExpand(2, maxCost = 150_000),
            TaskSpec.TaskExchange(5, keepCoins = 20),
            TaskSpec.InventoryDeposit("copper_ore", 10),
            TaskSpec.InventoryRecycle("copper_dagger", 1, "weaponcrafting"),
            TaskSpec.BulkBankWithdraw(listOf(ItemQty("a", 1))),
            TaskSpec.BulkInventoryDeposit(listOf(ItemQty("a", 1))),
            TaskSpec.GoldDeposit(),
            TaskSpec.GoldWithdraw(500),
            TaskSpec.GeSell("feather", 200, 3, fillBuyOrders = true),
            TaskSpec.GeBuy("ash_wood", 50, 4, orderId = "o1"),
            TaskSpec.GeBuyOrder("ash_wood", 500, 1),
            TaskSpec.GeCancel("o2", "ash_wood"),
            TaskSpec.GeClaim(listOf("p1")),
            TaskSpec.NpcBuy("archaeologist", listOf(ItemQty("perfect_pearl", 2)), npcName = "Archaeologist"),
            TaskSpec.BossFight("lich", plans = mapOf("alice" to MemberPlan(foodCode = "cooked_bass", foodQuantity = 20,
                transitionCosts = mapOf("lich_tomb_key" to 1))), raidCode = "lich_raid", scheduledStartAtMillis = 1L),
            TaskSpec.EventGather("magic_tree", "magic_tree", "woodcutting", EventMap(1, 2)),
            TaskSpec.EventNpc("merchant", "gem_trader", EventMap(3, 4), sell = listOf(ItemQty("ruby", 2))),
            TaskSpec.EventFight("portal", "demon", EventMap(5, 6, "underground")),
        )
        for (s in specs) {
            val json = s.toJson()
            assertEquals(s.typeName, json["kind"].toString().trim('"'))
            assertEquals(s, TaskSpec.fromJson(json))
        }
    }
}
