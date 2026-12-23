package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.CampaignRun
import com.artifactsmmo.domain.progression.CampaignStatus
import com.artifactsmmo.domain.progression.CampaignPhase
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.worker.ExecContext
import com.artifactsmmo.engine.worker.StepOutcome
import com.artifactsmmo.engine.worker.TaskExecutor
import kotlinx.coroutines.CancellationException

/** Exactly one bounded, non-spending primitive per worker step. No cleanup game actions. */
data class CampaignAction(
    val kind: String,
    val code: String = "",
    val items: Map<String, Int> = emptyMap(),
    val x: Int = 0,
    val y: Int = 0,
    val layer: String = "overworld",
    val bankStock: Map<String, Int> = emptyMap(),
    val trainingCraft: Boolean = false,
    /** Set when this primitive trains an approved prerequisite stage; debits that stage's cap. */
    val stageId: String? = null,
    val slot: String = "",
)

data class SkillReading(val level: Int, val xp: Int)

data class CampaignInspection(
    val progress: Int, val signature: String, val action: CampaignAction? = null, val blocker: String? = null,
    val phase: CampaignPhase = CampaignPhase.SOURCING, val skillLevel: Int? = null, val skillXp: Int? = null,
    val bill: CampaignMaterialBill? = null, val bankStock: Map<String, Int> = emptyMap(),
    val skillReadings: Map<String, SkillReading> = emptyMap(),
    /** Specialist ladder is done but supplier hand-offs are still pending; take no action. */
    val waitingForHelpers: Boolean = false,
    /** First combat inspection proposes the loadout to freeze; no action this step. */
    val combatLoadout: CombatLoadout? = null,
)

interface CampaignOps {
    suspend fun inspect(run: CampaignRun, taskId: Long): CampaignInspection
    suspend fun perform(run: CampaignRun, action: CampaignAction)
    fun release(taskId: Long)
    fun afterStep(taskId: Long) = release(taskId)
    suspend fun inspectHelper(run: CampaignRun, helper: com.artifactsmmo.domain.progression.CampaignHelper, taskId: Long): CampaignHelperInspection =
        error("Helper inspection is not supported by this adapter")
}

class CampaignExecutor(private val controller: CampaignController, private val ops: CampaignOps) : TaskExecutor {
    override suspend fun step(ctx: ExecContext): StepOutcome {
        val id = (ctx.spec as TaskSpec.CampaignRun).runId
        var run = controller.run(id)
        if (run.taskId != ctx.taskId || ctx.character != run.character) return StepOutcome.Fail("Task does not own this campaign approval")
        if (run.status == CampaignStatus.COMPLETED) return StepOutcome.Complete(run.message)
        if (run.status == CampaignStatus.FAILED) return StepOutcome.Fail(run.message)
        if (!controller.allowed(ctx.task)) return StepOutcome.Continue(5_000)
        try {
            val observed = ops.inspect(run, ctx.taskId)
            run = controller.observe(id, observed.progress, observed.signature, observed)
            if (observed.progress >= run.targetProgress) {
                val message = "Verified official progress ${observed.progress}/${run.targetProgress}; bounded slice complete."
                controller.finish(id, true, message)
                return StepOutcome.Complete(message)
            }
            if (observed.combatLoadout != null && observed.blocker == null && observed.action == null) {
                ctx.status("Campaign: chose gear for ${run.combat?.monster} (${(observed.combatLoadout.winRate * 100).toInt()}% predicted)")
                return StepOutcome.Continue(1_000)
            }
            if (observed.waitingForHelpers && observed.blocker == null) {
                ctx.status("Campaign: ladder done; waiting for supplier hand-offs")
                return StepOutcome.Continue(5_000)
            }
            val blocker = observed.blocker ?: when {
                run.actionAttempts >= run.maxActions -> "Action budget exhausted; official goal not yet satisfied. Review before another slice."
                run.noProgressObservations >= 3 -> "Three consecutive action attempts made no observable progress; stopped for review."
                run.training?.noXpObservations?.let { it >= 3 } == true -> "Three training crafts made no official skill progress; stopped for review."
                run.combat?.let { it.fightsSinceProgress >= it.maxFightsWithoutProgress } == true ->
                    "Won fights without official progress beyond the approved drop-luck bound; stopped for review."
                run.stages.any { it.noXpObservations >= 3 } -> "Three prerequisite-stage attempts made no official skill XP; stopped for review."
                observed.action == null -> "No safe gathering/crafting step; stopped for review."
                else -> null
            }
            if (blocker != null) {
                controller.finish(id, false, blocker)
                return StepOutcome.Fail(blocker)
            }
            val action = requireNotNull(observed.action)
            val rootCraft = action.kind == "craft" && action.code == run.target
            if (rootCraft && run.rootCraftAttempts >= CampaignController.rootCraftLimit(run)) {
                val message = "Approved root-craft attempts exhausted without confirmed official credit. Stop for reconciliation; never repeat an ambiguous craft automatically."
                controller.finish(id, false, message)
                return StepOutcome.Fail(message)
            }
            val reserve = if (action.kind == "withdraw") action.items else emptyMap()
            // Write-ahead debit: an ambiguous response or process crash cannot restore this budget.
            if (!controller.debit(id, ctx.task, reserve, rootCraft, action.trainingCraft, action.stageId, fight = action.kind == "fight")) return StepOutcome.Continue(5_000)
            ctx.status("Campaign: ${action.kind} ${action.code}; attempt ${run.actionAttempts + 1}/${run.maxActions}")
            ops.perform(run, action)
            if (action.kind == "gather") ctx.state.gathers++
            if (action.kind == "craft") ctx.state.crafted++
            if (action.kind == "fight") ctx.state.fightsWon++
            return StepOutcome.Continue(1_000)
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.artifactsmmo.client.ArtifactsApiException) {
            // Preserve the worker's central fatal-account handling. Never replay a failed action here.
            throw e
        } catch (e: Exception) {
            val message = "Campaign stopped safely: ${e.message ?: e::class.simpleName}"
            controller.finish(id, false, message)
            return StepOutcome.Fail(message)
        } finally {
            ops.afterStep(ctx.taskId)
        }
    }

    override fun onStop(ctx: ExecContext) = ops.release(ctx.taskId)
}
