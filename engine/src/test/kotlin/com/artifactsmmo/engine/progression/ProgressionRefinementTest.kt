package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.*
import com.artifactsmmo.domain.progression.*
import com.artifactsmmo.domain.queue.*
import com.artifactsmmo.domain.task.*
import kotlin.test.*

class ProgressionRefinementTest {
    private val planner = ProgressionPlanner()
    private val config = ProgressionFixtures.config

    private fun task(id: Long, spec: TaskSpec, status: TaskStatus = TaskStatus.PENDING) = QueuedTask(
        id, spec.typeName, spec.toJson(), 75, TaskSource.MANUAL, status, assignedCharacter = "crafter",
        createdAtMillis = 0, updatedAtMillis = 0)
    private fun craftGoal(code: String = "potion", quantity: Int = 5) =
        ProgressionFixtures.achievement(type = "crafting", target = code, total = quantity, progress = 0)

    @Test fun `goal identities survive objective ordering progress and patch versions but not seasons`() {
        val first = AchievementObjective("crafting", "potion", 5, 1)
        val second = AchievementObjective("gathering", "ore", 100, 2)
        val achievement = ProgressionFixtures.achievement().copy(objectives = listOf(first, second))
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(achievement))
        val original = planner.plan(s, config).goals.associate { it.type to it.id }
        val reordered = s.copy(achievements = listOf(achievement.copy(objectives = listOf(second.copy(progress = 3), first))),
            status = s.status.copy(version = "9.0.1"))
        assertEquals(original, planner.plan(reordered, config).goals.associate { it.type to it.id })
        assertNotEquals(original, planner.plan(s.copy(status = GameStatus("10.0", GameSeason(10, "Next"))), config).goals.associate { it.type to it.id })
        ProgressionSnapshotReader.validateAchievements(listOf(achievement), reordered.achievements)
    }

    @Test fun `queued achievement craft suppresses duplicate even when its materials are missing`() {
        val row = task(7, TaskSpec.Craft("alchemy", "potion", mode = CraftMode.BANK, targetQuantity = 5))
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal()),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30)), queuedTasks = listOf(row))
        val p = planner.plan(s, config)
        assertEquals(GoalStatus.WAITING_WORK, p.goals.single().status)
        assertEquals(listOf(7L), p.goals.single().existingTaskIds)
        assertTrue(p.recommendations.isEmpty())
        assertEquals(5, p.goals.single().remaining)
        assertEquals(row, s.queuedTasks.single())
        assertEquals("manual", p.existingWork.single().source)
        assertEquals(75, p.existingWork.single().priority)
    }

    @Test fun `pending raw production is linked without being counted as stock`() {
        val row = task(8, TaskSpec.Gather("mining", "ore_rocks"))
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal(quantity = 5)),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30)),
            bankItems = mapOf("ore" to 5), availableBank = mapOf("ore" to 3), pendingItems = mapOf("ore" to 100),
            characters = listOf(ProgressionFixtures.character().copy(inventory = mapOf("ore" to 1))), queuedTasks = listOf(row))
        val p = planner.plan(s, config)
        val m = p.goals.single().materials.single()
        assertEquals(10, m.required)
        assertEquals(3, m.bankAvailable)
        assertEquals(1, m.inventoryAvailable)
        assertEquals(2, m.bankReserved)
        assertEquals(100, m.pending)
        assertEquals(6, m.shortage)
        assertEquals(listOf(8L), m.producingTaskIds)
        assertEquals(GoalStatus.WAITING_WORK, p.recommendations.single().status)
        assertNull(p.recommendations.single().character)
    }

    @Test fun `recycling can advance lifetime crafts but is not bank production`() {
        val row = task(9, TaskSpec.Craft("mining", "bar", mode = CraftMode.RECYCLE, targetQuantity = 20))
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal()),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30, "bar"), ProgressionFixtures.item("bar", "mining", 30)),
            bankItems = mapOf("ore" to 10), availableBank = mapOf("ore" to 10), queuedTasks = listOf(row))
        val p = planner.plan(s, config)
        assertTrue(p.goals.single().materials.single().producingTaskIds.isEmpty())
        assertTrue(p.recommendations.none { it.status == GoalStatus.WAITING_WORK })
        val lifetime = s.copy(achievements = listOf(craftGoal("bar")))
        assertEquals(GoalStatus.WAITING_WORK, planner.plan(lifetime, config).goals.single().status)
    }

    @Test fun `processed gathering does not promise raw material stock`() {
        val row = task(11, TaskSpec.Gather("mining", "ore_rocks", targetItemCode = "bar"))
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal()),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30)), queuedTasks = listOf(row))
        val p = planner.plan(s, config)
        assertTrue(p.goals.single().materials.single().producingTaskIds.isEmpty())
        assertTrue(p.recommendations.none { it.status == GoalStatus.WAITING_WORK })
        assertEquals(GoalStatus.WAITING_WORK, planner.plan(s.copy(achievements = ProgressionFixtures.snapshot().achievements), config).goals.single().status)
    }

    @Test fun `dependencies account for sibling stock once and retain intermediate craft chain`() {
        val sword = ProgressionFixtures.item("sword", "weaponcrafting", 30).copy(craft = CraftInfo("weaponcrafting", 30,
            listOf(SimpleItem("bar", 1), SimpleItem("plate", 1)), 1))
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal("sword", 1)),
            items = listOf(sword, ProgressionFixtures.item("bar", "mining", 30), ProgressionFixtures.item("plate", "mining", 30)),
            bankItems = mapOf("ore" to 3), availableBank = mapOf("ore" to 3))
        val goal = planner.plan(s, config).goals.single()
        assertEquals(setOf("bar", "plate"), goal.materials.map { it.code }.toSet())
        assertEquals(1, goal.dependencies.filter { it.action == "gather" }.sumOf { it.quantity ?: 0 })
        assertEquals(setOf("bar", "plate"), goal.dependencies.filter { it.action == "craft_material" }.map { it.code }.toSet())
        assertEquals("craft", goal.dependencies[goal.dependencies.lastIndex - 1].action)
        assertEquals("achievement", goal.dependencies.last().action)
    }

    @Test fun `training bill is bounded by recipe yield and distinguishes skill and material blockers`() {
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal("necklace", 1)),
            items = listOf(ProgressionFixtures.item("training", "jewelrycrafting", 30, yield = 2),
                ProgressionFixtures.item("necklace", "jewelrycrafting", 35)))
        val p = planner.plan(s, config)
        val r = p.recommendations.single()
        assertEquals(50, r.quantity)
        assertEquals(50, r.materials.single().required)
        assertEquals(GoalStatus.BLOCKED, r.status)
        assertTrue(ProgressionBlocker.MATERIALS in r.blockers)
        assertTrue(ProgressionBlocker.SKILL in p.goals.single().blockers)
        assertEquals(35, p.goals.single().dependencies.first { it.action == "skill_unlock" }.targetLevel)
    }

    @Test fun `material bill selects a qualified helper instead of inventing a lead skill gate`() {
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal()),
            items = listOf(ProgressionFixtures.item("potion", "cooking", 30)),
            characters = listOf(ProgressionFixtures.character().copy(levels = ProgressionFixtures.character().levels + ("cooking" to 20)),
                ProgressionFixtures.character("helper")))
        val p = planner.plan(s, config.copy(leadCook = "crafter"))
        assertEquals("helper", p.goals.single().materialCharacter)
        assertFalse(ProgressionBlocker.SKILL in p.goals.single().blockers)
    }

    @Test fun `future work is visible but terminal and expired work do not suppress proposals`() {
        val spec = TaskSpec.Gather("mining", "ore_rocks")
        val future = task(1, spec, TaskStatus.SUSPENDED).copy(notBeforeMillis = 100_000)
        val base = ProgressionFixtures.snapshot()
        val p = planner.plan(base.copy(queuedTasks = listOf(future)), config)
        assertEquals(GoalStatus.WAITING_WORK, p.goals.single().status)
        assertEquals(100_000L, p.existingWork.single().notBeforeMillis)
        val terminal = task(2, spec, TaskStatus.COMPLETED)
        val expired = task(3, spec).copy(expiresAtMillis = 999)
        val ready = planner.plan(base.copy(queuedTasks = listOf(terminal, expired)), config)
        assertEquals(GoalStatus.PROPOSED, ready.recommendations.single().status)
        assertTrue(ready.existingWork.isEmpty())
    }

    @Test fun `unknown or truncated queue disables unmatched assignments`() {
        val s = ProgressionFixtures.snapshot()
        val incomplete = planner.plan(s.copy(queueCoverageComplete = false), config)
        assertFalse(incomplete.queueCoverageComplete)
        assertEquals(GoalStatus.NEEDS_REVIEW, incomplete.recommendations.single().status)
        assertNull(incomplete.recommendations.single().character)
        val malformed = task(1, TaskSpec.ToolKitSync).copy(type = "future_task")
        val p = planner.plan(s.copy(queuedTasks = listOf(malformed)), config)
        assertFalse(p.queueCoverageComplete)
        assertFalse(p.existingWork.single().understood)
        assertNull(p.recommendations.single().character)
    }

    @Test fun `queued consumers are visible but do not inflate future demand or stock`() {
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(craftGoal(quantity = 1)),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30)),
            queuedTasks = listOf(task(5, TaskSpec.GeSell("ore", 5, 10))),
            bankItems = mapOf("ore" to 2), availableBank = mapOf("ore" to 2))
        val m = planner.plan(s, config).goals.single().materials.single()
        assertEquals(listOf(5L), m.consumingTaskIds)
        assertEquals(0, m.shortage)
    }

    private fun offering(id: String, code: String, min: Int = 31, max: Int = 40) = SeasonalOffering(id, "mining", "resource", min, max,
        OfferingRequirement(code, 10), OfferingFavor("resource", "ore_rocks"))
    private fun rotation(options: List<SeasonalOffering>, selected: List<SelectedOffering> = emptyList()) = CharacterSeasonalOfferings(
        "1970-01-01", "1970-01-02T00:00:00Z", offerings = options, selectedOfferings = selected)

    @Test fun `accepted daily bracket is preserved even when another is ready`() {
        val accepted = offering("accepted", "missing")
        val ready = offering("ready", "ore")
        val state = rotation(listOf(ready, accepted), listOf(SelectedOffering("accepted", "mining", "accepted", requirement = accepted.requirement, favor = accepted.favor)))
        val s = ProgressionFixtures.snapshot().copy(offerings = mapOf("crafter" to state), bankItems = mapOf("ore" to 10), availableBank = mapOf("ore" to 10))
        val p = planner.plan(s, config).offerings.single()
        assertTrue(p.accepted)
        assertEquals("accepted", p.offeringId)
        assertEquals(10, p.material.shortage)
    }

    @Test fun `daily candidate prefers ready input and honors completed categories and queue work`() {
        val option = offering("ready", "ore", 21, 30)
        val state = rotation(listOf(offering("hard", "missing"), option))
        val s = ProgressionFixtures.snapshot().copy(offerings = mapOf("crafter" to state), bankItems = mapOf("ore" to 10), availableBank = mapOf("ore" to 10))
        assertEquals("ready", planner.plan(s, config).offerings.single().offeringId)
        val row = task(4, TaskSpec.DailyOffering(categories = listOf("mining")))
        val existing = planner.plan(s.copy(queuedTasks = listOf(row)), config).offerings.single()
        assertEquals(GoalStatus.WAITING_WORK, existing.status)
        assertEquals(listOf(4L), existing.existingTaskIds)
        assertTrue(planner.plan(s.copy(offerings = mapOf("crafter" to state.copy(completedCategories = listOf("mining")))), config).offerings.isEmpty())
        assertTrue(planner.plan(s.copy(capturedAtMillis = 86_400_000), config).offerings.isEmpty())
    }

    @Test fun `event expiration is added to proposal prerequisites without changing event settings`() {
        val event = ProgressionEventWindow("ore_event", "Ore event", "ore_rocks", "resource", 100_000)
        val s = ProgressionFixtures.snapshot().copy(activeEvents = listOf(event), activeEventCodes = setOf("ore_event"))
        val p = planner.plan(s, config)
        assertEquals(listOf(event), p.activeEvents)
        assertTrue(p.recommendations.single().prerequisites.any { "ore_event expires" in it })
    }
}
