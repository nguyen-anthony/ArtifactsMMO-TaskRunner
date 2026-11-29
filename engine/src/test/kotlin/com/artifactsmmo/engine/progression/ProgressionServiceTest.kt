package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.DataPage
import com.artifactsmmo.domain.progression.ProgressionConfig
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlin.test.*

class ProgressionServiceTest {
    private class Memory : ConfigStore {
        val entries = mutableMapOf<String, MutableMap<String, JsonElement>>()
        override suspend fun list(kind: String) = entries[kind].orEmpty().toMap()
        override suspend fun put(kind: String, key: String, value: JsonElement) { entries.getOrPut(kind) { mutableMapOf() }[key] = value }
        override suspend fun delete(kind: String, key: String) { entries[kind]?.remove(key) }
    }

    @Test fun `disabled campaign performs no upstream reads`() = runTest {
        val service = ProgressionService(TypedConfigs(Memory()), { error("must not fetch") })
        assertNull(service.state(refresh = true).plan)
    }

    @Test fun `role changes use cached snapshot and refresh is throttled`() = runTest {
        val configs = TypedConfigs(Memory())
        configs.putProgression(ProgressionFixtures.config)
        var now = 1_000L
        var reads = 0
        val service = ProgressionService(configs, { reads++; ProgressionFixtures.snapshot().copy(capturedAtMillis = now) }, { now })
        service.state()
        service.state(refresh = true)
        service.save(ProgressionFixtures.config.copy(levelSpread = 3))
        assertEquals(1, reads)
        now += 60_000
        service.state(refresh = true)
        assertEquals(2, reads)
    }

    @Test fun `failed refresh retains last good snapshot marked stale`() = runTest {
        val configs = TypedConfigs(Memory()).also { it.putProgression(ProgressionFixtures.config) }
        var now = 1_000L
        var fail = false
        val service = ProgressionService(configs, {
            if (fail) error("partial read")
            ProgressionFixtures.snapshot().copy(capturedAtMillis = now)
        }, { now })
        val original = service.state().plan
        now += 60_000
        fail = true
        val state = service.state(refresh = true)
        assertEquals(original, state.plan)
        assertTrue(state.stale)
        assertNotNull(state.lastError)
    }

    @Test fun `cancellation propagates instead of producing an error snapshot`() = runTest {
        val configs = TypedConfigs(Memory()).also { it.putProgression(ProgressionFixtures.config) }
        val service = ProgressionService(configs, { throw CancellationException("stop") })
        assertFailsWith<CancellationException> { service.state() }
    }

    @Test fun `empty bank page is valid but truncated pagination fails`() = runTest {
        assertTrue(ProgressionSnapshotReader.completePages<Int> { DataPage(emptyList(), 0, 1, 25, 1) }.isEmpty())
        assertFailsWith<IllegalArgumentException> {
            ProgressionSnapshotReader.completePages<Int> { page -> DataPage(if (page == 1) listOf(1) else emptyList(), 2, page, 1, 2) }
        }
        assertFailsWith<IllegalArgumentException> {
            ProgressionSnapshotReader.completePages<Int> { DataPage(listOf(1), total = 2, page = 1, pages = 1) }
        }
        assertFailsWith<IllegalArgumentException> {
            ProgressionSnapshotReader.completePages<Int> { page -> DataPage(listOf(1), 2, page, 1, 2) }
        }
    }

    @Test fun `invalid policy does not overwrite persisted config`() = runTest {
        val configs = TypedConfigs(Memory()).also { it.putProgression(ProgressionFixtures.config) }
        assertFailsWith<IllegalArgumentException> { configs.putProgression(ProgressionConfig(levelSpread = -1)) }
        assertEquals(ProgressionFixtures.config, configs.progression())
    }

    @Test fun `event deadlines mark cached preview stale even inside ordinary ttl`() = runTest {
        val configs = TypedConfigs(Memory()).also { it.putProgression(ProgressionFixtures.config) }
        var now = 1_000L
        var reads = 0
        val service = ProgressionService(configs, {
            reads++
            ProgressionFixtures.snapshot().copy(capturedAtMillis = now,
                activeEvents = listOf(com.artifactsmmo.domain.progression.ProgressionEventWindow("event", "Event", "ore_rocks", "resource", 2_000)))
        }, { now })
        assertFalse(service.state().stale)
        now = 2_000
        assertTrue(service.state().stale)
        assertEquals(1, reads) // expiration never bypasses the one-minute upstream throttle
    }

    @Test fun `account achievement coverage must match public season definitions`() {
        val first = ProgressionFixtures.achievement("first")
        val second = ProgressionFixtures.achievement("second")
        ProgressionSnapshotReader.validateAchievements(listOf(first, second), listOf(first, second))
        assertFailsWith<IllegalArgumentException> {
            ProgressionSnapshotReader.validateAchievements(listOf(first, second), listOf(first))
        }
        assertFailsWith<IllegalArgumentException> {
            ProgressionSnapshotReader.validateAchievements(listOf(first), listOf(first.copy(points = 100)))
        }
        assertFailsWith<IllegalArgumentException> {
            ProgressionSnapshotReader.validateAchievements(listOf(first), listOf(first.copy(objectives = null)))
        }
    }
}
