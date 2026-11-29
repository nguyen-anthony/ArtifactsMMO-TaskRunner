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
) {
    fun validate() {
        require(levelSpread in 0..20) { "levelSpread must be between 0 and 20" }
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
enum class GoalStatus { COMPLETE, PROPOSED, BLOCKED, WAITING_EVENT, NEEDS_REVIEW, UNKNOWN }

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
