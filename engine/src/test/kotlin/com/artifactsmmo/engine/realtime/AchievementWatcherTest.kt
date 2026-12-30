package com.artifactsmmo.engine.realtime

import com.artifactsmmo.client.RealtimeMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AchievementWatcherTest {
    @Test
    fun unlockMessagesAndPollingRefreshAchievements() = runTest {
        val messages = MutableSharedFlow<RealtimeMessage>(extraBufferCapacity = 16)
        var refreshes = 0
        val logs = mutableListOf<String>()
        AchievementWatcher(messages, refresh = { refreshes++; true }, log = { logs += it }).start(backgroundScope)
        runCurrent()

        messages.emit(RealtimeMessage.Unknown)
        messages.emit(RealtimeMessage.AchievementUnlocked("secure_the_island"))
        advanceTimeBy(3.seconds.inWholeMilliseconds)
        assertEquals(1, refreshes, "unlock re-reads achievements after settling; other messages ignored")
        assertEquals(true, logs.single().contains("secure_the_island"))

        // A burst during the cooldown collapses into one more read.
        repeat(3) { messages.emit(RealtimeMessage.AchievementUnlocked("x$it")) }
        advanceTimeBy(40.seconds.inWholeMilliseconds)
        assertEquals(2, refreshes)

        advanceTimeBy(1.hours.inWholeMilliseconds)
        assertEquals(3, refreshes, "hourly fallback poll")
    }
}
