package com.artifactsmmo.engine.worker

import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.FightingExecutor
import com.artifactsmmo.core.task.StepResult
import com.artifactsmmo.core.task.TaskType
import com.artifactsmmo.domain.queue.GroupRole
import com.artifactsmmo.domain.queue.GroupState
import com.artifactsmmo.domain.queue.TaskStatus
import com.artifactsmmo.domain.task.MemberPlan
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.queue.TaskQueue
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-group, in-process state for group fights, keyed by the group (parent task) id.
 * Safe because only one backend instance runs workers (advisory instance lock).
 *
 * Only serializes mid-fight restocks: there is no fight handshake. The initiator checks the
 * participants' real game state before each fight (see FightingExecutor.executeBossStep).
 */
class GroupCoordinator {
    private val provisionLocks = ConcurrentHashMap<Long, Mutex>()

    /** Members restock one at a time so they don't race for the same bank stacks. */
    fun provisionLock(groupId: Long): Mutex = provisionLocks.computeIfAbsent(groupId) { Mutex() }

    fun forget(groupId: Long) {
        provisionLocks.remove(groupId)
    }
}

/**
 * Runs one member slot of a boss/raid group (see `GroupRole`).
 *
 * Lifecycle per member:
 *  1. start: provision (gear, utilities, reserve potions, food,  dungeon keys) — members
  *     provision in parallel. Happens as soon as the slot is claimed, before the group is formed.
 *  2. step: wait until every slot is claimed ("formed"); then the legacy boss step runs —
 *     every member heals/restocks on its own and stands on the tile; the initiator calls
 *     fight(participants = …) once the API shows all of them there and ready.
 *  3. If any member leaves for good (failed/cancelled) the rest of the group is cancelled;
 *     if the initiator completes (e.g. its stop condition), the whole group completes.
 *     A preempted (suspended) member just un-forms the group; the others wait for it.
 */
/** The game actions a boss member performs; separated so group orchestration is testable. */
interface BossOps {
    suspend fun provision(character: String, plan: MemberPlan, status: (String) -> Unit)
    suspend fun step(character: String, task: TaskType.BossFight,
                     status: (String) -> Unit, previous: com.artifactsmmo.client.models.Character?): StepResult
    suspend fun restock(character: String, task: TaskType.BossFight, status: (String) -> Unit): Boolean
    /** Resume after a preemption: re-equip [MemberPlan.loadout] slots that another task changed. */
    suspend fun restoreGear(character: String, plan: MemberPlan, status: (String) -> Unit) {}
}

/** [BossOps] backed by the existing, tuned FightingExecutor/ActionHelper logic. */
class LegacyBossOps(private val helper: ActionHelper, private val fighting: FightingExecutor) : BossOps {
    override suspend fun provision(character: String, plan: MemberPlan, status: (String) -> Unit) {
        // Dungeon keys first: without the entry cost the fight can't happen, so fail clearly
        // before shuffling gear/potions (the bare withdraw 404 "Item not found" retried forever).
        val entryKeys = plan.transitionCosts.filterKeys { it != "gold" }.filterValues { it > 0 }
        if (entryKeys.isNotEmpty()) {
            val char = helper.refreshCharacter(character)
            for ((code, needed) in entryKeys) {
                val have = helper.getItemQuantity(char, code)
                val bank = helper.getBankItemQuantity(code)
                if (have + bank < needed) {
                    throw com.artifactsmmo.core.task.TransitionConditionUnsatisfiableException(
                        "out of $code: need $needed, carrying $have, bank $bank"
                    )
                }
            }
        }

        // Clear the inventory of whatever the character was carrying before this fight (e.g.
        // gathering leftovers) down to just what THIS plan needs, so gear/utility/food/key
        // withdrawals below — and, crucially, the reserve-potion withdrawal at the end — have
        // real free space to work with instead of competing with unrelated stray items.
        // Done FIRST so unequipping utility stacks below has room to land.
        val keep = plan.equip.filter { it.source == "inventory" }.map { it.itemCode }.toSet() +
            plan.utilities.map { it.itemCode } +
            plan.reservePotions.keys +
            setOfNotNull(plan.foodCode) +
            plan.transitionCosts.keys +
            plan.spareKeys.keys
        runCatching { helper.depositInventoryExcept(character, keep) }
            .onFailure { rethrowCancellation(it); status("Pre-fight deposit error: ${it.message}") }

        if (plan.equip.isNotEmpty()) {
            status("Equipping boss gear...")
            helper.retrieveAndEquipItems(character, plan.equip.map { ActionHelper.EquipAction(it.slot, it.itemCode, it.source) })
        }
        // The delta above assumed the gear worn at planning time; fix slots that drifted since.
        runCatching { equipLoadout(character, plan, status) }
            .onFailure { rethrowCancellation(it); status("Boss gear restore error: ${it.message}") }
        // Utilities: equip the planned potions and unequip any slot the plan doesn't use (e.g.
        // the team wins without potions) so they aren't consumed for nothing.
        if (plan.utilities.isNotEmpty()) status("Applying utility potions...")
        runCatching {
            helper.retrieveAndEquipUtilities(character, plan.utilities.map {
                com.artifactsmmo.core.task.GearOptimizer.UtilityEquipAction(it.slot, it.itemCode, it.quantity, it.source)
            }, clearUnplanned = true)
        }.onFailure { rethrowCancellation(it); status("Utility equip error: ${it.message}") }
        // Bank whatever came off (replaced gear, unplanned potion stacks).
        runCatching { helper.depositInventoryExcept(character, keep) }
            .onFailure { rethrowCancellation(it); status("Post-equip deposit error: ${it.message}") }

        val food = plan.foodCode
        if (food != null && plan.foodQuantity > 0) {
            helper.bankWithdrawItems(character, listOf(SimpleItem(food, plan.foodQuantity)))
        }
        // Gold stays on the character; the transition consumes it directly. The entry cost is
        // required; spares are best-effort (other members may have taken the last copies).
        withdrawKeys(character, plan.transitionCosts, required = true)
        withdrawKeys(character, (plan.transitionCosts.keys + plan.spareKeys.keys).associateWith {
            (plan.transitionCosts[it] ?: 0) + (plan.spareKeys[it] ?: 0)
        }, required = false)
        // Reserves LAST: they fill whatever inventory room is left after everything else
        // above has claimed its share (see ActionHelper.withdrawReservePotions).
        if (plan.reservePotions.isNotEmpty()) helper.withdrawReservePotions(character, plan.reservePotions)
    }

    /** Re-equip every [MemberPlan.loadout] slot that differs from what's worn (no-op when complete). */
    private suspend fun equipLoadout(character: String, plan: MemberPlan, status: (String) -> Unit): Boolean {
        if (plan.loadout.isEmpty()) return false
        val char = helper.refreshCharacter(character)
        val actions = FightGearRestore.restoreActions(FightGearRestore.snapshot(char, helper::getEquippedInSlot), plan.loadout)
        if (actions.isEmpty()) return false
        status("Restoring ${actions.size} boss gear slot(s)...")
        helper.retrieveAndEquipItems(character, actions)
        return true
    }

    override suspend fun restoreGear(character: String, plan: MemberPlan, status: (String) -> Unit) {
        if (!equipLoadout(character, plan, status)) return
        // Bank what came off, keeping the fight supplies.
        val keep = plan.utilities.map { it.itemCode }.toSet() + plan.reservePotions.keys +
            setOfNotNull(plan.foodCode) + plan.transitionCosts.keys + plan.spareKeys.keys
        runCatching { helper.depositInventoryExcept(character, keep) }
            .onFailure { rethrowCancellation(it); status("Post-restore deposit error: ${it.message}") }
    }

    /**
     * Tops each key up to [targets] (total carried). Short copies fail the task when [required]
     * (no entry = no fight), else they're skipped.
     */
    private suspend fun withdrawKeys(character: String, targets: Map<String, Int>, required: Boolean) {
        val char = helper.refreshCharacter(character)
        for ((code, target) in targets) {
            if (code == "gold") continue
            val deficit = target - helper.getItemQuantity(char, code)
            if (deficit <= 0) continue
            val bankQty = helper.getBankItemQuantity(code)
            val take = deficit.coerceAtMost(bankQty)
            fun outOfKeys() = com.artifactsmmo.core.task.TransitionConditionUnsatisfiableException(
                "out of $code: need $deficit more, bank $bankQty"
            )
            if (!required) {
                if (take > 0) runCatching { helper.bankWithdrawItems(character, listOf(SimpleItem(code, take))) }
                    .onFailure { rethrowCancellation(it) }
                continue
            }
            if (take < deficit) throw outOfKeys()
            try {
                helper.bankWithdrawItems(character, listOf(SimpleItem(code, take)))
            } catch (e: com.artifactsmmo.client.ArtifactsApiException) {
                // 404 = another member took the last copies since the snapshot.
                if (e.errorCode == 404) throw outOfKeys() else throw e
            }
        }
    }

    override suspend fun step(character: String, task: TaskType.BossFight,
                              status: (String) -> Unit, previous: com.artifactsmmo.client.models.Character?) =
        fighting.executeBossStep(character, task, status, previous)

    override suspend fun restock(character: String, task: TaskType.BossFight, status: (String) -> Unit) =
        fighting.restockForBossFight(character, task, status)
}

class BossFightExecutor(
    private val ops: BossOps,
    private val queue: TaskQueue,
    private val coordinator: GroupCoordinator,
    private val deathLimit: Int = 9,
) : TaskExecutor {

    override suspend fun start(ctx: ExecContext) {
        val spec = ctx.spec as TaskSpec.BossFight
        val plan = spec.plans[ctx.character]
        if (ctx.state.prepared) {
            // Resumed after a preemption (e.g. an event fight swapped gear): put the boss kit back.
            if (plan != null) runCatching { ops.restoreGear(ctx.character, plan, ctx.status) }
                .onFailure { rethrowCancellation(it); ctx.status("Boss gear restore error: ${it.message}") }
            return
        }
        if (plan != null) {
            // Not locked: the coop plan already splits shared bank stacks between members, and
            // serializing made the last member start minutes late.
            ctx.status("Provisioning for ${spec.monsterName}...")
            ops.provision(ctx.character, plan, ctx.status)
        }
        ctx.state.prepared = true
    }

    override suspend fun step(ctx: ExecContext): StepOutcome {
        val spec = ctx.spec as TaskSpec.BossFight
        val gid = groupId(ctx)
        val group = queue.group(gid) ?: return StepOutcome.Fail("Group $gid no longer exists")

        leftGroup(group, ctx)?.let { return it }

        if (!group.isFormed) {
            // Someone is missing (not yet claimed, or preempted).
            val have = group.slots.count { it.claimedBy != null && !it.status.isTerminal }
            ctx.status("Waiting for group: $have/${group.slots.size} members")
            if (spec.raidCode != null) {
                ctx.status("[raid ${spec.raidCode}] group $gid slots: " + group.slots.joinToString {
                    "${it.assignedCharacter ?: "?"}(${it.groupRole.name})=${it.status.dbValue}" +
                        (it.claimedBy?.let { c -> " claimedBy=$c" } ?: "")
                })
            }
            return StepOutcome.Continue(5_000)
        }

        val isInitiator = ctx.task.groupRole == GroupRole.INITIATOR
        val initiator = group.initiator!!.claimedBy!!
        val participants = group.participantNames

        val legacy = SpecMapper.bossFight(spec, ctx.character, initiator, isInitiator, participants)
        val prev = ctx.previousChar
        ctx.previousChar = null
        val s = ctx.state
        return when (val r = ops.step(ctx.character, legacy, ctx.status, prev)) {
            is StepResult.FightWon -> {
                ctx.previousChar = r.character; s.fightsWon++; s.consecutiveDeaths = 0; StepOutcome.Continue()
            }
            is StepResult.FightLost -> {
                s.fightsLost++; s.consecutiveDeaths++
                if (s.consecutiveDeaths >= deathLimit) StepOutcome.Fail("Lost ${s.consecutiveDeaths} boss fights in a row")
                else StepOutcome.Continue(5_000)
            }
            is StepResult.NeedsRestock -> {
                s.bankTrips++
                if (restock(ctx, legacy)) StepOutcome.Continue()
                else StepOutcome.Fail("Restock failed — utility loadout could not be restored")
            }
            is StepResult.Rested -> StepOutcome.Continue()
            // Waiting = participants not ready yet (initiator), idle on the tile (participant),
            // or raid staged but not open yet. Re-check the game state shortly.
            is StepResult.Waiting -> StepOutcome.Continue(3_000)
            is StepResult.Error -> { ctx.status("Error: ${r.message}"); StepOutcome.Continue(10_000) }
            is StepResult.Failed -> StepOutcome.Fail(r.reason)
            else -> StepOutcome.Continue(3_000)
        }
    }

    private suspend fun restock(ctx: ExecContext, legacy: TaskType.BossFight): Boolean =
        coordinator.provisionLock(groupId(ctx)).withLock {
            ops.restock(ctx.character, legacy, ctx.status)
        }

    /** Non-null when the group has ended or broken and this member should stop. */
    private suspend fun leftGroup(group: GroupState, ctx: ExecContext): StepOutcome? {
        if (group.parent.status.isTerminal) return StepOutcome.Complete("Group ended")
        val initiator = group.initiator
        if (initiator != null && initiator.id != ctx.taskId && initiator.status == TaskStatus.COMPLETED) {
            queue.completeGroup(group.parent.id, "initiator finished")
            return StepOutcome.Complete("Initiator finished")
        }
        val gone = group.slots.firstOrNull {
            it.id != ctx.taskId && (it.status == TaskStatus.FAILED || it.status == TaskStatus.CANCELLED)
        }
        if (gone != null) {
            queue.cancel(group.parent.id, "member slot ${gone.id} ${gone.status.dbValue}")
            return StepOutcome.Complete("Group disbanded (${gone.claimedBy ?: "a member"} left)")
        }
        return null
    }

    /** Group ends for everyone once any member ends for good. */
    override suspend fun cleanup(ctx: ExecContext) {
        val gid = groupId(ctx)
        val group = runCatching { queue.group(gid) }.getOrNull()
        if (group != null && !group.parent.status.isTerminal) {
            val mine = group.slots.firstOrNull { it.id == ctx.taskId }
            if (mine?.status == TaskStatus.COMPLETED && ctx.task.groupRole == GroupRole.INITIATOR) {
                queue.completeGroup(gid, "initiator completed")
            } else if (mine?.status != TaskStatus.COMPLETED) {
                queue.cancel(gid, "${ctx.character} left the group (${mine?.status?.dbValue})")
            }
        }
        coordinator.forget(gid)
        // Boss loot is banked per loop by the legacy code; nothing else to clean up.
    }

    private fun groupId(ctx: ExecContext): Long =
        requireNotNull(ctx.task.groupId) { "boss_fight task ${ctx.taskId} is not part of a group" }
}
