package com.artifactsmmo.client.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MyDetails(
    val username: String,
    val email: String? = null,
    val status: String? = null,
    /** True when the account has an active membership (required for the sandbox server and simulations). */
    val member: Boolean = false,
    @SerialName("member_expiration") val memberExpiration: String? = null,
    @SerialName("subscription_end") val subscriptionEnd: String? = null,
    val gems: Int = 0,
    val uid: String? = null,
    @SerialName("achievements_points") val achievementsPoints: Int = 0,
    @SerialName("created_at") val createdAt: String? = null
)

/**
 * A single achievement entry returned by GET /accounts/{username}/achievements.
 * Access checks use [code]/[completedAt]; progression also retains objectives and rewards.
 */
@Serializable
data class Achievement(
    val code: String,
    /** Non-null when the achievement has been completed. */
    @SerialName("completed_at") val completedAt: String? = null,
    val name: String = code,
    val description: String = "",
    val points: Int? = null,
    /** Null means an incomplete/older response, not an achievement with no objectives. */
    val objectives: List<AchievementObjective>? = null,
    val rewards: AchievementRewards? = null,
) {
    val isCompleted: Boolean get() = completedAt != null
}

@Serializable
data class AchievementObjective(
    val type: String,
    val target: String? = null,
    val total: Int,
    /** Missing progress must not be mistaken for a known zero. */
    val progress: Int? = null,
)

@Serializable
data class AchievementRewards(val gold: Int = 0, val items: List<SimpleItem>? = null)

@Serializable
data class GameStatus(val version: String, val season: GameSeason)

@Serializable
data class GameSeason(val number: Int, val name: String)
