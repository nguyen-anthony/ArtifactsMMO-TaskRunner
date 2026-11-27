package com.artifactsmmo.engine.worker

import com.artifactsmmo.core.task.BankReserver
import com.artifactsmmo.core.task.GearOptimizer
import com.artifactsmmo.core.task.TaskType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Full gear optimization for fight tasks queued without a loadout (e.g. "Several
 * characters…" in New Task), so they don't fall back to the weapon-only heuristic.
 *
 * Planning is serialized and each plan reserves the bank items it will withdraw under the
 * task's owner key, so characters starting together don't all plan on the same scarce
 * items (e.g. only 6 ring_of_the_adept for 5 characters x 2 ring slots).
 */
class RuntimeFightLoadout(
    private val reserver: BankReserver,
    /** Optimize [monster] for [character]; reads the bank minus other characters' claims. */
    private val optimize: suspend (character: String, monster: String) -> GearOptimizer.OptimizationResult,
) {
    data class Plan(val taskId: Long, val monsterCode: String, val result: GearOptimizer.OptimizationResult)

    private val mutex = Mutex()
    private val plans = ConcurrentHashMap<String, Plan>()

    suspend fun plan(character: String, taskId: Long, monsterCode: String): GearOptimizer.OptimizationResult =
        mutex.withLock {
            val result = optimize(character, monsterCode)
            reserver.reserve(BankReserver.taskOwner(taskId), setOf(character), bankDemand(result))
            plans[character] = Plan(taskId, monsterCode, result)
            result
        }

    fun planFor(character: String, taskId: Long): Plan? = plans[character]?.takeIf { it.taskId == taskId }

    /** The fight with this task's runtime utilities (for refills), marked optimized. */
    fun applyTo(character: String, taskId: Long, task: TaskType.Fight): TaskType.Fight {
        val plan = planFor(character, taskId)?.takeIf { it.monsterCode == task.monsterCode } ?: return task
        return task.copy(utilityActions = plan.result.utilityActions, loadoutOptimized = true)
    }

    fun forget(character: String, taskId: Long) {
        plans.computeIfPresent(character) { _, p -> p.takeIf { it.taskId != taskId } }
    }

    companion object {
        /** Win rate below which an optimized manual fight fails instead of dying repeatedly. */
        const val MIN_WIN_RATE = 0.5

        fun bankDemand(result: GearOptimizer.OptimizationResult): Map<String, Int> {
            val out = mutableMapOf<String, Int>()
            result.equipActions.filter { it.source == "bank" }.forEach { out.merge(it.itemCode, 1, Int::plus) }
            result.utilityActions.filter { it.source == "bank" && it.quantity > 0 }
                .forEach { out.merge(it.itemCode, it.quantity, Int::plus) }
            return out
        }
    }
}
