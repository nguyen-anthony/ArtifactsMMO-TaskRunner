package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.ProgressionConfig
import com.artifactsmmo.domain.progression.ProgressionState
import com.artifactsmmo.engine.config.TypedConfigs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** On-demand GET-only snapshots. No background producer is installed and no queue is held. */
class ProgressionService(
    private val configs: TypedConfigs,
    private val capture: suspend () -> ProgressionSnapshot,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = 10 * 60_000L,
    private val minimumRefreshMillis: Long = 60_000L,
) {
    private val mutex = Mutex()
    private var snapshot: ProgressionSnapshot? = null
    private var lastAttempt: Long? = null
    private var lastError: String? = null

    suspend fun save(config: ProgressionConfig): ProgressionState = mutex.withLock {
        config.validate()
        snapshot?.characters?.map { it.name }?.toSet()?.let { known ->
            require(listOfNotNull(config.equipmentCrafter, config.leadCook, config.leadAlchemist).all { it in known } &&
                config.excludedCharacters.all { it in known }) { "unknown character in progression configuration" }
        }
        configs.putProgression(config)
        // Uses the current snapshot when fresh; first enable/stale state may trigger a read.
        stateLocked(config)
    }

    suspend fun state(refresh: Boolean = false): ProgressionState = mutex.withLock {
        stateLocked(configs.progression(), refresh)
    }

    private suspend fun stateLocked(config: ProgressionConfig, refresh: Boolean = false): ProgressionState {
        if (!config.enabled) return ProgressionState(config)
        val now = clock()
        val due = snapshot == null || now - snapshot!!.capturedAtMillis >= ttlMillis
        if ((refresh || due) && (lastAttempt == null || now - lastAttempt!! >= minimumRefreshMillis)) {
            lastAttempt = now
            try {
                val fresh = capture()
                // Validate before replacing the last good snapshot; no partial success.
                ProgressionPlanner().plan(fresh, config)
                snapshot = fresh
                lastError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = "Unable to build a complete dry-run snapshot: ${e.message ?: e::class.simpleName}"
            }
        }
        val previous = snapshot
        val plan = try {
            previous?.let { ProgressionPlanner().plan(it, config) }
        } catch (e: IllegalArgumentException) {
            // A changed roster/policy may make an old snapshot unusable. Never expose it as valid.
            lastError = "Cached account snapshot no longer matches campaign policy; refresh current account."
            null
        }
        return ProgressionState(config, plan, lastAttempt, lastError,
            stale = previous != null && (lastError != null || now - previous.capturedAtMillis >= ttlMillis),
            refreshAfterMillis = lastAttempt?.plus(minimumRefreshMillis))
    }
}
