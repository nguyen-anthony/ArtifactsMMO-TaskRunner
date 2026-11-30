package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.worker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonElement
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CampaignExecutionTest {
    private class Memory : ConfigStore {
        val entries = mutableMapOf<String, MutableMap<String, JsonElement>>()
        override suspend fun list(kind: String) = entries[kind].orEmpty().toMap()
        override suspend fun put(kind: String, key: String, value: JsonElement) { entries.getOrPut(kind) { mutableMapOf() }[key] = value }
        override suspend fun delete(kind: String, key: String) { entries[kind]?.remove(key) }
    }
    private class Harness {
        var now = 1_000L
        val configs = TypedConfigs(Memory())
        val queue = FakeTaskQueue { now }
        var snapshot = ProgressionFixtures.snapshot().copy(items = listOf(
            com.artifactsmmo.client.models.Item("Ore", "ore", 1, "resource", "", "", tradeable = true)))
        var controller = CampaignController(configs, queue, { snapshot }, { now })
        suspend fun approve(maxActions: Int = 10): CampaignRun {
            configs.putProgression(ProgressionFixtures.config)
            val id = ProgressionPlanner().plan(snapshot, ProgressionFixtures.config).goals.single().id
            return controller.approve(CampaignStartRequest(id, "crafter", now, 2, maxActions, true)).runs.last()
        }
        fun restart() { controller = CampaignController(configs, queue, { snapshot }, { now }) }
        suspend fun task(run: CampaignRun) = requireNotNull(queue.get(requireNotNull(run.taskId)))
        suspend fun context(run: CampaignRun): ExecContext {
            val task = task(run)
            return ExecContext(run.character, task, TaskSpec.fromJson(task.spec), RunState()) {}
        }
    }
    private class Ops : CampaignOps {
        var progress = 10
        var signature = "same"
        var performed = 0
        var inspections = 0
        var released = 0
        var fail: Exception? = null
        var blocker: String? = null
        var action = CampaignAction("gather", "ore_rocks")
        var onAction: suspend () -> Unit = {}
        override suspend fun inspect(run: CampaignRun, taskId: Long): CampaignInspection {
            inspections++
            return CampaignInspection(progress, signature, action, blocker)
        }
        override suspend fun perform(run: CampaignRun, action: CampaignAction) {
            performed++
            onAction()
            fail?.let { throw it }
        }
        override fun release(taskId: Long) { released++ }
    }

    @Test fun `approval creates only paused low-priority owned work and preview enable does not execute`() = runTest {
        val h = Harness()
        assertTrue(h.controller.state().runs.isEmpty())
        val run = h.approve()
        val task = h.task(run)
        assertEquals(CampaignStatus.PAUSED, run.status)
        assertEquals(25, task.priority)
        assertEquals(TaskSource.SYSTEM, task.source)
        assertEquals("crafter", task.assignedCharacter)
        assertFalse(h.controller.allowed(task))
        val ops = Ops()
        CampaignExecutor(h.controller, ops).step(h.context(run))
        assertEquals(0, ops.performed)
        assertEquals(0, ops.inspections)
        assertFailsWith<IllegalArgumentException> { h.approve() }
    }

    @Test fun `resume restart and official progress stopping preserve durable action budget`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.controller.resume(run.id)
        val ops = Ops()
        ops.onAction = {
            assertEquals(ops.performed, h.controller.run(run.id).actionAttempts, "debit precedes game action")
            assertTrue(h.controller.run(run.id).pendingAction)
            ops.progress++; ops.signature = "progress:${ops.progress}"
        }
        assertIs<StepOutcome.Continue>(CampaignExecutor(h.controller, ops).step(h.context(run)))
        h.restart()
        assertEquals(1, h.controller.run(run.id).actionAttempts)
        val executor = CampaignExecutor(h.controller, ops)
        assertIs<StepOutcome.Continue>(executor.step(h.context(run)))
        assertIs<StepOutcome.Complete>(executor.step(h.context(run)))
        assertEquals(2, ops.performed)
        assertEquals(CampaignStatus.COMPLETED, h.controller.run(run.id).status)
        // A crash between durable completion and queue.complete cannot replay another action.
        assertIs<StepOutcome.Complete>(executor.step(h.context(run)))
        assertEquals(2, ops.performed)
    }

    @Test fun `exhausted budget does not imply achievement completion`() = runTest {
        val h = Harness()
        val run = h.approve(1)
        h.controller.resume(run.id)
        val ops = Ops()
        val executor = CampaignExecutor(h.controller, ops)
        executor.step(h.context(run))
        assertIs<StepOutcome.Fail>(executor.step(h.context(run)))
        assertEquals(1, ops.performed)
        assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
        assertEquals(10, h.controller.run(run.id).lastProgress)
    }

    @Test fun `three unchanged observations stop without unbounded retry`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.controller.resume(run.id)
        val ops = Ops()
        val executor = CampaignExecutor(h.controller, ops)
        repeat(3) { executor.step(h.context(run)) }
        assertIs<StepOutcome.Fail>(executor.step(h.context(run)))
        assertEquals(3, ops.performed)
        assertEquals(3, h.controller.run(run.id).actionAttempts)
    }

    @Test fun `missing official crafting credit cannot trigger extra root crafts despite changing stock`() = runTest {
        val h = Harness()
        h.snapshot = h.snapshot.copy(achievements = listOf(ProgressionFixtures.achievement(type = "crafting", target = "potion", progress = 0)),
            items = h.snapshot.items + ProgressionFixtures.item("potion", "alchemy", 30))
        val run = h.approve()
        h.controller.resume(run.id)
        val ops = Ops().also {
            it.progress = 0
            it.action = CampaignAction("craft", "potion")
            it.onAction = { it.signature = "stock changed ${it.performed}" }
        }
        val executor = CampaignExecutor(h.controller, ops)
        repeat(2) { executor.step(h.context(run)) }
        assertIs<StepOutcome.Fail>(executor.step(h.context(run)))
        assertEquals(2, ops.performed)
        assertEquals(2, h.controller.run(run.id).rootCraftAttempts)
        assertEquals(CampaignStatus.FAILED, h.controller.run(run.id).status)
    }

    @Test fun `crash after debit never refunds attempt and reconciles truth before another action`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.controller.resume(run.id)
        val ops = Ops().also { it.fail = CancellationException("process shutdown") }
        assertFailsWith<CancellationException> { CampaignExecutor(h.controller, ops).step(h.context(run)) }
        assertEquals(1, h.controller.run(run.id).actionAttempts)
        assertTrue(h.controller.run(run.id).pendingAction)
        h.restart()
        ops.progress = 12 // server completed the action but the response was lost
        ops.signature = "actual server progress 12"
        ops.fail = null
        assertIs<StepOutcome.Complete>(CampaignExecutor(h.controller, ops).step(h.context(run)))
        assertEquals(1, ops.performed)
        assertTrue(ops.released >= 2)
    }

    @Test fun `paused exhausted slice can reconcile a successful final response without another action`() = runTest {
        val h = Harness()
        val run = h.approve(maxActions = 1)
        h.controller.resume(run.id)
        val ops = Ops()
        CampaignExecutor(h.controller, ops).step(h.context(run))
        h.controller.pause(run.id)
        h.restart()
        h.controller.resume(run.id)
        ops.progress = 12
        assertIs<StepOutcome.Complete>(CampaignExecutor(h.controller, ops).step(h.context(run)))
        assertEquals(1, ops.performed)
    }

    @Test fun `pause disables campaign work but not manual work and stop cancels only linked task`() = runTest {
        val h = Harness()
        val manualSpec = TaskSpec.Gather("mining", "ore_rocks")
        val manual = h.queue.enqueue(NewTask(manualSpec.typeName, manualSpec.toJson(), TaskSource.MANUAL))!!
        val run = h.approve()
        h.controller.resume(run.id)
        assertTrue(h.controller.allowed(h.task(run)))
        h.controller.pause(run.id)
        assertFalse(h.controller.allowed(h.task(run)))
        assertTrue(h.controller.allowed(manual))
        h.controller.stop(run.id)
        assertEquals(TaskStatus.CANCELLED, h.task(run).status)
        assertEquals(TaskStatus.PENDING, h.queue.get(manual.id)?.status)
        assertFailsWith<IllegalArgumentException> { h.controller.resume(run.id) }
    }

    @Test fun `missing acknowledgment stale preview and unsupported combat reject approval`() = runTest {
        val h = Harness()
        h.configs.putProgression(ProgressionFixtures.config)
        val goal = ProgressionPlanner().plan(h.snapshot, ProgressionFixtures.config).goals.single()
        assertFailsWith<IllegalArgumentException> { h.controller.approve(CampaignStartRequest(goal.id, "crafter", h.now)) }
        h.now = 200_000
        assertFailsWith<IllegalArgumentException> { h.controller.approve(CampaignStartRequest(goal.id, "crafter", 1_000, acknowledgeExecution = true)) }
        h.snapshot = h.snapshot.copy(achievements = listOf(ProgressionFixtures.achievement(type = "combat_drop")))
        val combatGoal = ProgressionPlanner().plan(h.snapshot, ProgressionFixtures.config).goals.single()
        assertFailsWith<IllegalArgumentException> { h.controller.approve(CampaignStartRequest(combatGoal.id, "crafter", h.now, acknowledgeExecution = true)) }
        assertTrue(h.queue.list().isEmpty())
    }

    @Test fun `forged task cannot reuse a run authorization`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.controller.resume(run.id)
        assertFalse(h.controller.allowed(h.task(run).copy(id = 100)))
        assertFalse(h.controller.allowed(h.task(run).copy(source = TaskSource.MANUAL)))
        assertFalse(h.controller.allowed(h.task(run).copy(assignedCharacter = "other")))
    }

    @Test fun `queue failure is visible as failed slice not false official completion`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.queue.complete(run.taskId!!, "count reached")
        assertEquals(CampaignStatus.FAILED, h.controller.state().runs.single().status)
        assertNull(h.controller.state().runs.single().lastProgress)
    }

    @Test fun `disabling previews gates a running slice without changing manual tasks`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.controller.resume(run.id)
        h.configs.putProgression(ProgressionFixtures.config.copy(enabled = false))
        assertFalse(h.controller.allowed(h.task(run)))
        val ops = Ops()
        CampaignExecutor(h.controller, ops).step(h.context(run))
        assertEquals(0, ops.performed)
        assertEquals(0, h.controller.run(run.id).actionAttempts)
    }

    @Test fun `paused campaign candidate cannot repeatedly preempt a lower-priority filler`() = runTest {
        val h = Harness()
        val run = h.approve()
        val spec = TaskSpec.Gather("mining", "filler")
        val filler = h.queue.enqueue(NewTask(spec.typeName, spec.toJson(), TaskSource.FILLER))!!
        var starts = 0
        val executor = object : TaskExecutor {
            override suspend fun start(ctx: ExecContext) { starts++ }
            override suspend fun step(ctx: ExecContext) = StepOutcome.Continue(1_000)
        }
        val settings = object : CharacterSettingsStore {
            override suspend fun get(name: String) = CharacterSettings(name)
            override suspend fun put(settings: CharacterSettings) {}
        }
        val worker = CharacterWorker("crafter", h.queue, { executor }, { CharacterSnapshot("crafter", 40, emptyMap(), 100) }, settings,
            awaitCooldown = {}, taskAllowed = h.controller::allowed,
            config = WorkerConfig(controlCheckMillis = 0), clock = { testScheduler.currentTime })
        worker.start(backgroundScope)
        runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertEquals(1, starts)
        assertEquals(TaskStatus.RUNNING, h.queue.get(filler.id)?.status)
        assertEquals(TaskStatus.PENDING, h.task(run).status)
    }

    @Test fun `approved live task becomes related work in subsequent previews`() = runTest {
        val h = Harness()
        val run = h.approve()
        val p = ProgressionPlanner().plan(h.snapshot.copy(queuedTasks = listOf(h.task(run)), campaignRuns = listOf(run)), ProgressionFixtures.config)
        assertEquals(GoalStatus.WAITING_WORK, p.goals.single().status)
        assertEquals(listOf(run.taskId), p.goals.single().existingTaskIds)
        assertTrue(p.recommendations.isEmpty())
    }

    @Test fun `worker pause frees character and higher priority manual work preempts without cleanup`() = runTest {
        val h = Harness()
        val run = h.approve()
        h.controller.resume(run.id)
        var campaignSteps = 0
        var manualSteps = 0
        var campaignCleanup = 0
        val executor = object : TaskExecutor {
            override suspend fun step(ctx: ExecContext): StepOutcome {
                if (ctx.spec is TaskSpec.CampaignRun) { campaignSteps++; ctx.state.gathers++; return StepOutcome.Continue(1_000) }
                manualSteps++
                return StepOutcome.Complete("manual done")
            }
            override suspend fun cleanup(ctx: ExecContext) { if (ctx.spec is TaskSpec.CampaignRun) campaignCleanup++ }
        }
        val settings = object : CharacterSettingsStore {
            override suspend fun get(name: String) = CharacterSettings(name)
            override suspend fun put(settings: CharacterSettings) {}
        }
        val worker = CharacterWorker("crafter", h.queue, { executor }, { CharacterSnapshot("crafter", 40, emptyMap(), 100) }, settings,
            awaitCooldown = {}, taskAllowed = h.controller::allowed,
            config = WorkerConfig(idlePollMillis = 100, checkpointMillis = 0), clock = { testScheduler.currentTime })
        worker.start(backgroundScope)
        runCurrent()
        assertTrue(campaignSteps > 0)
        val manualSpec = TaskSpec.Gather("mining", "manual")
        h.queue.enqueue(NewTask(manualSpec.typeName, manualSpec.toJson(), priority = 80))
        advanceTimeBy(1_001); runCurrent()
        assertTrue(manualSteps > 0)
        assertEquals(0, campaignCleanup)
        h.controller.pause(run.id)
        val previous = campaignSteps
        advanceTimeBy(2_000); runCurrent()
        assertEquals(previous, campaignSteps)
        assertEquals(TaskStatus.SUSPENDED, h.task(run).status)
        assertNotNull(h.task(run).checkpoint)
    }
}
