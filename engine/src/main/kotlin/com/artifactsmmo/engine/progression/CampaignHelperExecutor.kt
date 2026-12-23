package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.worker.*
import kotlinx.coroutines.CancellationException

data class CampaignHelperInspection(
    val officialProgress: Int, val inventoryTarget: Int, val bankTarget: Int, val signature: String,
    val action: CampaignAction? = null, val blocker: String? = null,
    val bill: CampaignMaterialBill = CampaignMaterialBill(emptyMap(), emptyMap()),
    val bankStock: Map<String, Int> = emptyMap(),
    val skillReadings: Map<String, SkillReading> = emptyMap(),
)

class CampaignHelperExecutor(private val controller: CampaignController, private val ops: CampaignOps) : TaskExecutor {
    override suspend fun step(ctx: ExecContext): StepOutcome {
        val spec = ctx.spec as TaskSpec.CampaignRun
        val helperId = requireNotNull(spec.helperId)
        var run = controller.run(spec.runId)
        var h = run.helpers.singleOrNull { it.id == helperId } ?: return StepOutcome.Fail("Unknown helper approval")
        if (h.taskId != ctx.taskId || h.character != ctx.character) return StepOutcome.Fail("Task does not own helper approval")
        if (run.status == CampaignStatus.COMPLETED || h.status == CampaignHelperStatus.DELIVERED) return StepOutcome.Complete("Campaign/helper handoff complete")
        if (run.status == CampaignStatus.FAILED) return StepOutcome.Fail(run.message)
        if (!controller.allowed(ctx.task)) return StepOutcome.Continue(5_000)
        try {
            val recovering = h.pendingDelivery != null
            val observed = ops.inspectHelper(run, h, ctx.taskId)
            if (observed.officialProgress >= run.targetProgress) {
                controller.finish(run.id, true, "Verified official progress; no more helper production authorized.")
                return StepOutcome.Complete("Official objective already satisfied")
            }
            run = controller.observeHelper(run.id, h.id, observed)
            h = run.helpers.single { it.id == helperId }
            if (run.status != CampaignStatus.RUNNING) return StepOutcome.Continue(5_000)
            if (h.status == CampaignHelperStatus.DELIVERED) return StepOutcome.Complete("Confirmed ${h.deliveredUnits} ${h.itemCode} deposited")
            // A recovered receipt changes the job state; do not dispatch an action planned against its old state.
            if (recovering && observed.blocker == null) return StepOutcome.Continue(1_000)
            val blocker = observed.blocker ?: when {
                run.actionAttempts >= run.maxActions -> "Shared campaign action budget exhausted"
                h.actionAttempts >= h.maxActions -> "Helper action budget exhausted"
                h.noProgressObservations >= 3 -> "Three helper attempts made no observable progress"
                h.stages.any { it.noXpObservations >= 3 } -> "Three supplier-stage attempts made no official skill XP; stopped for review"
                observed.action == null -> "No safe helper action; review required"
                else -> null
            }
            if (blocker != null) {
                controller.finish(run.id, false, "Helper ${h.character}: $blocker; no automatic replacement job.")
                return StepOutcome.Fail(blocker)
            }
            val action = requireNotNull(observed.action)
            val attempt = controller.debitHelper(run.id, h.id, ctx.task, action, observed) ?: return StepOutcome.Continue(1_000)
            ctx.status("Helper ${h.itemCode}: ${action.kind}; shared budget ${run.actionAttempts + 1}/${run.maxActions}")
            ops.perform(run.forHelper(h), action)
            if (action.kind == "deposit" && action.items.keys == setOf(h.itemCode)) controller.confirmDelivery(run.id, h.id, attempt)
            if (action.kind == "gather") ctx.state.gathers++
            if (action.kind == "craft") ctx.state.crafted++
            return StepOutcome.Continue(1_000)
        } catch (e: CancellationException) { throw e }
        catch (e: com.artifactsmmo.client.ArtifactsApiException) { throw e }
        catch (e: Exception) {
            controller.finish(run.id, false, "Helper ${h.character} stopped safely: ${e.message}")
            return StepOutcome.Fail(e.message ?: "Helper failed")
        } finally { ops.afterStep(ctx.taskId) }
    }

    override fun onStop(ctx: ExecContext) = ops.release(ctx.taskId)
}
