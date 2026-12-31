package com.artifactsmmo.domain.queue

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Lifecycle of a row in the `tasks` table.
 *
 * pending ──claim──▶ claimed ──start──▶ running ──▶ completed | failed
 *    ▲                                      │
 *    └──────────── resume ◀── suspended ◀───┘ (preempted by higher priority)
 *
 * cancelled can be reached from any non-terminal state.
 */
@Serializable
enum class TaskStatus {
    @SerialName("pending") PENDING,
    @SerialName("claimed") CLAIMED,
    @SerialName("running") RUNNING,
    @SerialName("suspended") SUSPENDED,
    @SerialName("completed") COMPLETED,
    @SerialName("failed") FAILED,
    @SerialName("cancelled") CANCELLED;

    val dbValue: String get() = name.lowercase()
    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromDb(value: String): TaskStatus = valueOf(value.uppercase())
    }
}

/** Who created the task. Also drives the default priority. */
@Serializable
enum class TaskSource(val defaultPriority: Int) {
    @SerialName("raid") RAID(90),
    @SerialName("event") EVENT(80),
    @SerialName("manual") MANUAL(50),
    @SerialName("schedule") SCHEDULE(30),
    /** Per-character default/filler task; runs only when nothing else matches. */
    @SerialName("filler") FILLER(10),
    @SerialName("system") SYSTEM(50);

    val dbValue: String get() = name.lowercase()

    companion object {
        fun fromDb(value: String): TaskSource = valueOf(value.uppercase())
    }
}

/**
 * Role of a task inside a multi-character group (boss fight / raid).
 *
 * The ArtifactsMMO fight endpoint is called by exactly one character (the initiator), with the
 * other characters named in the request body as `participants`. So a group is modelled as:
 *   - one parent row (role = GROUP) that owns the shared spec and the formed member list,
 *   - one INITIATOR slot row, and
 *   - N-1 PARTICIPANT slot rows.
 * Slots are claimed like normal tasks; once every slot is claimed the group is "formed" and the
 * initiator learns the participant names from the parent. See `GroupCoordinator` in engine.
 */
@Serializable
enum class GroupRole {
    @SerialName("solo") SOLO,
    @SerialName("group") GROUP,
    @SerialName("initiator") INITIATOR,
    @SerialName("participant") PARTICIPANT;

    val dbValue: String get() = name.lowercase()

    companion object {
        fun fromDb(value: String): GroupRole = valueOf(value.uppercase())
    }
}

/**
 * Eligibility rules for unassigned tasks. Evaluated in Kotlin against the worker's cached
 * character state (SQL only does the coarse filtering: status, not_before, assignment).
 */
@Serializable
data class TaskRequirements(
    /** Skill name -> minimum level, e.g. {"mining": 20}. "combat" means character level. */
    val minSkillLevels: Map<String, Int> = emptyMap(),
    val minFreeInventorySlots: Int = 0,
    /** If non-empty, only these characters may claim the task. */
    val allowedCharacters: Set<String> = emptySet(),
)

/** When a repeating task should be considered done. Null on the task = run until cancelled. */
@Serializable
sealed class StopCondition {
    @Serializable @SerialName("count")
    data class Count(val target: Int) : StopCondition()

    @Serializable @SerialName("skill_level")
    data class SkillLevel(val skill: String, val level: Int) : StopCondition()

    @Serializable @SerialName("until")
    data class Until(val epochMillis: Long) : StopCondition()
}

/** A row of the `tasks` table as seen by the engine/server. */
@Serializable
data class QueuedTask(
    val id: Long,
    val type: String,
    /** Serialized TaskSpec (shape depends on [type]). */
    val spec: JsonObject,
    val priority: Int,
    val source: TaskSource,
    val status: TaskStatus,
    val assignedCharacter: String? = null,
    val claimedBy: String? = null,
    val requirements: TaskRequirements = TaskRequirements(),
    val stopCondition: StopCondition? = null,
    val groupId: Long? = null,
    val groupRole: GroupRole = GroupRole.SOLO,
    val checkpoint: JsonObject? = null,
    val dedupeKey: String? = null,
    val notBeforeMillis: Long? = null,
    val expiresAtMillis: Long? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
)

/** Input for inserting a solo task. */
@Serializable
data class NewTask(
    val type: String,
    val spec: JsonObject,
    val source: TaskSource = TaskSource.MANUAL,
    val priority: Int = source.defaultPriority,
    val assignedCharacter: String? = null,
    val requirements: TaskRequirements = TaskRequirements(),
    val stopCondition: StopCondition? = null,
    /** While a task with this key is live, inserting another with the same key is a no-op. */
    val dedupeKey: String? = null,
    val notBeforeMillis: Long? = null,
    val expiresAtMillis: Long? = null,
)

/**
 * One member slot of a multi-character group. The first slot passed to `enqueueGroup`
 * becomes the INITIATOR (the character that calls the fight endpoint); the rest are
 * PARTICIPANTS. A null [assignedCharacter] means any eligible character may take it.
 */
@Serializable
data class GroupSlot(
    val assignedCharacter: String? = null,
    val requirements: TaskRequirements = TaskRequirements(),
)

/** Snapshot of a group: the parent row plus every slot row. */
@Serializable
data class GroupState(val parent: QueuedTask, val slots: List<QueuedTask>) {
    val initiator: QueuedTask? get() = slots.firstOrNull { it.groupRole == GroupRole.INITIATOR }
    val participants: List<QueuedTask> get() = slots.filter { it.groupRole == GroupRole.PARTICIPANT }

    /** Every slot has a character: the initiator may start the fight. */
    val isFormed: Boolean
        get() = slots.isNotEmpty() && slots.all {
            it.claimedBy != null && (it.status == TaskStatus.CLAIMED || it.status == TaskStatus.RUNNING)
        }

    /** Names to pass as `participants` in the initiator's fight request. */
    val participantNames: List<String> get() = participants.mapNotNull { it.claimedBy }
}

/** A row of `task_events`. */
@Serializable
data class TaskEvent(
    val id: Long,
    val taskId: Long,
    val character: String?,
    val kind: String,
    val message: String?,
    val data: JsonObject?,
    val createdAtMillis: Long,
)

/**
 * A user edit to an unfinished task (and its whole group). Null fields stay as they are;
 * [clearStopCondition] removes the stop condition.
 */
@Serializable
data class TaskEdit(
    val priority: Int? = null,
    val stopCondition: StopCondition? = null,
    val clearStopCondition: Boolean = false,
) {
    fun isEmpty() = priority == null && stopCondition == null && !clearStopCondition

    /** "priority 50 -> 80; stop count 2000 -> 3000" for the task history. */
    fun describe(before: QueuedTask): String = buildList {
        if (priority != null && priority != before.priority) add("priority ${before.priority} -> $priority")
        if (stopCondition != null && stopCondition != before.stopCondition) add("stop ${label(before.stopCondition)} -> ${label(stopCondition)}")
        if (clearStopCondition && before.stopCondition != null) add("stop ${label(before.stopCondition)} -> none")
    }.joinToString("; ").ifEmpty { "no change" }

    fun applyTo(t: QueuedTask): QueuedTask = t.copy(
        priority = priority ?: t.priority,
        stopCondition = if (clearStopCondition) null else stopCondition ?: t.stopCondition,
    )

    companion object {
        fun label(s: StopCondition?): String = when (s) {
            null -> "none"
            is StopCondition.Count -> "count ${s.target}"
            is StopCondition.SkillLevel -> "${s.skill} level ${s.level}"
            is StopCondition.Until -> "until ${java.time.Instant.ofEpochMilli(s.epochMillis)}"
        }
    }
}

/** Filter for listing tasks in the UI/API. */
data class TaskFilter(
    val statuses: Set<TaskStatus> = emptySet(),
    val character: String? = null,
    val source: TaskSource? = null,
    val limit: Int = 100,
)
