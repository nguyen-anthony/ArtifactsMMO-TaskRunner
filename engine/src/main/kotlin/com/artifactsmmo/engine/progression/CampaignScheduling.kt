package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.CampaignRun

/** Deterministic readiness ranking inside fixed authority; never assigns characters or promises stock. */
internal object CampaignScheduling {
    fun choose(runs: List<CampaignRun>, snapshot: ProgressionSnapshot, bank: Map<String, Int>): CampaignRun =
        runs.minWith(compareBy<CampaignRun> { run ->
            val c = snapshot.characters.single { it.name == run.character }
            // Remaining approved levels across prerequisite stages and root training.
            val stages = run.stages.groupBy { it.skill }.entries.sumOf { (skill, rows) ->
                (rows.maxOf { it.targetLevel } - (c.levels[skill] ?: 0)).coerceAtLeast(0)
            }
            stages + (run.training?.let { ((it.targetLevel - (c.levels[it.skill] ?: 0)).coerceAtLeast(0)) } ?: 0)
        }.thenBy { run ->
            val c = snapshot.characters.single { it.name == run.character }
            val progress = snapshot.achievements.single { it.code == run.achievement }.let { a ->
                a.objectives.orEmpty().single { it.type == run.objectiveType && it.target == run.target && it.total == run.objectiveTotal }.let {
                    if (a.isCompleted) it.total else requireNotNull(it.progress)
                }
            }
            CampaignMaterials.plan(run, progress, run.training?.let { c.levels[it.skill] }, c.inventory, bank, c.levels)
                .shortages.values.sumOf { it.toLong() }
        }.thenBy { it.helpers.size }.thenBy { it.goalId })
}
