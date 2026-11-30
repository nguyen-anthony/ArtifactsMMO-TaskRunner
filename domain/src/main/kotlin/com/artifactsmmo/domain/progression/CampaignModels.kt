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
)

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
)

@Serializable
data class CampaignExecutionState(val runs: List<CampaignRun> = emptyList())
