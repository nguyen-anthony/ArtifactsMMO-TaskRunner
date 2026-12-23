package com.artifactsmmo.domain.progression

import kotlinx.serialization.Serializable

@Serializable
enum class CampaignStatus { PAUSED, RUNNING, COMPLETED, FAILED }

/** Approval is deliberately separate from enabling the read-only preview. */
@Serializable
data class CampaignStartRequest(
    val goalId: String,
    val character: String,
    val previewCapturedAtMillis: Long,
    val progressUnits: Int = 1,
    val maxActions: Int = 100,
    val acknowledgeExecution: Boolean = false,
    val trainingRecipeCode: String? = null,
    val maxTrainingCrafts: Int = 0,
    val helpers: List<CampaignHelperRequest> = emptyList(),
    /** Ordered prerequisite ladder run by [character] before any root training/achievement action. */
    val stages: List<CampaignStageRequest> = emptyList(),
)

/** kind: "craft" (code = recipe item) or "gather" (code = resource). */
@Serializable
data class CampaignStageRequest(val kind: String, val code: String, val targetLevel: Int, val maxAttempts: Int)

/**
 * Frozen prerequisite stage. Done only when the official skill level reaches [targetLevel];
 * attempts are debited write-ahead and never refunded.
 */
@Serializable
data class CampaignStage(
    val id: String,
    val kind: String,
    val code: String,
    val skill: String,
    val baselineLevel: Int,
    val targetLevel: Int,
    val maxAttempts: Int,
    val attempts: Int = 0,
    val lastLevel: Int? = null,
    val lastXp: Int? = null,
    val pending: Boolean = false,
    val noXpObservations: Int = 0,
)

@Serializable
data class CampaignHelperRequest(
    val character: String, val itemCode: String, val quantity: Int, val maxActions: Int = 50,
    /** Ordered ladder this supplier runs before producing its quota; caps count against [maxActions]. */
    val stages: List<CampaignStageRequest> = emptyList(),
)

@Serializable
enum class CampaignHelperStatus { PENDING, DELIVERED }

/** A write-ahead deposit receipt. Uncertain receipts require fresh inventory AND bank evidence. */
@Serializable
data class CampaignDelivery(val quantity: Int, val inventoryBefore: Int, val bankBefore: Int, val attempt: Int)

@Serializable
data class CampaignHelper(
    val id: String, val character: String, val itemCode: String, val quantity: Int, val maxActions: Int,
    val allowedItems: Set<String>, val allowedResources: Set<String>,
    val taskId: Long? = null,
    val status: CampaignHelperStatus = CampaignHelperStatus.PENDING,
    val deliveredUnits: Int = 0,
    val baselineInventory: Int? = null,
    val actionAttempts: Int = 0,
    val craftAttempts: Int = 0,
    val pendingAction: Boolean = false,
    val pendingDelivery: CampaignDelivery? = null,
    val lastObservation: String? = null,
    val noProgressObservations: Int = 0,
    val materialCommitments: Map<String, Int> = emptyMap(),
    val materialShortages: Map<String, Int> = emptyMap(),
    val stages: List<CampaignStage> = emptyList(),
)

/** Fixed authority for one skill unlock, not an open-ended leveling policy. */
@Serializable
data class CampaignTraining(
    val recipeCode: String,
    val skill: String,
    val baselineLevel: Int,
    val targetLevel: Int,
    val maxCrafts: Int,
    val craftAttempts: Int = 0,
    val lastLevel: Int? = null,
    val lastXp: Int? = null,
    val pendingCraft: Boolean = false,
    val noXpObservations: Int = 0,
)

@Serializable
enum class CampaignPhase { WAITING_HELPERS, PREREQUISITES, SOURCING, TRAINING, OBJECTIVE, VERIFYING, EQUIPPING, RESTING, FIGHTING }

/** Frozen recipe contract; changes require a new approval even within a game patch. */
@Serializable
data class CampaignRecipe(val skill: String, val level: Int, val yield: Int, val ingredients: Map<String, Int>)

/** Persisted before enqueue; action attempts are debited before sending any game action. */
@Serializable
data class CampaignRun(
    val id: String,
    val goalId: String,
    val season: Int,
    val gameVersion: String,
    val achievement: String,
    val objectiveType: String,
    val target: String,
    val objectiveTotal: Int,
    val baselineProgress: Int,
    val targetProgress: Int,
    val character: String,
    val maxActions: Int,
    val allowedItems: Set<String>,
    val allowedResources: Set<String>,
    val createdAtMillis: Long,
    val expiresAtMillis: Long,
    val status: CampaignStatus = CampaignStatus.PAUSED,
    val taskId: Long? = null,
    val actionAttempts: Int = 0,
    val noProgressObservations: Int = 0,
    val lastObservation: String? = null,
    val pendingAction: Boolean = false,
    val reservedItems: Map<String, Int> = emptyMap(),
    val lastProgress: Int? = null,
    val message: String = "Approved, paused. Resume explicitly to permit game actions.",
    val rootYield: Int = 1,
    val rootCraftAttempts: Int = 0,
    val training: CampaignTraining? = null,
    val phase: CampaignPhase = CampaignPhase.SOURCING,
    val recipes: Map<String, CampaignRecipe> = emptyMap(),
    /** Remaining bank-backed bill, not promised output. Inactive work retains intent only. */
    val materialCommitments: Map<String, Int> = emptyMap(),
    val materialShortages: Map<String, Int> = emptyMap(),
    val helpers: List<CampaignHelper> = emptyList(),
    val campaignId: String? = null,
    val stages: List<CampaignStage> = emptyList(),
    val combat: CampaignCombat? = null,
)

/**
 * Solo combat authority for one ordinary monster. The loadout is chosen once from owned gear
 * and frozen; every fight re-checks the predicted win rate at full HP. One loss stops the plan.
 */
@Serializable
data class CampaignCombat(
    val monster: String,
    val minWinRate: Double,
    /** Stop when this many won fights pass without official progress (drop luck bound). */
    val maxFightsWithoutProgress: Int,
    val loadout: Map<String, String>? = null,
    val predictedWinRate: Double? = null,
    val fights: Int = 0,
    val fightsSinceProgress: Int = 0,
    val pendingFight: Boolean = false,
)

@Serializable
data class CampaignExecutionState(
    val runs: List<CampaignRun> = emptyList(),
    val campaigns: List<MultiGoalCampaign> = emptyList(),
)

/** A finite set of frozen slices, not permission to generate more work. */
@Serializable
data class MultiGoalStartRequest(
    val slices: List<CampaignStartRequest>,
    val maxActions: Int,
    val acknowledgeExecution: Boolean = false,
)

@Serializable
data class MultiGoalCampaign(
    val id: String,
    val runIds: List<String>,
    val maxActions: Int,
    val createdAtMillis: Long,
    val expiresAtMillis: Long,
    val status: CampaignStatus = CampaignStatus.PAUSED,
    val actionAttempts: Int = 0,
    val activeRunId: String? = null,
    /** Written before enqueue. A missing link after this marker is never retried. */
    val startedRunIds: Set<String> = emptySet(),
    val waitingChecks: Int = 0,
    val message: String = "Approved fixed objective slices, paused. Resume explicitly to permit scheduling and game actions.",
)
