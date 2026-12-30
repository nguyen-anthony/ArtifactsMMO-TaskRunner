package com.artifactsmmo.engine.realtime

import com.artifactsmmo.client.RealtimeMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps the account's achievements current without a restart: newly unlocked achievements can
 * open map tiles (e.g. the Sandwhisper Isle bank) and teleport potions (sandwhisper_potion).
 * Re-reads them on every `achievement_unlocked` realtime message (bursts collapse into one read
 * per [cooldown]) and every [pollInterval] as a fallback for missed frames.
 * [refresh] returns true when the accessible map changed.
 */
class AchievementWatcher(
    private val messages: Flow<RealtimeMessage>,
    private val refresh: suspend () -> Boolean,
    private val log: (String) -> Unit = {},
    private val pollInterval: Duration = 1.hours,
    private val cooldown: Duration = 30.seconds,
    private val settle: Duration = 2.seconds,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            messages.filterIsInstance<RealtimeMessage.AchievementUnlocked>().conflate().collect { m ->
                delay(settle)  // let the API reflect the unlock before re-reading
                if (refresh()) log("Achievement ${m.code.ifEmpty { "?" }} unlocked: map routes and teleport potions updated")
                delay(cooldown)
            }
        }
        scope.launch {
            while (isActive) {
                delay(pollInterval)
                if (refresh()) log("Achievements changed: map routes and teleport potions updated")
            }
        }
    }
}
