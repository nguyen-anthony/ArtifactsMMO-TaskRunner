package com.artifactsmmo.domain.progression

import kotlinx.serialization.Serializable

/** Persisted in config_entries, kind=progression, key=default. There is no execution switch. */
@Serializable
data class ProgressionConfig(
    val enabled: Boolean = false,
    val equipmentCrafter: String? = null,
    val leadCook: String? = null,
    val leadAlchemist: String? = null,
    val excludedCharacters: Set<String> = emptySet(),
    val levelSpread: Int = 5,
    /** Minimum predicted win rate (at full HP) before any automated solo fight. */
    val minWinRate: Double = 0.95,
) {
    fun validate() {
        require(levelSpread in 0..20) { "levelSpread must be between 0 and 20" }
        require(minWinRate in 0.8..1.0) { "minWinRate must be between 0.8 and 1.0" }
        require(listOfNotNull(equipmentCrafter, leadCook, leadAlchemist).all { it.isNotBlank() }) {
            "role assignments must be a character name or null"
        }
        require(excludedCharacters.none { it.isBlank() }) { "excluded character names must not be blank" }
        require(listOfNotNull(equipmentCrafter, leadCook, leadAlchemist).none { it in excludedCharacters }) {
            "a role holder cannot also be excluded"
        }
    }
}

@Serializable
data class ProgressionCharacter(
    val name: String,
    val levels: Map<String, Int>,
    val xp: Map<String, Int> = emptyMap(),
    val inventory: Map<String, Int> = emptyMap(),
    val equipped: Map<String, Int> = emptyMap(),
    val enabled: Boolean = true,
    val allowedTypes: Set<String>? = null,
    val currentTaskId: Long? = null,
    val currentTaskType: String? = null,
    val currentTaskPriority: Int? = null,
)

@Serializable
enum class GoalStatus { COMPLETE, PROPOSED, BLOCKED, WAITING_EVENT, WAITING_WORK, NEEDS_REVIEW, UNKNOWN }

@Serializable
enum class ProgressionBlocker { ROLE, SKILL, MATERIALS, EXISTING_WORK, CHARACTER_ALLOCATION, EVENT, SAFETY_REVIEW, UNKNOWN_DATA }

/** A bounded batch requirement, not a reservation or predicted future inventory. */
@Serializable
data class ProgressionMaterial(
    val code: String,
    val required: Int,
    val bankAvailable: Int,
    val inventoryAvailable: Int,
    val bankReserved: Int,
    val shortage: Int,
    val pending: Int = 0,
    val producingTaskIds: List<Long> = emptyList(),
    val consumingTaskIds: List<Long> = emptyList(),
)

@Serializable
data class ProgressionDependency(
    val action: String,
    val code: String,
    val quantity: Int? = null,
    val skill: String? = null,
    val targetLevel: Int? = null,
    val detail: String,
)

/** Existing work is observational only; its output is never added to stock or lifetime credit. */
@Serializable
data class ProgressionExistingWork(
    val taskId: Long,
    val type: String,
    val source: String,
    val status: String,
    val priority: Int,
    val character: String? = null,
    val code: String? = null,
    val notBeforeMillis: Long? = null,
    val expiresAtMillis: Long? = null,
    val understood: Boolean = true,
)

@Serializable
data class ProgressionOfferingPreview(
    val character: String,
    val date: String,
    val expiresAtMillis: Long,
    val category: String,
    val offeringId: String,
    val accepted: Boolean,
    val status: GoalStatus,
    val material: ProgressionMaterial,
    val favorType: String,
    val favorCode: String,
    val goalIds: List<String> = emptyList(),
    val existingTaskIds: List<Long> = emptyList(),
    val detail: String,
)

@Serializable
data class ProgressionEventWindow(
    val code: String,
    val name: String,
    val contentCode: String,
    val contentType: String,
    val expiresAtMillis: Long? = null,
)

/** One official objective, not an inventory target. Stock is shown separately. */
@Serializable
data class ProgressionGoal(
    val id: String,
    val achievementCode: String,
    val achievementName: String,
    val points: Int,
    val type: String,
    val target: String? = null,
    val total: Int,
    val progress: Int? = null,
    val remaining: Int? = null,
    val owned: Int = 0,
    val status: GoalStatus,
    val detail: String,
    val blockers: List<ProgressionBlocker> = emptyList(),
    val materials: List<ProgressionMaterial> = emptyList(),
    val dependencies: List<ProgressionDependency> = emptyList(),
    val existingTaskIds: List<Long> = emptyList(),
    val materialCharacter: String? = null,
    val ladder: ProgressionLadder? = null,
)

/** Suggested, editable prerequisite ladder. A preview only; approval re-validates everything. */
@Serializable
data class ProgressionLadder(
    val character: String,
    val stages: List<ProgressionLadderStage>,
    /** False when the chain exceeds one slice's limits or lacks an eligible recipe/resource. */
    val complete: Boolean,
    val notes: List<String> = emptyList(),
    /** Suggested suppliers that train and hand off inputs; the user may pick any listed candidate. */
    val suppliers: List<ProgressionSupplierLadder> = emptyList(),
)

/** One supplier hand-off: train [stages], then deposit [quantity] [itemCode]. */
@Serializable
data class ProgressionSupplierLadder(
    val character: String,
    val itemCode: String,
    val quantity: Int,
    val maxActions: Int,
    val stages: List<ProgressionLadderStage>,
    /** Qualified alternatives (including [character]) with their own suggested stages. */
    val candidates: List<ProgressionSupplierCandidate> = emptyList(),
    val reason: String = "",
)

@Serializable
data class ProgressionSupplierCandidate(
    val character: String,
    val stages: List<ProgressionLadderStage>,
    val trainingLevels: Int,
    val idle: Boolean,
)

@Serializable
data class ProgressionLadderStage(
    val kind: String,
    val code: String,
    val skill: String,
    val fromLevel: Int,
    val targetLevel: Int,
    val maxAttempts: Int,
)

/** A proposal only: intentionally not a NewTask and never accepted by queue producers. */
@Serializable
data class ProgressionRecommendation(
    val character: String? = null,
    val action: String,
    val code: String,
    val skill: String? = null,
    val quantity: Int? = null,
    val targetLevel: Int? = null,
    val goalIds: List<String> = emptyList(),
    val reason: String,
    val prerequisites: List<String> = emptyList(),
    val priority: Int = 30,
    val status: GoalStatus = GoalStatus.PROPOSED,
    /** Quantity target for random-yield work; resource/monster code alone is not its unit. */
    val quantityTarget: String? = null,
    val materials: List<ProgressionMaterial> = emptyList(),
    val existingTaskIds: List<Long> = emptyList(),
    val blockers: List<ProgressionBlocker> = emptyList(),
    /** Distinguishes lifetime action objectives from stock acquisition using the same content. */
    val requiresActionCredit: Boolean = false,
)

@Serializable
data class ProgressionPlan(
    val computedAtMillis: Long,
    val seasonNumber: Int,
    val seasonName: String,
    val gameVersion: String,
    val points: Int,
    val totalPoints: Int,
    val completedAchievements: Int,
    val totalAchievements: Int,
    val finished: Boolean,
    val characters: List<ProgressionCharacter>,
    val goals: List<ProgressionGoal>,
    val recommendations: List<ProgressionRecommendation>,
    val bankSlots: Int,
    val bankUsedSlots: Int,
    val bankGold: Int,
    val nextExpansionCost: Int,
    val warnings: List<String> = emptyList(),
    val mode: String = "dry_run",
    val existingWork: List<ProgressionExistingWork> = emptyList(),
    val queueCoverageComplete: Boolean = true,
    val offerings: List<ProgressionOfferingPreview> = emptyList(),
    val activeEvents: List<ProgressionEventWindow> = emptyList(),
)

@Serializable
data class ProgressionState(
    val config: ProgressionConfig,
    val plan: ProgressionPlan? = null,
    val lastAttemptAtMillis: Long? = null,
    val lastError: String? = null,
    val stale: Boolean = false,
    val refreshAfterMillis: Long? = null,
)
