package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.GroupRole
import com.artifactsmmo.domain.queue.QueuedTask
import com.artifactsmmo.domain.task.CraftMode
import com.artifactsmmo.domain.task.TaskSpec

/** Read-only interpretation of live queue rows; no future quantity is treated as guaranteed. */
internal class ProgressionWorkContext(private val snapshot: ProgressionSnapshot) {
    private data class Work(val row: QueuedTask, val spec: TaskSpec?)
    private val work = snapshot.queuedTasks.filter {
        !it.status.isTerminal && it.expiresAtMillis?.let { t -> t > snapshot.capturedAtMillis } != false &&
            (it.groupRole == GroupRole.SOLO || it.groupRole == GroupRole.GROUP)
    }.map { row ->
        Work(row, try { TaskSpec.fromJson(row.spec).takeIf { it.typeName == row.type } }
        catch (_: IllegalArgumentException) { null }
        catch (_: kotlinx.serialization.SerializationException) { null })
    }

    val understood: Boolean get() = work.all { it.spec != null }
    val summaries: List<ProgressionExistingWork> get() = work.map { (row, spec) ->
        ProgressionExistingWork(row.id, row.type, row.source.dbValue, row.status.dbValue, row.priority,
            row.claimedBy ?: row.assignedCharacter, code(spec), row.notBeforeMillis, row.expiresAtMillis, spec != null)
    }

    fun matching(r: ProgressionRecommendation): List<Long> = work.filter { (row, spec) ->
        when (spec) {
            is TaskSpec.CampaignRun -> snapshot.campaignRuns.any { run -> run.id == spec.runId && (run.taskId == row.id || run.helpers.any { it.id == spec.helperId && it.taskId == row.id }) &&
                (r.code == run.target || r.code in run.allowedResources || r.code in run.allowedItems) }
            is TaskSpec.Craft -> when (r.action) {
                "craft" -> spec.itemCode == r.code && (r.requiresActionCredit || spec.mode == CraftMode.BANK)
                "train_craft" -> spec.skill == r.skill && sameCharacter(r, row) &&
                    snapshot.items.firstOrNull { it.code == spec.itemCode }?.let { item ->
                        ProgressionPlanner.craftXp(item, snapshot.characters.firstOrNull { it.name == r.character }?.levels?.get(spec.skill) ?: 0) > 0
                    } == true
                else -> false
            }
            is TaskSpec.Gather -> r.action in setOf("gather", "train_gather") && spec.resourceCode == r.code &&
                (r.action != "train_gather" || sameCharacter(r, row)) &&
                (r.action == "train_gather" || r.requiresActionCredit || (spec.targetItemCode == null && !spec.cookBeforeDeposit))
            is TaskSpec.EventGather -> r.action in setOf("gather", "train_gather") && spec.resourceCode == r.code &&
                (r.action != "train_gather" || sameCharacter(r, row))
            is TaskSpec.Fight -> r.action == "fight" && spec.monsterCode == r.code
            is TaskSpec.EventFight -> r.action == "fight" && spec.monsterCode == r.code
            is TaskSpec.BossFight -> r.action in setOf("fight", "raid_review") && spec.monsterCode == r.code
            is TaskSpec.TaskMaster -> r.action == "task_master" && (r.code == "account" || r.code == spec.taskType)
            else -> false
        }
    }.map { it.row.id }

    fun producing(code: String): List<Long> = work.filter { (_, spec) ->
        when (spec) {
            is TaskSpec.Craft -> spec.mode == CraftMode.BANK && spec.itemCode == code
            is TaskSpec.Gather -> spec.targetItemCode == null && !spec.cookBeforeDeposit &&
                snapshot.resources.any { it.code == spec.resourceCode && it.drops.any { it.code == code } }
            is TaskSpec.EventGather -> snapshot.resources.any { it.code == spec.resourceCode && it.drops.any { it.code == code } }
            // Drop strategies may recycle/use outputs. Don't promise raw fight or processed gather output.
            else -> false
        }
    }.map { it.row.id }

    fun consuming(code: String): List<Long> = work.filter { (_, spec) ->
        when (spec) {
            is TaskSpec.Craft -> snapshot.items.firstOrNull { it.code == spec.itemCode }?.craft?.items?.any { it.code == code } == true
            is TaskSpec.GeSell -> spec.itemCode == code
            is TaskSpec.BankDelete -> spec.itemCode == code
            is TaskSpec.BankUse -> spec.itemCode == code
            is TaskSpec.BankRecycle -> spec.itemCode == code
            is TaskSpec.BankWithdraw -> spec.itemCode == code
            is TaskSpec.BulkBankWithdraw -> spec.items.any { it.code == code }
            else -> false
        }
    }.map { it.row.id }

    fun daily(character: String, category: String, offeringId: String): List<Long> = work.filter { (row, spec) ->
        val target = row.claimedBy ?: row.assignedCharacter
        spec is TaskSpec.DailyOffering && (target == null || target == character) &&
            (spec.offeringId == offeringId || (spec.offeringId == null && (spec.categories.isEmpty() || category in spec.categories)))
    }.map { it.row.id }

    private fun sameCharacter(r: ProgressionRecommendation, row: QueuedTask) =
        r.character == null || r.character == (row.claimedBy ?: row.assignedCharacter)

    private fun code(spec: TaskSpec?): String? = when (spec) {
        is TaskSpec.CampaignRun -> spec.runId
        is TaskSpec.Craft -> spec.itemCode
        is TaskSpec.Gather -> spec.resourceCode
        is TaskSpec.EventGather -> spec.resourceCode
        is TaskSpec.Fight -> spec.monsterCode
        is TaskSpec.EventFight -> spec.monsterCode
        is TaskSpec.BossFight -> spec.monsterCode
        is TaskSpec.DailyOffering -> spec.offeringId
        is TaskSpec.TaskMaster -> spec.taskType
        else -> null
    }
}
