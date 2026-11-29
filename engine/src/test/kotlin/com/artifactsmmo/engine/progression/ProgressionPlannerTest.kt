package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.models.*
import com.artifactsmmo.domain.progression.*
import kotlin.test.*

internal object ProgressionFixtures {
    fun item(code: String, skill: String, level: Int, ingredient: String = "ore", cost: Int = 2, yield: Int = 1) = Item(
        code, code, level, "resource", "", "", craft = CraftInfo(skill, level, listOf(SimpleItem(ingredient, cost)), yield), tradeable = true)
    fun achievement(code: String = "gather", type: String = "gathering", target: String? = "ore", total: Int = 100, progress: Int? = 10,
                    completed: Boolean = false) = Achievement(code, if (completed) "2026-11-29T00:00:00Z" else null,
        name = code, points = 1, objectives = listOf(AchievementObjective(type, target, total, progress)))
    fun character(name: String = "crafter", level: Int = 40, craft: Int = 32) = ProgressionCharacter(name,
        mapOf("combat" to level, "mining" to level, "woodcutting" to level, "fishing" to level,
            "cooking" to level, "alchemy" to level, "weaponcrafting" to craft, "gearcrafting" to craft, "jewelrycrafting" to craft))
    fun snapshot() = ProgressionSnapshot(1_000, GameStatus("9.0.0", GameSeason(9, "Altar of Sacrifice")),
        listOf(achievement()), listOf(character()), listOf(item("bar", "mining", 30)),
        listOf(Resource("Ore", "ore_rocks", "mining", 40, listOf(DropRate("ore", 1, 1, 1)))),
        emptyList(), emptyList(), emptyList(), Bank(50, 0, 3500, 1000), emptyMap(), emptyMap())
    val config = ProgressionConfig(enabled = true, equipmentCrafter = "crafter")
}

class ProgressionPlannerTest {
    private val planner = ProgressionPlanner()

    @Test fun `mid-season gather uses current levels and lifetime progress not bank stock`() {
        val s = ProgressionFixtures.snapshot().copy(bankItems = mapOf("ore" to 10_000), availableBank = mapOf("ore" to 10_000))
        val plan = planner.plan(s, ProgressionFixtures.config)
        assertEquals(40, plan.characters.single().levels["combat"])
        assertEquals(90, plan.goals.single().remaining)
        assertEquals(10_000, plan.goals.single().owned)
        assertEquals("ore_rocks", plan.recommendations.single().code)
        assertEquals("crafter", plan.recommendations.single().character)
        assertFalse(plan.finished)
    }

    @Test fun `current crafter gets next unlock not fresh-account training`() {
        val s = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement(type = "crafting", target = "necklace", total = 1, progress = 0)),
            items = listOf(ProgressionFixtures.item("training", "jewelrycrafting", 30), ProgressionFixtures.item("necklace", "jewelrycrafting", 35)))
        val r = planner.plan(s, ProgressionFixtures.config).recommendations.single()
        assertEquals("train_craft", r.action)
        assertEquals("training", r.code)
        assertEquals(35, r.targetLevel)
        assertTrue(r.reason.contains("from 32"))
    }

    @Test fun `owned achievement craft still requires crafting and respects recipe yield`() {
        val s = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement(type = "crafting", target = "potion", total = 5, progress = 0)),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30, yield = 2)),
            bankItems = mapOf("potion" to 100, "ore" to 6), availableBank = mapOf("potion" to 100, "ore" to 6))
        val r = planner.plan(s, ProgressionFixtures.config).recommendations.single()
        assertEquals("craft", r.action)
        assertEquals(6, r.quantity)
    }

    @Test fun `unknown progress does not become zero or generate work`() {
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(ProgressionFixtures.achievement(progress = null)))
        val plan = planner.plan(s, ProgressionFixtures.config)
        assertEquals(GoalStatus.UNKNOWN, plan.goals.single().status)
        assertNull(plan.goals.single().remaining)
        assertTrue(plan.recommendations.isEmpty())
    }

    @Test fun `completed account has no recommendations and derives points from official flags`() {
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(ProgressionFixtures.achievement(completed = true, progress = null)))
        val plan = planner.plan(s, ProgressionFixtures.config)
        assertTrue(plan.finished)
        assertEquals(1, plan.points)
        assertTrue(plan.recommendations.isEmpty())
    }

    @Test fun `overlapping lifetime objectives merge by maximum remaining demand`() {
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(
            ProgressionFixtures.achievement("first", total = 100, progress = 10),
            ProgressionFixtures.achievement("second", total = 1000, progress = 10)))
        val r = planner.plan(s, ProgressionFixtures.config).recommendations.single()
        assertEquals(990, r.quantity)
        assertEquals(2, r.goalIds.size)
    }

    @Test fun `different drop units from the same resource are not merged into one count`() {
        val s = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement(), ProgressionFixtures.achievement("pearls", target = "pearl")),
            resources = listOf(Resource("Ore", "ore_rocks", "mining", 40,
                listOf(DropRate("ore", 1, 1, 1), DropRate("pearl", 100, 1, 1)))))
        val rs = planner.plan(s, ProgressionFixtures.config).recommendations
        assertEquals(2, rs.size)
        assertEquals(setOf("ore", "pearl"), rs.map { it.quantityTarget }.toSet())
    }

    @Test fun `event-only gathering waits without assigning a worker`() {
        val s = ProgressionFixtures.snapshot().copy(events = listOf(EventDefinition("Event", "ore_event",
            EventContent("resource", "ore_rocks"), emptyList(), 60, 2000)))
        val r = planner.plan(s, ProgressionFixtures.config).recommendations.single()
        assertEquals(GoalStatus.WAITING_EVENT, r.status)
        assertNull(r.character)
    }

    @Test fun `missing specialist role blocks craft rather than choosing arbitrary character`() {
        val s = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement(type = "crafting", target = "sword", total = 1, progress = 0)),
            items = listOf(ProgressionFixtures.item("sword", "weaponcrafting", 30)), bankItems = mapOf("ore" to 2), availableBank = mapOf("ore" to 2))
        val plan = planner.plan(s, ProgressionConfig(enabled = true))
        assertEquals(GoalStatus.BLOCKED, plan.goals.single().status)
        assertTrue(plan.recommendations.isEmpty())
    }

    @Test fun `soft spread permits a qualified ahead character when others cannot gather`() {
        val s = ProgressionFixtures.snapshot().copy(characters = listOf(
            ProgressionFixtures.character("crafter", level = 40), ProgressionFixtures.character("helper", level = 20)))
        assertEquals("crafter", planner.plan(s, ProgressionFixtures.config).recommendations.single().character)
    }

    @Test fun `excluded or disabled workers are not assigned`() {
        val s = ProgressionFixtures.snapshot().copy(characters = listOf(ProgressionFixtures.character("helper")))
        val plan = planner.plan(s, ProgressionConfig(enabled = true, excludedCharacters = setOf("helper")))
        assertTrue(plan.recommendations.none { it.character != null })
    }

    @Test fun `one bank stack cannot fund two proposed crafts`() {
        val s = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement("a", "crafting", "one", 1, 0), ProgressionFixtures.achievement("b", "crafting", "two", 1, 0)),
            characters = listOf(ProgressionFixtures.character("crafter"), ProgressionFixtures.character("helper")),
            items = listOf(ProgressionFixtures.item("one", "cooking", 30), ProgressionFixtures.item("two", "cooking", 30)),
            bankItems = mapOf("ore" to 2), availableBank = mapOf("ore" to 2))
        val rs = planner.plan(s, ProgressionFixtures.config).recommendations
        assertEquals(1, rs.count { it.status == GoalStatus.PROPOSED })
        assertEquals(1, rs.count { it.status == GoalStatus.BLOCKED })
        val goals = planner.plan(s, ProgressionFixtures.config).goals
        assertEquals(1, goals.count { it.status == GoalStatus.BLOCKED })
    }

    @Test fun `fresh level one empty-bank account gets a gathering preview`() {
        val s = ProgressionFixtures.snapshot().copy(
            characters = listOf(ProgressionFixtures.character(level = 1, craft = 1)),
            resources = listOf(Resource("Ore", "ore_rocks", "mining", 1, listOf(DropRate("ore", 1, 1, 1)))))
        val r = planner.plan(s, ProgressionFixtures.config).recommendations.single()
        assertEquals("gather", r.action)
        assertEquals("crafter", r.character)
    }

    @Test fun `manual work is preserved and review-only task goals stay unassigned`() {
        val c = ProgressionFixtures.character().copy(currentTaskId = 123, currentTaskType = "craft", currentTaskPriority = 80)
        val s = ProgressionFixtures.snapshot().copy(characters = listOf(c), achievements = listOf(
            ProgressionFixtures.achievement(), ProgressionFixtures.achievement("tasks", "task", total = 100, progress = 0)))
        val p = planner.plan(s, ProgressionFixtures.config)
        assertEquals(c, p.characters.single())
        assertTrue(p.recommendations.first { it.action == "gather" }.prerequisites.any { "task 123" in it })
        assertNull(p.recommendations.first { it.action == "task_master" }.character)
    }

    @Test fun `missing ingredients in a nested recipe are not subtracted twice`() {
        val s = ProgressionFixtures.snapshot().copy(
            achievements = listOf(ProgressionFixtures.achievement(type = "crafting", target = "potion", total = 5, progress = 0)),
            items = listOf(ProgressionFixtures.item("potion", "alchemy", 30, "bar", cost = 2), ProgressionFixtures.item("bar", "mining", 30, cost = 1)),
            bankItems = mapOf("bar" to 2, "ore" to 8), availableBank = mapOf("bar" to 2, "ore" to 8))
        val r = planner.plan(s, ProgressionFixtures.config).recommendations.single()
        assertEquals("bar", r.code)
        assertEquals(8, r.quantity)
    }

    @Test fun `invalid or unsupported inputs fail closed`() {
        assertFailsWith<IllegalArgumentException> { planner.plan(ProgressionFixtures.snapshot().copy(achievements = emptyList()), ProgressionFixtures.config) }
        val s = ProgressionFixtures.snapshot().copy(achievements = listOf(ProgressionFixtures.achievement(type = "future_objective")))
        assertEquals(GoalStatus.UNKNOWN, planner.plan(s, ProgressionFixtures.config).goals.single().status)
    }

    @Test fun `current documented XP uses ingredient units and does not multiply output yield`() {
        assertEquals(326, ProgressionPlanner.craftXp(ProgressionFixtures.item("a", "alchemy", 20, cost = 3, yield = 2), 20))
        assertEquals(621, ProgressionPlanner.craftXp(ProgressionFixtures.item("a", "alchemy", 20, cost = 20), 20))
        assertEquals(0, ProgressionPlanner.craftXp(ProgressionFixtures.item("a", "alchemy", 20), 31))
        assertTrue(ProgressionPlanner.craftXp(ProgressionFixtures.item("a", "alchemy", 20), 30) > 0)
    }
}
