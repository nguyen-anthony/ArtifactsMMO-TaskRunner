package com.artifactsmmo.engine.config

import com.artifactsmmo.core.task.BankThreshold
import com.artifactsmmo.core.task.CleanupConfig
import com.artifactsmmo.core.task.DiscardConfig
import com.artifactsmmo.core.task.EventConfig
import com.artifactsmmo.core.task.FoodConfig
import com.artifactsmmo.core.task.GeConfig
import com.artifactsmmo.core.task.GearFocusConfig
import com.artifactsmmo.core.task.OfferingConfig
import com.artifactsmmo.core.task.RaidConfig
import com.artifactsmmo.core.task.SharedGearConfig
import com.artifactsmmo.core.task.TaskMasterConfig
import com.artifactsmmo.core.task.TaskMasterGeSpend
import com.artifactsmmo.core.task.ThresholdSettings
import com.artifactsmmo.core.task.ToolKitConfig
import com.artifactsmmo.domain.progression.ProgressionConfig
import com.artifactsmmo.domain.progression.CampaignExecutionState
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Key/value config documents (the `config_entries` table). Replaces event_config.json and
 * raid_config.json. [kind] groups documents, e.g. "event" keyed by event code.
 */
interface ConfigStore {
    suspend fun list(kind: String): Map<String, JsonElement>
    suspend fun put(kind: String, key: String, value: JsonElement)
    suspend fun delete(kind: String, key: String)
}

object ConfigKinds {
    const val EVENT = "event"
    const val RAID = "raid"
    const val OFFERING = "offering"
    const val TOOLKIT = "toolkit"
    const val THRESHOLD = "threshold"
    const val THRESHOLD_SETTINGS = "threshold_settings"
    const val GEAR_FOCUS = "gear_focus"
    const val FOOD = "food"
    const val CLEANUP = "cleanup"
    const val GE = "ge"
    const val TASK_MASTER = "task_master"
    const val TASK_MASTER_GE_SPEND = "task_master_ge_spend"
    const val DISCARD = "discard"
    const val SHARED_GEAR = "shared_gear"
    const val PROGRESSION = "progression"
    const val PROGRESSION_EXECUTION = "progression_execution"
}

private val configJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Typed access to the documents the engine understands. */
class TypedConfigs(private val store: ConfigStore) {
    suspend fun campaignExecution(): CampaignExecutionState = store.list(ConfigKinds.PROGRESSION_EXECUTION)["default"]
        ?.let { configJson.decodeFromJsonElement(CampaignExecutionState.serializer(), it) } ?: CampaignExecutionState()

    suspend fun putCampaignExecution(state: CampaignExecutionState) = store.put(ConfigKinds.PROGRESSION_EXECUTION,
        "default", configJson.encodeToJsonElement(CampaignExecutionState.serializer(), state))
    /** Unlike optional legacy settings, malformed campaign policy fails closed. */
    suspend fun progression(): ProgressionConfig = store.list(ConfigKinds.PROGRESSION)["default"]
        ?.let { configJson.decodeFromJsonElement(ProgressionConfig.serializer(), it).also(ProgressionConfig::validate) }
        ?: ProgressionConfig()

    suspend fun putProgression(c: ProgressionConfig) {
        c.validate()
        store.put(ConfigKinds.PROGRESSION, "default", configJson.encodeToJsonElement(ProgressionConfig.serializer(), c))
    }
    suspend fun events(): List<EventConfig> = decodeAll(ConfigKinds.EVENT, EventConfig.serializer())
    suspend fun raids(): List<RaidConfig> = decodeAll(ConfigKinds.RAID, RaidConfig.serializer())
    suspend fun offerings(): List<OfferingConfig> = decodeAll(ConfigKinds.OFFERING, OfferingConfig.serializer())

    /** Gold spent by the Task Master GE shortcut (write-ahead, survives restarts). */
    suspend fun taskMasterGeSpend(): TaskMasterGeSpend =
        store.list(ConfigKinds.TASK_MASTER_GE_SPEND)["default"]
            ?.let { runCatching { configJson.decodeFromJsonElement(TaskMasterGeSpend.serializer(), it) }.getOrNull() }
            ?: TaskMasterGeSpend()
    suspend fun putTaskMasterGeSpend(s: TaskMasterGeSpend) =
        store.put(ConfigKinds.TASK_MASTER_GE_SPEND, "default", configJson.encodeToJsonElement(TaskMasterGeSpend.serializer(), s))

    /** The tool kit document; defaults when missing or unreadable. */
    suspend fun toolKit(): ToolKitConfig =
        store.list(ConfigKinds.TOOLKIT)[ToolKitConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(ToolKitConfig.serializer(), it) }.getOrNull() }
            ?: ToolKitConfig()

    suspend fun putToolKit(c: ToolKitConfig) =
        store.put(ConfigKinds.TOOLKIT, ToolKitConfig.KEY, configJson.encodeToJsonElement(ToolKitConfig.serializer(), c))

    suspend fun thresholds(): List<BankThreshold> =
        decodeAll(ConfigKinds.THRESHOLD, BankThreshold.serializer()).sortedBy { it.itemCode }

    suspend fun putThreshold(t: BankThreshold) =
        store.put(ConfigKinds.THRESHOLD, t.itemCode, configJson.encodeToJsonElement(BankThreshold.serializer(), t))

    suspend fun deleteThreshold(itemCode: String) = store.delete(ConfigKinds.THRESHOLD, itemCode)

    /** Threshold settings; defaults when missing or unreadable. */
    suspend fun thresholdSettings(): ThresholdSettings =
        store.list(ConfigKinds.THRESHOLD_SETTINGS)[ThresholdSettings.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(ThresholdSettings.serializer(), it) }.getOrNull() }
            ?: ThresholdSettings()

    suspend fun putThresholdSettings(s: ThresholdSettings) =
        store.put(ConfigKinds.THRESHOLD_SETTINGS, ThresholdSettings.KEY, configJson.encodeToJsonElement(ThresholdSettings.serializer(), s))

    /** Gathering gear focus settings; defaults when missing or unreadable. */
    suspend fun gearFocus(): GearFocusConfig =
        store.list(ConfigKinds.GEAR_FOCUS)[GearFocusConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(GearFocusConfig.serializer(), it) }.getOrNull() }
            ?: GearFocusConfig()

    suspend fun putGearFocus(c: GearFocusConfig) =
        store.put(ConfigKinds.GEAR_FOCUS, GearFocusConfig.KEY, configJson.encodeToJsonElement(GearFocusConfig.serializer(), c))

    /** Task Master item-task skip list; defaults when missing or unreadable. */
    suspend fun taskMaster(): TaskMasterConfig =
        store.list(ConfigKinds.TASK_MASTER)[TaskMasterConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(TaskMasterConfig.serializer(), it) }.getOrNull() }
            ?: TaskMasterConfig()

    suspend fun putTaskMaster(c: TaskMasterConfig) =
        store.put(ConfigKinds.TASK_MASTER, TaskMasterConfig.KEY, configJson.encodeToJsonElement(TaskMasterConfig.serializer(), c.sanitized()))

    /** Account drop discard list; defaults (empty) when missing or unreadable. */
    suspend fun discard(): DiscardConfig =
        store.list(ConfigKinds.DISCARD)[DiscardConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(DiscardConfig.serializer(), it) }.getOrNull() }
            ?: DiscardConfig()

    suspend fun putDiscard(c: DiscardConfig) =
        store.put(ConfigKinds.DISCARD, DiscardConfig.KEY, configJson.encodeToJsonElement(DiscardConfig.serializer(), c.sanitized()))

    /** Shared combat gear (runes) settings; defaults when missing or unreadable. */
    suspend fun sharedGear(): SharedGearConfig =
        store.list(ConfigKinds.SHARED_GEAR)[SharedGearConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(SharedGearConfig.serializer(), it) }.getOrNull() }
            ?: SharedGearConfig()

    suspend fun putSharedGear(c: SharedGearConfig) =
        store.put(ConfigKinds.SHARED_GEAR, SharedGearConfig.KEY, configJson.encodeToJsonElement(SharedGearConfig.serializer(), c.sanitized()))

    /** Fight food settings; defaults when missing or unreadable. */
    suspend fun food(): FoodConfig =
        store.list(ConfigKinds.FOOD)[FoodConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(FoodConfig.serializer(), it) }.getOrNull() }
            ?: FoodConfig()

    suspend fun putFood(c: FoodConfig) =
        store.put(ConfigKinds.FOOD, FoodConfig.KEY, configJson.encodeToJsonElement(FoodConfig.serializer(), c.sanitized()))

    /** Bank cleanup settings; defaults when missing or unreadable. */
    suspend fun cleanup(): CleanupConfig =
        store.list(ConfigKinds.CLEANUP)[CleanupConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(CleanupConfig.serializer(), it) }.getOrNull() }
            ?: CleanupConfig()

    suspend fun putCleanup(c: CleanupConfig) =
        store.put(ConfigKinds.CLEANUP, CleanupConfig.KEY, configJson.encodeToJsonElement(CleanupConfig.serializer(), c.sanitized()))

    /** Grand Exchange automation; defaults when missing or unreadable. */
    suspend fun ge(): GeConfig =
        store.list(ConfigKinds.GE)[GeConfig.KEY]
            ?.let { runCatching { configJson.decodeFromJsonElement(GeConfig.serializer(), it) }.getOrNull() }
            ?: GeConfig()

    suspend fun putGe(c: GeConfig) =
        store.put(ConfigKinds.GE, GeConfig.KEY, configJson.encodeToJsonElement(GeConfig.serializer(), c.sanitized()))

    suspend fun putOffering(c: OfferingConfig) =
        store.put(ConfigKinds.OFFERING, c.character, configJson.encodeToJsonElement(OfferingConfig.serializer(), c))

    suspend fun putEvent(c: EventConfig) =
        store.put(ConfigKinds.EVENT, c.eventCode, configJson.encodeToJsonElement(EventConfig.serializer(), c))

    suspend fun putRaid(c: RaidConfig) =
        store.put(ConfigKinds.RAID, c.raidCode, configJson.encodeToJsonElement(RaidConfig.serializer(), c))

    private suspend fun <T> decodeAll(kind: String, s: KSerializer<T>): List<T> =
        store.list(kind).values.mapNotNull { runCatching { configJson.decodeFromJsonElement(s, it) }.getOrNull() }
}
