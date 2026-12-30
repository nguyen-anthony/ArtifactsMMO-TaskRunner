package com.artifactsmmo.engine.worker

import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.core.task.BankExecutor
import com.artifactsmmo.core.task.CraftingExecutor
import com.artifactsmmo.core.task.DropStrategy
import com.artifactsmmo.core.task.EventExecutor
import com.artifactsmmo.core.task.FightingExecutor
import com.artifactsmmo.core.task.GearOptimizer
import com.artifactsmmo.core.task.GatheringExecutor
import com.artifactsmmo.core.task.SharedGear
import com.artifactsmmo.core.task.StatGearOptimizer
import com.artifactsmmo.core.task.StepResult
import com.artifactsmmo.core.task.TaskMasterExecutor
import com.artifactsmmo.core.task.TaskType
import com.artifactsmmo.domain.task.TaskSpec

/**
 * Adapts the existing, tuned executors (Gathering/Fighting/Crafting/TaskMaster/Bank) to the
 * worker's [TaskExecutor] contract. The per-step game logic is unchanged; what moved here
 * from CharacterTaskRunner is the one-time setup and the StepResult → StepOutcome mapping.
 *
 * Behaviour change vs the old runner: results that used to "revert to the previous task"
 * now simply Complete/Fail the task — the queue then hands out whatever is next (including
 * a suspended task, which resumes from its checkpoint).
 */
class LegacyExecutors(
    private val helper: ActionHelper,
    private val gathering: GatheringExecutor = GatheringExecutor(helper),
    private val fighting: FightingExecutor = FightingExecutor(helper),
    private val crafting: CraftingExecutor = CraftingExecutor(helper),
    private val taskMaster: TaskMasterExecutor = TaskMasterExecutor(helper, gathering, fighting),
    private val bank: BankExecutor = BankExecutor(helper),
    private val event: EventExecutor = EventExecutor(helper, fighting),
    /** Is this event still live? (fed by the realtime listener; defaults to "yes"). */
    private val eventActive: (String) -> Boolean = { true },
    /** Needed for boss/raid groups; null = boss fights unsupported. */
    private val bossFights: BossFightExecutor? = null,
    /** Seasonal Altar daily offerings; null = unsupported. */
    private val offerings: TaskExecutor? = null,
    /** Tool kit sync (see [ToolKitSyncExecutor]); null = unsupported. */
    private val toolKitSync: TaskExecutor? = null,
    /** Grand Exchange tasks (see [GeExecutor]); null = unsupported. */
    private val grandExchange: TaskExecutor? = null,
) : ExecutorRegistry {

    private val executor = Adapter()

    private val runtimeLoadout = RuntimeFightLoadout(helper.bankState) { name, monster ->
        fighting.optimizeGearForMonster(name, helper.refreshCharacter(name), monster)
    }

    /** Task id -> why its runtime-optimized fight can't be won (the next step fails with it). */
    private val unwinnable = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /** Character -> last shared gear release check (see Adapter.releaseSharedGear). */
    private val sharedGearChecked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Make the character's running fight/task-master task re-optimize before its next fight. */
    fun forgetLoadout(character: String) = taskMaster.forgetLoadout(character)

    override fun forSpec(spec: TaskSpec): TaskExecutor? = when (spec) {
        is TaskSpec.BossFight -> bossFights
        is TaskSpec.DailyOffering -> offerings
        is TaskSpec.ToolKitSync -> toolKitSync
        is TaskSpec.GeSell, is TaskSpec.GeBuy, is TaskSpec.GeBuyOrder, is TaskSpec.GeCancel, is TaskSpec.GeClaim -> grandExchange
        else -> executor
    }

    private inner class Adapter : TaskExecutor {

        override suspend fun start(ctx: ExecContext) {
            // Runs on every claim, including resumes after preemption.
            when (legacy(ctx)) {
                is TaskType.TaskMaster -> taskMaster.forgetLoadout(ctx.character)
                is TaskType.Fight -> fighting.forgetLoadout(ctx.character)
                else -> Unit
            }
            releaseSharedGear(ctx)
            depositForTaskStart(ctx)
            ensureGatheringTool(ctx)
            ensureStatGear(ctx)
            val fight = SpecMapper.toLegacy(ctx.spec) as? TaskType.Fight
            // No loadout in the spec: optimize on every claim (gear may have changed meanwhile).
            if (fight != null && !fight.loadoutOptimized && fight.equipActions.isEmpty()) {
                optimizeFightAtStart(ctx, fight)
                ctx.state.prepared = true
                return
            }
            if (ctx.state.prepared) {
                (legacy(ctx) as? TaskType.Fight)?.let { restoreFightGear(ctx, it) }
                return
            }
            when (val task = legacy(ctx)) {
                is TaskType.Fight -> {
                    // Equip plan chosen in the UI; best-effort like the old runner.
                    val applied = runCatching {
                        var char = helper.refreshCharacter(ctx.character)
                        if (task.equipActions.isNotEmpty()) {
                            ctx.status("Equipping gear...")
                            char = helper.retrieveAndEquipItems(ctx.character, task.equipActions)
                        }
                        if (task.utilityActions.isNotEmpty()) {
                            ctx.status("Equipping utilities...")
                            helper.retrieveAndEquipUtilities(ctx.character, task.utilityActions)
                        }
                        planApplied(char, task.equipActions)
                    }.onFailure { rethrowCancellation(it); ctx.status("Gear retrieval error: ${it.message}") }
                        .getOrDefault(false)
                    // Part of the plan was unavailable (e.g. another character took a scarce
                    // ring first): re-optimize with what is actually left.
                    if (!applied) {
                        ctx.status("Planned gear not fully available — re-optimizing...")
                        optimizeFightAtStart(ctx, task)
                    }
                    snapshotFightGear(ctx)
                }
                is TaskType.EventFight -> runCatching {
                    if (task.equipActions.isNotEmpty()) {
                        ctx.status("Equipping gear for event...")
                        helper.retrieveAndEquipItems(ctx.character, task.equipActions)
                    }
                    if (task.utilityActions.isNotEmpty()) {
                        ctx.status("Applying utility potions for event...")
                        helper.retrieveAndEquipUtilities(ctx.character, task.utilityActions)
                    }
                }.onFailure { rethrowCancellation(it); ctx.status("Event gear error: ${it.message}") }
                is TaskType.Gather -> runCatching { gathering.prepareGatherTask(ctx.character, task, ctx.status) }
                    .onFailure { rethrowCancellation(it); ctx.status("Bank prep error: ${it.message}") }
                else -> Unit
            }
            ctx.state.prepared = true
        }

        /** Remember the full loadout this fight runs with (see [FightGearRestore]). */
        private suspend fun snapshotFightGear(ctx: ExecContext) {
            runCatching {
                val char = helper.refreshCharacter(ctx.character)
                ctx.state.fightGear = FightGearRestore.snapshot(char, helper::getEquippedInSlot)
            }.onFailure { rethrowCancellation(it) }
        }

        /**
         * Resume of a prepared, UI-planned fight: another task (e.g. an event fight) may have
         * swapped gear meanwhile. Re-equip the full prepared loadout; if items are gone (or no
         * snapshot exists), re-optimize. Best-effort.
         */
        private suspend fun restoreFightGear(ctx: ExecContext, task: TaskType.Fight) {
            runCatching {
                val char = helper.refreshCharacter(ctx.character)
                val target = ctx.state.fightGear
                if (target.isEmpty()) {
                    if (planApplied(char, task.equipActions)) return@runCatching
                    ctx.status("Gear changed since this fight started — re-optimizing...")
                    optimizeFightAtStart(ctx, task)
                    snapshotFightGear(ctx)
                    return@runCatching
                }
                val actions = FightGearRestore.restoreActions(FightGearRestore.snapshot(char, helper::getEquippedInSlot), target)
                if (actions.isEmpty()) return@runCatching
                ctx.status("Restoring ${actions.size} gear slot(s) for ${task.monsterName}...")
                val after = helper.retrieveAndEquipItems(ctx.character, actions)
                if (FightGearRestore.restoreActions(FightGearRestore.snapshot(after, helper::getEquippedInSlot), target).isNotEmpty()) {
                    ctx.status("Prepared gear no longer available — re-optimizing...")
                    optimizeFightAtStart(ctx, task)
                    snapshotFightGear(ctx)
                }
            }.onFailure { rethrowCancellation(it); ctx.status("Gear restore error: ${it.message}") }
        }

        /** Every planned item is equipped somewhere (ring/artifact slots may be realigned). */
        private fun planApplied(char: com.artifactsmmo.client.models.Character, plan: List<ActionHelper.EquipAction>): Boolean {
            val equipped = GearOptimizer.GEAR_SLOTS.map { helper.getEquippedInSlot(char, it.slot) }
                .groupingBy { it }.eachCount()
            return plan.groupingBy { it.itemCode }.eachCount().all { (code, n) -> (equipped[code] ?: 0) >= n }
        }

        /** Optimize the full loadout now (see [RuntimeFightLoadout]) and apply it. Best-effort. */
        private suspend fun optimizeFightAtStart(ctx: ExecContext, task: TaskType.Fight) {
            unwinnable.remove(ctx.taskId)
            runCatching {
                ctx.status("Optimizing loadout for ${task.monsterName}...")
                val result = runtimeLoadout.plan(ctx.character, ctx.taskId, task.monsterCode)
                val winRate = result.optimizedScore.winRate
                if (result.targetLoadout.isNotEmpty() && winRate < RuntimeFightLoadout.MIN_WIN_RATE) {
                    unwinnable[ctx.taskId] = "Best loadout only wins ${(winRate * 100).toInt()}% vs ${task.monsterName}"
                    return@runCatching
                }
                fighting.applyLoadout(ctx.character, task.monsterCode, result, ctx.status)
                ctx.status("Loadout ready for ${task.monsterName} (${(winRate * 100).toInt()}% win rate)")
            }.onFailure { rethrowCancellation(it); ctx.status("Loadout optimization error: ${it.message}") }
        }

        /**
         * Gathering/crafting don't use shared combat gear (runes, see [SharedGear]): unequip it
         * so the next bank visit (the task-start deposit, or any later deposit) returns it for
         * fighters. Skipped without a free inventory slot. Best-effort.
         */
        private suspend fun releaseSharedGear(ctx: ExecContext) {
            val task = legacy(ctx)
            if (task !is TaskType.Gather && task !is TaskType.EventGather && task !is TaskType.Craft) return
            if (!helper.sharedGearConfig.enabled || helper.sharedGearCodes.isEmpty()) return
            sharedGearChecked[ctx.character] = System.currentTimeMillis()
            runCatching {
                var char = helper.refreshCharacter(ctx.character)
                val equipped = GearOptimizer.GEAR_SLOTS.associate { it.slot to helper.getEquippedInSlot(char, it.slot) }
                for (slot in SharedGear.releaseSlots(equipped, helper.sharedGearCodes)) {
                    if (!SharedGear.hasRoomToUnequip(char)) {
                        ctx.status("No inventory room to return shared ${equipped[slot]} — keeping it for now")
                        break
                    }
                    ctx.status("Returning shared ${equipped[slot]} to the bank...")
                    char = helper.unequip(ctx.character, slot)
                }
            }.onFailure { rethrowCancellation(it); ctx.status("Shared gear release error: ${it.message}") }
        }

        /** Clear the inventory before starting — see [TaskStartDeposit]. Best-effort. */
        private suspend fun depositForTaskStart(ctx: ExecContext) {
            val task = legacy(ctx)
            runCatching {
                val char = helper.refreshCharacter(ctx.character)
                val keep = TaskStartDeposit.keepFor(task, char, useFoodCodes(task)) ?: return
                ctx.status("Depositing inventory before starting...")
                helper.depositInventoryExcept(ctx.character, keep, char)
            }.onFailure { rethrowCancellation(it); ctx.status("Pre-task deposit error: ${it.message}") }
        }

        /** Best tool (inventory or bank) before gathering. Best-effort. */
        private suspend fun ensureGatheringTool(ctx: ExecContext) {
            val skill = when (val task = legacy(ctx)) {
                is TaskType.Gather -> task.skill
                is TaskType.EventGather -> task.skill
                else -> return
            }
            runCatching { gathering.ensureBestTool(ctx.character, skill, ctx.status) }
                .onFailure { rethrowCancellation(it); ctx.status("Tool check error: ${it.message}") }
        }

        /**
         * Non-combat gear for gathering/crafting — skill speed (altar doll) first, then
         * prospecting or wisdom (see [StatGearOptimizer]). Best-effort, and cheap when nothing
         * needs to change: it only costs a bank trip when a better item is actually found.
         */
        private suspend fun ensureStatGear(ctx: ExecContext) {
            val task = legacy(ctx)
            if (task !is TaskType.Gather && task !is TaskType.EventGather && task !is TaskType.Craft) return
            runCatching {
                val char = helper.refreshCharacter(ctx.character)
                val goal = when (task) {
                    is TaskType.Gather -> StatGearOptimizer.gatheringGoal(char, helper, task.skill, task.resourceCode, requested = task.gearFocus)
                    is TaskType.EventGather -> StatGearOptimizer.gatheringGoal(char, helper, task.skill, task.resourceCode)
                    is TaskType.Craft -> StatGearOptimizer.Goal.crafting(
                        task.skill, com.artifactsmmo.client.utils.CharacterUtils.getSkillLevel(char, task.skill) ?: 0)
                    else -> return@runCatching
                }
                val actions = StatGearOptimizer.planFor(char, helper, helper.completedAchievements, goal)
                if (actions.isEmpty()) return@runCatching
                ctx.status("Optimizing gear for ${goal.label}...")
                var updated = helper.retrieveAndEquipItems(ctx.character, actions)
                // A competing character may have taken an item first (FCFS); re-plan once
                // against the refreshed bank rather than settling for a half-applied swap.
                if (actions.any { helper.getEquippedInSlot(updated, it.slot) != it.itemCode }) {
                    val retry = StatGearOptimizer.planFor(updated, helper, helper.completedAchievements, goal)
                    if (retry.isNotEmpty()) updated = helper.retrieveAndEquipItems(ctx.character, retry)
                }
            }.onFailure { rethrowCancellation(it); ctx.status("Stat gear error: ${it.message}") }
        }

        private suspend fun useFoodCodes(task: TaskType): Set<String> {
            val (monster, strategies, default) = when (task) {
                is TaskType.Fight -> Triple(task.monsterCode, task.dropStrategies, task.defaultDropStrategy)
                is TaskType.EventFight -> Triple(task.monsterCode, task.dropStrategies, task.defaultDropStrategy)
                else -> return emptySet()
            }
            return helper.findCookableDrops(monster)
                .filter { (strategies[it.rawCode] ?: default) == DropStrategy.COOK_AND_USE }
                .map { it.cookedCode }.toSet()
        }

        override suspend fun step(ctx: ExecContext): StepOutcome {
            unwinnable[ctx.taskId]?.let { return StepOutcome.Fail(it) }
            val task = legacy(ctx)
            // Long gathering/crafting tasks: re-check now and then (config may change, a
            // resumed task may have been claimed with gear still on).
            val checked = sharedGearChecked[ctx.character] ?: 0L
            if (System.currentTimeMillis() - checked >= SHARED_GEAR_CHECK_MILLIS) releaseSharedGear(ctx)
            val prev = ctx.previousChar
            val result = when (task) {
                is TaskType.Gather -> gathering.executeStep(ctx.character, task, ctx.status, prev)
                is TaskType.Fight -> fighting.executeStep(ctx.character, task, ctx.status, prev)
                is TaskType.Craft -> crafting.executeStep(ctx.character, task, ctx.status, prev)
                is TaskType.TaskMaster -> taskMaster.executeStep(ctx.character, task, ctx.status, prev)
                is TaskType.BankWithdraw -> bank.executeBankWithdraw(ctx.character, task, ctx.status)
                is TaskType.BankRecycle -> bank.executeBankRecycle(ctx.character, task, ctx.status)
                is TaskType.BankDelete -> bank.executeBankDelete(ctx.character, task, ctx.status)
                is TaskType.BankUse -> bank.executeBankUse(ctx.character, task, ctx.status)
                is TaskType.BankExpand -> bank.executeBankExpand(ctx.character, task, ctx.status)
                is TaskType.TaskExchange -> bank.executeTaskExchange(ctx.character, task, ctx.status)
                is TaskType.InventoryDeposit -> bank.executeInventoryDeposit(ctx.character, task, ctx.status)
                is TaskType.InventoryRecycle -> bank.executeInventoryRecycle(ctx.character, task, ctx.status)
                is TaskType.BulkBankWithdraw -> bank.executeBulkBankWithdraw(ctx.character, task, ctx.status)
                is TaskType.BulkInventoryDeposit -> bank.executeBulkInventoryDeposit(ctx.character, task, ctx.status)
                is TaskType.GoldTransfer -> bank.executeGoldTransfer(ctx.character, task, ctx.status)
                is TaskType.NpcBuy -> event.executeNpcBuyStep(ctx.character, task, ctx.status)
                is TaskType.EventGather -> event.executeGatherStep(ctx.character, task, { eventActive(task.eventCode) }, ctx.status, prev)
                is TaskType.EventNpc -> event.executeNpcStep(ctx.character, task, { eventActive(task.eventCode) }, ctx.status)
                is TaskType.EventFight -> event.executeEventFightStep(ctx.character, task, { eventActive(task.eventCode) }, ctx.status, prev)
                else -> return StepOutcome.Fail("Unsupported task type ${ctx.spec.typeName}")
            }
            return map(ctx, task, result)
        }

        override suspend fun cleanup(ctx: ExecContext) {
            unwinnable.remove(ctx.taskId)
            runCatching { LegacyCleanup(helper, ctx.character).run(legacy(ctx)) { ctx.status("Cleanup: $it") } }
                .onFailure { rethrowCancellation(it); ctx.status("Cleanup error: ${it.message}") }
            runtimeLoadout.forget(ctx.character, ctx.taskId)
        }

        private fun legacy(ctx: ExecContext): TaskType =
            SpecMapper.toLegacy(ctx.spec, craftedSoFar = ctx.state.crafted, recycledSoFar = ctx.state.recycled).let {
                if (it is TaskType.Fight) runtimeLoadout.applyTo(ctx.character, ctx.taskId, it) else it
            }

        private suspend fun map(ctx: ExecContext, task: TaskType, r: StepResult): StepOutcome {
            val s = ctx.state
            ctx.previousChar = null
            return when (r) {
                is StepResult.Gathered -> { ctx.previousChar = r.character; s.gathers++; StepOutcome.Continue() }
                is StepResult.FightWon -> {
                    ctx.previousChar = r.character; s.fightsWon++; s.consecutiveDeaths = 0; StepOutcome.Continue()
                }
                is StepResult.FightLost -> {
                    s.fightsLost++; s.consecutiveDeaths++
                    if (s.consecutiveDeaths < DEATH_LIMIT) return StepOutcome.Continue(5_000)
                    if (task is TaskType.TaskMaster) {
                        // Same as before: blacklist the monster, cancel the in-game task, keep going.
                        s.consecutiveDeaths = 0
                        val code = runCatching { helper.refreshCharacter(ctx.character).task }.getOrDefault("")
                        taskMaster.blacklistMonster(code)
                        taskMaster.cancelCurrentMonsterTask(ctx.character, task.type, ctx.status)
                        StepOutcome.Continue()
                    } else StepOutcome.Fail("Stopped after ${s.consecutiveDeaths} consecutive deaths (${r.message})")
                }
                is StepResult.Crafted -> { s.crafted += r.count; s.recycled += r.recycled; StepOutcome.Continue() }
                is StepResult.Banked -> { s.bankTrips++; StepOutcome.Continue() }
                is StepResult.CraftedAndBanked -> { s.crafted += r.craftCount; s.bankTrips++; StepOutcome.Continue() }
                is StepResult.Rested -> StepOutcome.Continue()
                is StepResult.Waiting -> StepOutcome.Continue(3_000)
                is StepResult.Error -> { ctx.status("Error: ${r.message}"); StepOutcome.Continue(10_000) }
                is StepResult.OutOfMaterials -> StepOutcome.Complete("Out of materials")
                is StepResult.CraftTaskComplete -> StepOutcome.Complete("Crafting target reached")
                is StepResult.QuickTaskComplete -> StepOutcome.Complete("Done")
                is StepResult.TaskMasterTaskCompleted -> { s.tasksCompleted++; StepOutcome.Continue() }
                is StepResult.TaskMasterTaskCancelled -> StepOutcome.Continue()
                is StepResult.TaskMasterNoViableTask -> StepOutcome.Fail("No viable task-master task")
                is StepResult.TooManyDeaths -> { s.consecutiveDeaths = 0; StepOutcome.Continue() }
                is StepResult.EventExpired -> StepOutcome.Complete("Event ended")
                is StepResult.NeedsRestock -> StepOutcome.Fail("Restock is only supported for boss fights")
                is StepResult.Failed -> StepOutcome.Fail(r.reason)
            }
        }
    }

    private companion object {
        const val DEATH_LIMIT = 3
        const val SHARED_GEAR_CHECK_MILLIS = 10 * 60_000L
    }
}

internal fun rethrowCancellation(t: Throwable) {
    if (t is kotlinx.coroutines.CancellationException) throw t
}
