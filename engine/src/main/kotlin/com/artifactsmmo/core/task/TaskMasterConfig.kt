package com.artifactsmmo.core.task

import kotlinx.serialization.Serializable

/**
 * Task Master item-task settings (config kind `task_master`, key [KEY]). Item tasks for anything
 * on [skipItems] are cancelled (costs a tasks_coin) and re-rolled, like unwinnable monster tasks:
 * items to stockpile, or ones too expensive to reach (e.g. enchanted mushrooms behind a paid gate).
 */
@Serializable
data class TaskMasterConfig(
    /** Item codes (or resource codes) never gathered/traded for the Task Master. */
    val skipItems: List<String> = emptyList(),
    /** Also skip tasks whose item is crafted from a skipped item / gathered at a skipped resource. */
    val skipIngredients: Boolean = true,
    /** Buy item-task items from the Grand Exchange instead of gathering ([TaskMasterGeShortcut]). */
    val geBuy: TaskMasterGeBuy = TaskMasterGeBuy(),
) {
    fun sanitized() = copy(skipItems = skipItems.map(String::trim).filter(String::isNotEmpty).distinct(), geBuy = geBuy.sanitized())

    /**
     * Why an item task for [taskItem] must be skipped, or null. [source] supplies the raw
     * ingredients/resources only when [skipIngredients] is on.
     */
    suspend fun skipReason(taskItem: String, source: suspend () -> ActionHelper.TaskItemSource?): String? {
        if (skipItems.isEmpty()) return null
        if (taskItem in skipItems) return "$taskItem is on the Task Master skip list"
        if (!skipIngredients) return null
        val s = source() ?: return null
        val codes = s.allIngredients.flatMap { listOf(it.rawItemCode, it.resourceCode) }
            .ifEmpty { listOf(s.rawItemCode, s.resourceCode) }
        return codes.firstOrNull { it in skipItems }?.let { "$taskItem needs $it (on the Task Master skip list)" }
    }

    companion object { const val KEY = "default" }
}
