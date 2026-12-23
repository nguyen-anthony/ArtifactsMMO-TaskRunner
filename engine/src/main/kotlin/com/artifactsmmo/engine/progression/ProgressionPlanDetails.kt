package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.*
import com.artifactsmmo.domain.progression.*
import java.time.Instant
import kotlin.math.ceil

/** Explanatory batch bills and prerequisites only. Each goal's bill is independent, not a reservation. */
internal class ProgressionPlanDetails(
    private val s: ProgressionSnapshot,
    private val config: ProgressionConfig,
    private val work: ProgressionWorkContext,
) {
    private val items = s.items.associateBy { it.code }
    private val workers = s.characters.filter { it.enabled && it.name !in config.excludedCharacters }

    fun enrich(plan: ProgressionPlan): ProgressionPlan {
        val recommendations = plan.recommendations.map { r ->
            val craft = items[r.code]?.craft?.takeIf { r.action == "craft" || r.action == "train_craft" }
            val c = s.characters.firstOrNull { it.name == r.character }
            val materials = craft?.let { bill(it, r.quantity ?: 1, c) }.orEmpty()
            val blockers = r.blockers + when {
                r.status == GoalStatus.WAITING_EVENT -> listOf(ProgressionBlocker.EVENT)
                r.status == GoalStatus.NEEDS_REVIEW -> listOf(ProgressionBlocker.SAFETY_REVIEW)
                r.status == GoalStatus.BLOCKED && r.character == null -> listOf(ProgressionBlocker.CHARACTER_ALLOCATION)
                else -> emptyList()
            } + if (materials.any { it.shortage > 0 }) listOf(ProgressionBlocker.MATERIALS) else emptyList()
            val windows = s.activeEvents.filter { it.contentCode == r.code }.map {
                "Event ${it.code} expires ${it.expiresAtMillis?.let { t -> Instant.ofEpochMilli(t).toString() } ?: "at an unknown time"}; travel and preparation must fit its window."
            }
            r.copy(materials = materials, blockers = blockers.distinct(), prerequisites = r.prerequisites + windows,
                status = if (r.action == "train_craft" && r.status == GoalStatus.PROPOSED && materials.any { it.shortage > 0 }) GoalStatus.BLOCKED else r.status)
        }
        val goals = plan.goals.map { goal ->
            if (goal.status == GoalStatus.COMPLETE || goal.status == GoalStatus.UNKNOWN) return@map goal.copy(
                blockers = if (goal.status == GoalStatus.UNKNOWN) listOf(ProgressionBlocker.UNKNOWN_DATA) else emptyList())
            val linked = recommendations.filter { goal.id in it.goalIds }
            val target = goal.target
            val recipe = items[goal.target]?.craft?.takeIf { goal.type == "crafting" }
            val assignedCrafter = linked.firstOrNull { it.action == "craft" && it.code == target }?.character
            val crafter = recipe?.skill?.let { skill ->
                workers.filter { it.allowedTypes?.contains("craft") != false &&
                    (skill !in EQUIPMENT || it.name == config.equipmentCrafter) }
                    .sortedWith(compareByDescending<ProgressionCharacter> { (it.levels[skill] ?: 0) >= (recipe.level ?: 1) }
                        .thenByDescending { it.name == assignedCrafter }
                        .thenByDescending { it.name == when (skill) {
                        "cooking" -> config.leadCook; "alchemy" -> config.leadAlchemist; else -> config.equipmentCrafter
                    } }.thenByDescending { it.levels[skill] ?: 0 }).firstOrNull()
            }
            val quantity = recipe?.let { boundedOutput(goal.remaining ?: 1, it) }
            val materials = if (recipe != null) bill(recipe, quantity!!, crafter) else emptyList()
            val dependencies = mutableListOf<ProgressionDependency>()
            if (recipe != null && target != null) {
                linked.filter { it.action.startsWith("train_") }.forEach { r ->
                    dependencies += ProgressionDependency(r.action, r.code, r.quantity, r.skill, r.targetLevel, r.reason)
                }
                val skill = recipe.skill
                val required = recipe.level
                if (skill != null && required != null && (crafter?.levels?.get(skill) ?: 0) < required) {
                    dependencies += ProgressionDependency("skill_unlock", target, skill = skill, targetLevel = required,
                        detail = "${crafter?.name ?: "Configured specialist"} needs $skill $required before the achievement craft.")
                }
                val pool = s.availableBank.toMutableMap()
                crafter?.inventory?.forEach { (code, n) -> pool[code] = (pool[code] ?: 0) + n }
                recipe.items.forEach { ingredient -> obtain(ingredient.code, ingredient.quantity * batches(quantity!!, recipe), pool, emptySet(), dependencies) }
                dependencies += ProgressionDependency("craft", target, quantity, skill,
                    detail = "Craft new output for lifetime credit; owning finished output does not substitute for this action.")
            } else linked.forEach { r ->
                dependencies += ProgressionDependency(r.action, r.code, r.quantity, r.skill, r.targetLevel, r.reason)
            }
            dependencies += ProgressionDependency("achievement", goal.achievementCode,
                detail = "Re-read official ${goal.type} progress; a queue completion is not achievement completion.")
            val blockers = linked.flatMap { it.blockers } + listOfNotNull(
                if (goal.status == GoalStatus.WAITING_WORK) ProgressionBlocker.EXISTING_WORK else null,
                if (recipe != null && recipe.skill in EQUIPMENT && config.equipmentCrafter == null) ProgressionBlocker.ROLE else null,
                if (recipe != null && (crafter?.levels?.get(recipe.skill) ?: 0) < (recipe.level ?: 1)) ProgressionBlocker.SKILL else null,
                if (materials.any { it.shortage > 0 }) ProgressionBlocker.MATERIALS else null,
            )
            val trainee = crafter ?: if (goal.type == "gathering" && target != null) s.resources
                .filter { r -> r.drops.any { it.code == target } }.minByOrNull { it.level }?.let { node ->
                    workers.filter { it.allowedTypes?.contains("gather") != false }.maxWithOrNull(
                        compareBy<ProgressionCharacter> { it.levels[node.skill] ?: 0 }.thenBy { it.name })
                } else null
            val ladder = if (target != null && goal.status != GoalStatus.WAITING_WORK && (goal.remaining ?: 0) > 0 &&
                goal.type in setOf("crafting", "gathering") && trainee != null) {
                if (goal.type == "crafting") CampaignLadders.suggestShared(s, config, target, trainee, workers)
                else CampaignLadders.suggest(s, config, goal.type, target, trainee)
            } else null
            goal.copy(materials = materials, dependencies = dependencies, blockers = blockers.distinct(),
                status = if (linked.isNotEmpty() && linked.all { it.status == GoalStatus.BLOCKED }) GoalStatus.BLOCKED else goal.status,
                materialCharacter = crafter?.name, ladder = ladder,
                existingTaskIds = (goal.existingTaskIds + linked.flatMap { it.existingTaskIds }).distinct())
        }
        return plan.copy(goals = goals, recommendations = recommendations, offerings = offeringPreviews(goals),
            warnings = plan.warnings + "Material bills are independent bounded batches. Queued output and pending rewards are not usable stock; queued consumers are shown but not fully reserved.")
    }

    private fun material(code: String, required: Int, c: ProgressionCharacter?): ProgressionMaterial {
        val available = (s.availableBank[code] ?: 0).coerceAtLeast(0)
        val inventory = (c?.inventory?.get(code) ?: 0).coerceAtLeast(0)
        return ProgressionMaterial(code, required, available, inventory,
            ((s.bankItems[code] ?: 0) - available).coerceAtLeast(0), (required - available - inventory).coerceAtLeast(0),
            s.pendingItems[code] ?: 0, work.producing(code), work.consuming(code))
    }

    private fun bill(recipe: CraftInfo, output: Int, c: ProgressionCharacter?): List<ProgressionMaterial> =
        recipe.items.groupBy { it.code }.map { (code, ingredients) ->
            material(code, ingredients.sumOf { it.quantity } * batches(output, recipe), c)
        }

    /** Sibling branches share a stock pool; chains explain missing intermediate and leaf inputs. */
    private fun obtain(code: String, quantity: Int, pool: MutableMap<String, Int>, path: Set<String>, out: MutableList<ProgressionDependency>) {
        val owned = minOf(pool[code] ?: 0, quantity).coerceAtLeast(0)
        pool[code] = (pool[code] ?: 0) - owned
        val need = quantity - owned
        if (need <= 0) return
        val producing = work.producing(code)
        if (producing.isNotEmpty()) {
            out += ProgressionDependency("wait_for_work", code, need,
                detail = "Related production ${producing.joinToString { "#$it" }} exists. Recheck actual stock, not promised output.")
            return
        }
        if (code in path || path.size >= 12) {
            out += ProgressionDependency("source_review", code, need, detail = "Recipe cycle/depth limit; no automatic purchase or deletion.")
            return
        }
        val craft = items[code]?.craft
        if (craft != null && craft.items.isNotEmpty()) {
            val n = batches(need, craft)
            craft.items.forEach { obtain(it.code, it.quantity * n, pool, path + code, out) }
            out += ProgressionDependency("craft_material", code, n * yield(craft), craft.skill, craft.level,
                "Produce missing intermediate material; confirm a qualified crafter, workshop and item gates.")
            pool[code] = (pool[code] ?: 0) + n * yield(craft) - need
            return
        }
        val node = s.resources.filter { it.drops.any { it.code == code } }.minWithOrNull(
            compareBy<Resource> { eventWaiting(it.code) }.thenBy { it.drops.first { it.code == code }.rate }.thenBy { it.level })
        if (node != null) out += ProgressionDependency(if (eventWaiting(node.code)) "wait_for_event" else "gather", node.code,
            need, node.skill, node.level, "Source $need $code; this is item demand, not a guaranteed number of gathering actions. Validate skill/access.")
        else out += ProgressionDependency("source_review", code, need,
            detail = "Review combat/NPC/GE source and safety. Purchases and campaign execution remain disabled.")
    }

    private fun offeringPreviews(goals: List<ProgressionGoal>): List<ProgressionOfferingPreview> = workers.flatMap { c ->
        val rotation = s.offerings[c.name] ?: return@flatMap emptyList()
        val expiry = parseTime(rotation.expiresAt) ?: return@flatMap emptyList()
        if (expiry <= s.capturedAtMillis) return@flatMap emptyList()
        rotation.offerings.groupBy { it.category }.mapNotNull { (category, options) ->
            if (category in rotation.completedCategories || rotation.selectedOfferings.any { it.category == category && it.isCompleted }) return@mapNotNull null
            val selected = rotation.selectedOfferings.firstOrNull { it.category == category }
            val level = c.levels[category] ?: return@mapNotNull null
            // Preserve an accepted bracket; otherwise prefer ready inputs and the current XP bracket.
            val choice = if (selected != null) options.firstOrNull { it.id == selected.offeringId } else
                options.minWithOrNull(compareBy<SeasonalOffering> {
                    material(it.requirement.code, it.requirement.quantity, c).shortage > 0
                }.thenBy { level !in it.levelMin..it.levelMax }.thenBy { it.requirement.quantity }.thenBy { it.id })
            choice ?: return@mapNotNull null
            val requirement = selected?.requirement ?: choice.requirement
            val favor = selected?.favor ?: choice.favor
            val m = material(requirement.code, requirement.quantity, c)
            val existing = work.daily(c.name, category, choice.id)
            val status = when {
                existing.isNotEmpty() -> GoalStatus.WAITING_WORK
                eventWaiting(favor.targetCode) && m.shortage > 0 -> GoalStatus.WAITING_EVENT
                else -> GoalStatus.NEEDS_REVIEW
            }
            val linked = goals.filter { it.status != GoalStatus.COMPLETE && (it.type == "favor" ||
                it.target == requirement.code || (it.type == "combat_kill" && it.target == favor.targetCode)) }.map { it.id }
            val detail = when {
                existing.isNotEmpty() -> "An existing daily-offering task covers this character/category. Do not accept another bracket."
                selected != null && m.shortage == 0 -> "Accepted offering has sufficient unreserved inputs in this snapshot; review altar travel and capacity before hand-in."
                selected != null -> "Keep the accepted bracket and source ${m.shortage} more ${requirement.code}; do not replace its favor."
                m.shortage == 0 -> "Inputs are available. Review this bracket for a daily completion; acceptance/hand-in are not performed."
                else -> "Candidate only: source ${m.shortage} more ${requirement.code}. Skill, route, combat and time feasibility still need review."
            }
            ProgressionOfferingPreview(c.name, rotation.date, expiry, category, choice.id, selected != null, status,
                m, favor.targetType, favor.targetCode, linked, existing, detail)
        }
    }

    private fun eventWaiting(content: String): Boolean = s.events.any { it.content.code == content } &&
        s.events.none { it.content.code == content && it.code in s.activeEventCodes }
    private fun yield(craft: CraftInfo) = (craft.quantity ?: 1).coerceAtLeast(1)
    private fun batches(output: Int, craft: CraftInfo) = ceil(output.toDouble() / yield(craft)).toInt().coerceAtLeast(1)
    private fun boundedOutput(output: Int, craft: CraftInfo) = minOf(batches(output, craft), 25) * yield(craft)

    companion object {
        private val EQUIPMENT = setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")
        internal fun parseTime(value: String?): Long? = try { value?.let { Instant.parse(it).toEpochMilli() } }
        catch (_: java.time.format.DateTimeParseException) { null }
    }
}
