package com.artifactsmmo.domain.task

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * What a task should do. Stored as JSONB in `tasks.spec`; the `type` column holds the same
 * discriminator as [SerialName] so SQL can filter by type without parsing the spec.
 *
 * These mirror the legacy `TaskType` cases 1:1 (see engine `SpecMapper`). Event and boss/raid
 * specs are added with the group executors.
 */
@Serializable
sealed class TaskSpec {
    /** Dedicated guarded executor; never mapped to unrestricted legacy crafting/gathering. */
    @Serializable @SerialName("campaign_run")
    data class CampaignRun(val runId: String, val helperId: String? = null) : TaskSpec()
    /** The `type` column value (same as the serial name). */
    val typeName: String get() = TYPE_NAMES.getValue(this::class.simpleName!!)

    @Serializable @SerialName("gather")
    data class Gather(
        val skill: String,
        val resourceCode: String,
        val resourceName: String = resourceCode,
        /** If set, craft this item when inventory is full, then bank. */
        val targetItemCode: String? = null,
        val targetItemName: String? = null,
        /** Fishing only: cook fish before depositing. */
        val cookBeforeDeposit: Boolean = false,
        /** Which stat the non-tool gear favours (AUTO = decided from the resource's drops). */
        val gearFocus: GearFocus = GearFocus.AUTO,
        /** Items never discarded by this task, even when on the account discard list. */
        val keepItems: List<String> = emptyList(),
    ) : TaskSpec()

    @Serializable @SerialName("fight")
    data class Fight(
        val monsterCode: String,
        val monsterName: String = monsterCode,
        /** Gear to equip once before the first fight (executed once; tracked in the checkpoint). */
        val equip: List<EquipPlan> = emptyList(),
        val utilities: List<UtilityPlan> = emptyList(),
        /** Prevents the runtime weapon fallback from overriding an intentional loadout. */
        val loadoutOptimized: Boolean = false,
        val dropStrategies: Map<String, DropStrategy> = emptyMap(),
        val defaultDropStrategy: DropStrategy = DropStrategy.BANK_RAW,
        /** Drops deleted instead of banked, on top of the account discard list. */
        val discardItems: List<String> = emptyList(),
        /** Drops always kept, even when on the account discard list. */
        val keepItems: List<String> = emptyList(),
    ) : TaskSpec()

    @Serializable @SerialName("craft")
    data class Craft(
        val skill: String,
        val itemCode: String,
        val itemName: String = itemCode,
        val mode: CraftMode,
        val targetQuantity: Int = 0,
        /** RECYCLE mode: pay gold for enhanced recycling (more materials back). */
        val enhancedRecycle: Boolean = false,
    ) : TaskSpec()

    @Serializable @SerialName("task_master")
    data class TaskMaster(
        /** "items" or "monsters". */
        val taskType: String,
    ) : TaskSpec()

    @Serializable @SerialName("bank_withdraw")
    data class BankWithdraw(val itemCode: String, val quantity: Int, val itemName: String = itemCode) : TaskSpec()

    @Serializable @SerialName("bank_recycle")
    data class BankRecycle(val itemCode: String, val quantity: Int, val craftSkill: String, val itemName: String = itemCode) : TaskSpec()

    /** Withdraw from the bank and permanently delete, in inventory-sized batches. */
    @Serializable @SerialName("bank_delete")
    data class BankDelete(val itemCode: String, val quantity: Int, val itemName: String = itemCode) : TaskSpec()

    /** Withdraw consumables from the bank and use them (food, gem bags, …), in inventory-sized batches. */
    @Serializable @SerialName("bank_use")
    data class BankUse(val itemCode: String, val quantity: Int, val itemName: String = itemCode) : TaskSpec()

    /**
     * Buy [count] 20-slot bank expansions (gold withdrawn from the bank as needed). Stops
     * before buying one whose price exceeds [maxCost] (0 = no cap).
     */
    @Serializable @SerialName("bank_expand")
    data class BankExpand(val count: Int = 1, val maxCost: Int = 0) : TaskSpec()

    /**
     * Exchange tasks coins at a Task Master for [count] random rewards (coins withdrawn from
     * the bank, never dipping the bank below [keepCoins]); rewards are banked.
     */
    @Serializable @SerialName("task_exchange")
    data class TaskExchange(val count: Int = 1, val keepCoins: Int = 0) : TaskSpec()

    @Serializable @SerialName("inventory_deposit")
    data class InventoryDeposit(val itemCode: String, val quantity: Int, val itemName: String = itemCode) : TaskSpec()

    @Serializable @SerialName("inventory_recycle")
    data class InventoryRecycle(val itemCode: String, val quantity: Int, val craftSkill: String, val itemName: String = itemCode) : TaskSpec()

    @Serializable @SerialName("bulk_bank_withdraw")
    data class BulkBankWithdraw(val items: List<ItemQty>) : TaskSpec()

    @Serializable @SerialName("bulk_inventory_deposit")
    data class BulkInventoryDeposit(val items: List<ItemQty>) : TaskSpec()

    /** Deposit the character's gold into the bank; [quantity] 0 = all of it. */
    @Serializable @SerialName("gold_deposit")
    data class GoldDeposit(val quantity: Int = 0) : TaskSpec()

    /** Withdraw gold from the bank to the character; [quantity] 0 = all of it. */
    @Serializable @SerialName("gold_withdraw")
    data class GoldWithdraw(val quantity: Int = 0) : TaskSpec()

    /**
     * Buy items from a permanent NPC (fixed map tile, not an event merchant). Gold or item
     * currencies come from the character and the bank; purchases are banked.
     */
    @Serializable @SerialName("npc_buy")
    data class NpcBuy(
        val npcCode: String,
        val items: List<ItemQty>,
        val npcName: String = npcCode,
    ) : TaskSpec()

    /**
     * Multi-character boss or raid fight. Enqueued as a group (see `GroupRole`): every slot
     * row carries this same spec, and each member looks up its own [plans] entry by name.
     * The initiator calls the fight endpoint with the other members as `participants`.
     */
    @Serializable @SerialName("boss_fight")
    data class BossFight(
        val monsterCode: String,
        val monsterName: String = monsterCode,
        /** Character name -> provisioning plan (from the co-op optimizer). Missing = no setup. */
        val plans: Map<String, MemberPlan> = emptyMap(),
        /** Non-null for scheduled raids (navigates to the raid tile, respects the window). */
        val raidCode: String? = null,
        val scheduledStartAtMillis: Long? = null,
        val scheduledEndAtMillis: Long? = null,
        val dropStrategies: Map<String, DropStrategy> = emptyMap(),
        val defaultDropStrategy: DropStrategy = DropStrategy.BANK_RAW,
        /** Non-null for a boss spawned by an event (cancelled when the event ends). */
        val eventCode: String? = null,
        /** The event tile; the map cache doesn't know event overlays, so members walk here. */
        val eventMap: EventMap? = null,
    ) : TaskSpec()

    @Serializable @SerialName("event_gather")
    data class EventGather(
        val eventCode: String,
        val resourceCode: String,
        val skill: String,
        val map: EventMap,
        val resourceName: String = resourceCode,
    ) : TaskSpec()

    @Serializable @SerialName("event_npc")
    data class EventNpc(
        val eventCode: String,
        val npcCode: String,
        val map: EventMap,
        val sell: List<ItemQty> = emptyList(),
        val buy: List<ItemQty> = emptyList(),
        val npcName: String = npcCode,
    ) : TaskSpec()

    @Serializable @SerialName("event_fight")
    data class EventFight(
        val eventCode: String,
        val monsterCode: String,
        val map: EventMap,
        val monsterName: String = monsterCode,
        val equip: List<EquipPlan> = emptyList(),
        val utilities: List<UtilityPlan> = emptyList(),
        val dropStrategies: Map<String, DropStrategy> = emptyMap(),
        val defaultDropStrategy: DropStrategy = DropStrategy.BANK_RAW,
        val discardItems: List<String> = emptyList(),
        val keepItems: List<String> = emptyList(),
    ) : TaskSpec()

    /**
     * Today's Seasonal Altar offerings: per category, accept a bracket, source the required
     * items (gather/craft/fight) and complete it. Done when every selected category is
     * completed or skipped, or the day rolls over.
     */
    @Serializable @SerialName("daily_offering")
    data class DailyOffering(
        /** Offering categories to do ("combat", "mining", ...); empty = all of today's. */
        val categories: List<String> = emptyList(),
        /** A specific offering of today's rotation (manual assignment); overrides [categories]. */
        val offeringId: String? = null,
    ) : TaskSpec()

    /**
     * Bring the character's tool kit in line with the tool-kit allocation: bank tools that are
     * assigned elsewhere (or spare copies) and withdraw the assigned tools that are in the bank.
     */
    @Serializable @SerialName("toolkit_sync")
    data object ToolKitSync : TaskSpec()

    /**
     * Sell bank (and inventory) copies of an item on the Grand Exchange. With [buyOrderId] the
     * items go into that buy order only. Otherwise, if [fillBuyOrders], buy orders paying at
     * least [price] are filled first; the rest is listed in sell orders of <= 100. [undercut]:
     * list at 1 gold below the cheapest other listing, never below [price]; else at [price].
     * With [listRemainder] false only buy orders are filled ("fill" from the GE tab), nothing is listed.
     */
    @Serializable @SerialName("ge_sell")
    data class GeSell(
        val itemCode: String,
        val quantity: Int,
        val price: Int,
        val undercut: Boolean = true,
        val fillBuyOrders: Boolean = false,
        val buyOrderId: String? = null,
        val itemName: String = itemCode,
        val listRemainder: Boolean = true,
    ) : TaskSpec()

    /**
     * Buy up to [quantity] from existing GE sell orders at <= [maxPrice] each (cheapest first,
     * or only [orderId]); gold comes from the bank (never below [keepBankGold]), purchases are banked.
     */
    @Serializable @SerialName("ge_buy")
    data class GeBuy(
        val itemCode: String,
        val quantity: Int,
        val maxPrice: Int,
        val orderId: String? = null,
        val itemName: String = itemCode,
        val keepBankGold: Int = 0,
    ) : TaskSpec()

    /** Place a GE buy order (gold from the bank is locked; fills arrive as pending items). */
    @Serializable @SerialName("ge_buy_order")
    data class GeBuyOrder(
        val itemCode: String,
        val quantity: Int,
        val price: Int,
        val itemName: String = itemCode,
    ) : TaskSpec()

    /** Cancel one of the account's GE orders; returned items/gold are banked. */
    @Serializable @SerialName("ge_cancel")
    data class GeCancel(
        val orderId: String,
        val itemCode: String = "",
        val itemName: String = itemCode,
    ) : TaskSpec()

    /** Claim pending items ([pendingIds] empty = all of them) and bank them. */
    @Serializable @SerialName("ge_claim")
    data class GeClaim(val pendingIds: List<String> = emptyList()) : TaskSpec()

    /** The event code if this is an event task (used to stop it when the event ends). */
    fun eventCodeOrNull(): String? = when (this) {
        is EventGather -> eventCode
        is EventNpc -> eventCode
        is EventFight -> eventCode
        is BossFight -> eventCode
        else -> null
    }

    fun toJson(): JsonObject = SpecJson.encodeToJsonElement(serializer(), this).jsonObject

    companion object {
        /** Encodes the class discriminator as "kind" inside the JSON; the DB also stores it in `type`. */
        val SpecJson = Json { ignoreUnknownKeys = true; classDiscriminator = "kind"; encodeDefaults = true }

        fun fromJson(json: JsonObject): TaskSpec = SpecJson.decodeFromJsonElement(serializer(), json)

        private val TYPE_NAMES = mapOf(
            "CampaignRun" to "campaign_run",
            "Gather" to "gather", "Fight" to "fight", "Craft" to "craft", "TaskMaster" to "task_master",
            "BankWithdraw" to "bank_withdraw", "BankRecycle" to "bank_recycle", "BankDelete" to "bank_delete", "BankUse" to "bank_use",
                        "BankExpand" to "bank_expand", "TaskExchange" to "task_exchange",
            "InventoryDeposit" to "inventory_deposit", "InventoryRecycle" to "inventory_recycle",
            "BulkBankWithdraw" to "bulk_bank_withdraw", "BulkInventoryDeposit" to "bulk_inventory_deposit",
            "GoldDeposit" to "gold_deposit", "GoldWithdraw" to "gold_withdraw", "NpcBuy" to "npc_buy",
            "BossFight" to "boss_fight", "EventGather" to "event_gather", "EventNpc" to "event_npc",
            "EventFight" to "event_fight", "DailyOffering" to "daily_offering",
            "ToolKitSync" to "toolkit_sync", "GeSell" to "ge_sell", "GeBuy" to "ge_buy",
            "GeBuyOrder" to "ge_buy_order", "GeCancel" to "ge_cancel", "GeClaim" to "ge_claim",
        )
    }
}

/** Per-member boss/raid provisioning, done once before the first fight. */
@Serializable
data class MemberPlan(
    val equip: List<EquipPlan> = emptyList(),
    val utilities: List<UtilityPlan> = emptyList(),
    /** Potion stacks carried in inventory to refill utility slots mid-loop. */
    val reservePotions: Map<String, Int> = emptyMap(),
    val foodCode: String? = null,
    val foodQuantity: Int = 0,
    /** Items consumed by the dungeon entry transition (e.g. keys). */
    val transitionCosts: Map<String, Int> = emptyMap(),
    /** One spare set of keys for re-entry after a restock trip. */
    val spareKeys: Map<String, Int> = emptyMap(),
    /**
     * Full planned gear (slot -> item), not just the [equip] delta. Provisioning and every resume
     * re-equip any slot that drifted (gathering stat-gear swaps, event fights in between).
     */
    val loadout: Map<String, String> = emptyMap(),
)

/** Where an ephemeral event tile is (the map cache doesn't know about event overlays). */
@Serializable
data class EventMap(val x: Int, val y: Int, val layer: String = "overworld")

@Serializable
data class ItemQty(val code: String, val quantity: Int)

/** One gear slot to fill. [source] is "inventory", "bank" or "craftable". */
@Serializable
data class EquipPlan(val slot: String, val itemCode: String, val source: String)

/** One utility slot to fill. [source] is "inventory" or "bank". */
@Serializable
data class UtilityPlan(val slot: String, val itemCode: String, val quantity: Int, val source: String)

@Serializable
enum class CraftMode {
    /** Craft, recycle for recovered materials, repeat until nothing left. */
    RECYCLE,
    /** Craft a target quantity and deposit to bank. */
    BANK,
}

@Serializable
enum class DropStrategy { COOK_AND_USE, COOK_AND_BANK, BANK_RAW }

/** Gathering gear stat preference: AUTO picks prospecting for valuable rare drops, else wisdom. */
enum class GearFocus { AUTO, PROSPECTING, WISDOM }
