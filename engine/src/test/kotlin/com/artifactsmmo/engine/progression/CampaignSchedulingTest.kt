package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.Item
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.queue.TaskQueue
import com.artifactsmmo.engine.worker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.test.*

class CampaignSchedulingTest {
    private class Harness {
        var now = 1_000L
        var persisted: ((String, JsonElement) -> Unit)? = null
        val configs = TypedConfigs(object : ConfigStore {
            private val entries = mutableMapOf<String, MutableMap<String, JsonElement>>()
            override suspend fun list(kind: String) = entries[kind].orEmpty().toMap()
            override suspend fun put(kind: String, key: String, value: JsonElement) {
                entries.getOrPut(kind) { mutableMapOf() }[key] = value
                persisted?.invoke(kind, value)
            }
            override suspend fun delete(kind: String, key: String) { entries[kind]?.remove(key) }
        })
        val queue = FakeTaskQueue { now }
        var failCapture = false
        var snapshot = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement("a"), ProgressionFixtures.achievement("b"), ProgressionFixtures.achievement("c")),
            items = listOf(Item("Ore", "ore", 1, "resource", "", "", tradeable = true)))
        suspend fun capture(): ProgressionSnapshot {
            check(!failCapture)
            return snapshot.copy(queuedTasks = queue.list(), campaignRuns = configs.campaignExecution().runs)
        }
        fun controller(tasks: TaskQueue = queue) = CampaignController(configs, tasks, { capture() }, { now })
        var controller = controller()
        suspend fun approve(budget: Int = 6): MultiGoalCampaign {
            configs.putProgression(ProgressionFixtures.config)
            val slices = ProgressionPlanner().plan(snapshot, ProgressionFixtures.config).goals.map {
                CampaignStartRequest(it.id, "crafter", now, progressUnits = 1, maxActions = 3, acknowledgeExecution = true)
            }
            return controller.approveMulti(MultiGoalStartRequest(slices, budget, true)).campaigns.last()
        }
        suspend fun active(): CampaignRun {
            val state = configs.campaignExecution()
            return state.runs.single { it.id == state.campaigns.last().activeRunId }
        }
        suspend fun task(run: CampaignRun) = queue.get(requireNotNull(run.taskId))!!
        fun progress(achievement: String, progress: Int) {
            snapshot = snapshot.copy(achievements = snapshot.achievements.map { a ->
                if (a.code != achievement) a else a.copy(objectives = a.objectives!!.map { it.copy(progress = progress) })
            })
        }
        suspend fun complete(run: CampaignRun) {
            progress(run.achievement, run.targetProgress)
            controller.finish(run.id, true, "Official progress verified")
            queue.complete(run.taskId!!, "complete")
        }
    }

    @Test fun `approval and GET are passive with one global approval and no child-control escape`() = runTest {
        val h = Harness()
        val campaign = h.approve()
        assertTrue(h.queue.list().isEmpty())
        h.controller.tick()
        assertEquals(CampaignStatus.PAUSED, h.controller.state().campaigns.single().status)
        assertTrue(h.queue.list().isEmpty())
        val future = h.controller.state().runs.first()
        assertFailsWith<IllegalArgumentException> { h.controller.resume(future.id) }
        assertFailsWith<IllegalArgumentException> { h.controller.pause(future.id) }
        assertFailsWith<IllegalArgumentException> { h.controller.stop(future.id) }
        assertFailsWith<IllegalArgumentException> { h.approve() }
        h.controller.controlMulti(campaign.id, "resume")
        assertTrue(h.queue.list().isEmpty(), "Resume does not enqueue through a read endpoint")
        h.controller.tick()
        assertEquals(1, h.queue.list().size)
        val active = h.active()
        assertTrue(h.controller.allowed(h.task(active)))
        assertFalse(h.controller.allowed(h.task(active).copy(id = 1234)))
        assertFalse(h.controller.allowed(h.task(active).copy(priority = 100)))
        h.controller.controlMulti(campaign.id, "pause")
        assertFalse(h.controller.allowed(h.task(active)))
        h.controller = h.controller()
        h.controller.tick()
        assertEquals(1, h.queue.list().size)
        h.controller.controlMulti(campaign.id, "resume")
        assertTrue(h.controller.allowed(h.task(active)))
        val manualSpec = TaskSpec.Gather("mining", "unrelated")
        val manual = h.queue.enqueue(NewTask(manualSpec.typeName, manualSpec.toJson(), TaskSource.MANUAL))!!
        h.controller.controlMulti(campaign.id, "stop")
        assertEquals(TaskStatus.CANCELLED, h.task(active).status)
        assertEquals(TaskStatus.PENDING, h.queue.get(manual.id)?.status)
        assertTrue(h.controller.allowed(manual))
        assertFailsWith<IllegalArgumentException> { h.controller.controlMulti(campaign.id, "resume") }
    }

    @Test fun `handoff waits for queue finalization and freshly skips progress earned elsewhere without refilling budgets`() = runTest {
        val h = Harness()
        val campaign = h.approve()
        h.controller.controlMulti(campaign.id, "resume")
        h.controller.tick()
        val first = h.active()
        assertTrue(h.controller.debit(first.id, h.task(first), emptyMap()))
        h.progress(first.achievement, first.targetProgress)
        h.controller.finish(first.id, true, "verified")
        h.controller.tick()
        assertEquals(1, h.queue.list().size, "no overlapping slice before worker finalizes old task")
        val skipped = h.controller.state().runs.first { it.id != first.id }
        h.progress(skipped.achievement, skipped.targetProgress)
        h.queue.complete(first.taskId!!, "complete")
        h.controller = h.controller()
        h.controller.tick()
        val next = h.active()
        assertNotEquals(first.id, next.id)
        assertNotEquals(skipped.id, next.id)
        assertEquals(2, h.queue.list().size)
        assertEquals(CampaignStatus.COMPLETED, h.controller.run(skipped.id).status)
        assertNull(h.controller.run(skipped.id).taskId)
        assertEquals(1, h.controller.state().campaigns.single().actionAttempts)
        h.complete(next)
        h.controller.tick()
        val done = h.controller.state().campaigns.single()
        assertEquals(CampaignStatus.COMPLETED, done.status)
        assertEquals(1, done.actionAttempts)
        repeat(3) { h.controller.tick() }
        assertEquals(2, h.queue.list().size)
    }

    @Test fun `concurrent write-ahead debits share remaining campaign cap across slices and restart`() = runTest {
        val h = Harness()
        val campaign = h.approve(budget = 2)
        h.controller.controlMulti(campaign.id, "resume")
        h.controller.tick()
        val first = h.active()
        assertEquals(2, first.maxActions, "local budget clipped to campaign remaining budget")
        assertTrue(h.controller.debit(first.id, h.task(first), emptyMap()))
        h.complete(first)
        h.controller = h.controller()
        h.controller.tick()
        val second = h.active()
        assertEquals(1, second.maxActions)
        val results = (1..5).map { async { h.controller.debit(second.id, h.task(second), emptyMap()) } }.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(2, h.controller.state().campaigns.single().actionAttempts)
        h.complete(second)
        h.controller.tick()
        assertEquals(CampaignStatus.FAILED, h.controller.state().campaigns.single().status)
        assertEquals(2, h.queue.list().size, "third goal cannot replenish budget")
    }

    @Test fun `linked cancellations failed slices and read failure stop remaining goals without replacement tasks`() = runTest {
        for (failure in listOf("cancel", "failure", "capture")) {
            val h = Harness()
            val campaign = h.approve()
            h.controller.controlMulti(campaign.id, "resume")
            h.controller.tick()
            val run = h.active()
            when (failure) {
                "cancel" -> h.queue.cancel(run.taskId!!, "external cancellation")
                "failure" -> h.controller.finish(run.id, false, "No progress")
                else -> { h.complete(run); h.failCapture = true }
            }
            h.controller.tick()
            repeat(2) { h.controller.tick() }
            assertEquals(CampaignStatus.FAILED, h.controller.state().campaigns.single().status)
            assertEquals(1, h.queue.list().size)
        }
    }

    @Test fun `crash during enqueue leaves nonexecutable orphan and is never retried after restart`() = runTest {
        val h = Harness()
        val campaign = h.approve()
        val crash = object : TaskQueue by h.queue {
            override suspend fun enqueue(task: NewTask): QueuedTask? {
                h.queue.enqueue(task)
                throw CancellationException("crash after enqueue before link")
            }
        }
        h.controller = h.controller(crash)
        h.controller.controlMulti(campaign.id, "resume")
        assertFailsWith<CancellationException> { h.controller.tick() }
        val orphan = h.queue.list().single()
        assertFalse(h.controller.allowed(orphan))
        h.controller = h.controller()
        h.controller.tick()
        assertEquals(CampaignStatus.FAILED, h.controller.state().campaigns.single().status)
        h.controller.tick()
        assertEquals(1, h.queue.list().size)
        assertFalse(h.controller.allowed(orphan))
    }

    @Test fun `related manual work waits without promised stock and has a durable bounded wait count`() = runTest {
        val h = Harness()
        val campaign = h.approve()
        val spec = TaskSpec.Gather("mining", "ore_rocks")
        val manual = h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.MANUAL))!!
        h.controller.controlMulti(campaign.id, "resume")
        repeat(6) { h.controller.tick() }
        assertEquals(6, h.controller.state().campaigns.single().waitingChecks)
        h.controller = h.controller()
        repeat(6) { h.controller.tick() }
        assertEquals(CampaignStatus.FAILED, h.controller.state().campaigns.single().status)
        assertEquals(TaskStatus.PENDING, h.queue.get(manual.id)?.status)
        assertEquals(1, h.queue.list().size)
    }

    @Test fun `expiry season change and incomplete queue coverage revoke scheduling without actions`() = runTest {
        for (failure in listOf("expiry", "season", "queue")) {
            val h = Harness()
            val campaign = h.approve()
            h.controller.controlMulti(campaign.id, "resume")
            when (failure) {
                "expiry" -> h.now = campaign.expiresAtMillis
                "season" -> h.snapshot = h.snapshot.copy(status = h.snapshot.status.copy(version = "changed"))
                else -> h.snapshot = h.snapshot.copy(queueCoverageComplete = false)
            }
            h.controller.tick()
            assertEquals(CampaignStatus.FAILED, h.controller.state().campaigns.single().status)
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `old persisted approvals default to no scheduler authority`() {
        val old = Json.decodeFromString<CampaignExecutionState>("""{"runs":[]}""")
        assertTrue(old.campaigns.isEmpty())
    }

    @Test fun `campaign stop revokes every future slice atomically and is safe to repeat after restart`() = runTest {
        val h = Harness()
        val campaign = h.approve()
        h.controller.controlMulti(campaign.id, "resume")
        h.controller.tick()
        val writes = mutableListOf<CampaignExecutionState>()
        h.persisted = { kind, value ->
            if (kind == "progression_execution") writes += Json.decodeFromJsonElement<CampaignExecutionState>(value)
        }
        h.controller.controlMulti(campaign.id, "stop")
        assertEquals(1, writes.size, "parent revocation and every child status must share one durable write")
        assertEquals(CampaignStatus.FAILED, writes.single().campaigns.single().status)
        assertTrue(writes.single().runs.all { it.status == CampaignStatus.FAILED })
        h.controller = h.controller()
        h.controller.controlMulti(campaign.id, "stop")
        assertEquals(1, h.queue.list().size)
        assertEquals(TaskStatus.CANCELLED, h.queue.list().single().status)
        h.approve() // No stranded paused future slice may block a fresh, explicitly acknowledged approval.
    }

    @Test fun `lost final action response reconciles after pause restart without another debit or slice`() = runTest {
        val h = Harness()
        val campaign = h.approve(budget = 1)
        h.controller.controlMulti(campaign.id, "resume")
        h.controller.tick()
        val run = h.active()
        val task = h.task(run)
        var actions = 0
        val ops = object : CampaignOps {
            override suspend fun inspect(run: CampaignRun, taskId: Long): CampaignInspection = CampaignInspection(
                h.snapshot.achievements.single { it.code == run.achievement }.objectives!!.single().progress!!,
                "actual server observation $actions", CampaignAction("gather", "ore_rocks"))
            override suspend fun perform(run: CampaignRun, action: CampaignAction) {
                actions++
                assertEquals(1, h.controller.state().campaigns.single().actionAttempts)
                h.progress(run.achievement, run.targetProgress)
                throw CancellationException("action succeeded; response lost")
            }
            override fun release(taskId: Long) = Unit
        }
        val ctx = ExecContext(run.character, task, TaskSpec.fromJson(task.spec), RunState()) {}
        assertFailsWith<CancellationException> { CampaignExecutor(h.controller, ops).step(ctx) }
        h.controller.controlMulti(campaign.id, "pause")
        h.controller = h.controller()
        h.controller.controlMulti(campaign.id, "resume")
        assertIs<StepOutcome.Complete>(CampaignExecutor(h.controller, ops).step(ctx))
        assertEquals(1, actions)
        h.queue.complete(task.id, "fresh official credit confirmed")
        h.controller.tick()
        assertEquals(CampaignStatus.FAILED, h.controller.state().campaigns.single().status, "unstarted objectives cannot refill the spent campaign budget")
        assertEquals(1, h.queue.list().size)
        assertEquals(1, h.controller.state().campaigns.single().actionAttempts)
    }

    @Test fun `invalid campaigns cannot partially approve enqueue or expand authority`() = runTest {
        val h = Harness()
        h.configs.putProgression(ProgressionFixtures.config)
        val slices = ProgressionPlanner().plan(h.snapshot, ProgressionFixtures.config).goals.map {
            CampaignStartRequest(it.id, "crafter", h.now, 1, 10, true)
        }
        val invalid = listOf(
            MultiGoalStartRequest(slices, 10),
            MultiGoalStartRequest(slices.take(1), 10, true),
            MultiGoalStartRequest(listOf(slices.first(), slices.first()), 10, true),
            MultiGoalStartRequest(slices, 31, true),
            MultiGoalStartRequest(slices, 0, true),
            MultiGoalStartRequest(slices.map { it.copy(character = "unapproved") }, 10, true),
            MultiGoalStartRequest(slices.map { it.copy(previewCapturedAtMillis = -200_000) }, 10, true),
            MultiGoalStartRequest(slices.map { it.copy(acknowledgeExecution = false) }, 10, true))
        for (request in invalid) {
            assertFailsWith<IllegalArgumentException> { h.controller.approveMulti(request) }
            assertTrue(h.controller.state().runs.isEmpty())
            assertTrue(h.controller.state().campaigns.isEmpty())
            assertTrue(h.queue.list().isEmpty())
        }
    }

    @Test fun `ranking uses fresh physical shared stock not independent initial bills`() = runTest {
        val h = Harness()
        h.snapshot = h.snapshot.copy(
            achievements = listOf(ProgressionFixtures.achievement("a", "crafting", "potion", progress = 0),
                ProgressionFixtures.achievement("b", "crafting", "tonic", progress = 0)),
            items = h.snapshot.items + listOf(ProgressionFixtures.item("potion", "alchemy", 1, cost = 2),
                ProgressionFixtures.item("tonic", "alchemy", 1, cost = 5)),
            availableBank = mapOf("ore" to 5), bankItems = mapOf("ore" to 5))
        val campaign = h.approve()
        // Existing stock disappears between approval and activation; never allocate initial bills as guarantees.
        h.snapshot = h.snapshot.copy(availableBank = mapOf("ore" to 2), bankItems = mapOf("ore" to 2))
        h.controller.controlMulti(campaign.id, "resume")
        h.controller.tick()
        val first = h.active()
        assertEquals("potion", first.target)
        assertEquals(mapOf("ore" to 2), first.materialCommitments)
        h.snapshot = h.snapshot.copy(availableBank = emptyMap(), bankItems = emptyMap())
        h.complete(first)
        h.controller.tick()
        val second = h.active()
        assertEquals("tonic", second.target)
        assertTrue(second.materialCommitments.isEmpty(), "consumed shared stack cannot be restored by a future slice")
        assertEquals(mapOf("ore" to 5), second.materialShortages)
    }
}
