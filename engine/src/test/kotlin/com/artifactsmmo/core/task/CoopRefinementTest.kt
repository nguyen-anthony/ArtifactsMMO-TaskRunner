package com.artifactsmmo.core.task

import com.artifactsmmo.core.task.CoopOptimizer.CoopScore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoopRefinementTest {
    private val slots = listOf("rune", "weapon", "artifact1", "artifact2")
    private val type = mapOf("rune" to "rune", "weapon" to "weapon", "artifact1" to "artifact", "artifact2" to "artifact")
    private val anyone = { _: String, _: String -> true }

    @Test
    fun bankMustCoverCopiesBeyondPersonalHoldings() {
        val plan = mapOf("a" to mapOf("weapon" to "sword"), "b" to mapOf("weapon" to "sword"))
        val personal = mapOf("a" to mapOf("sword" to 1))
        assertEquals(mapOf("sword" to 1), CoopRefinement.bankNeed(plan, personal))
        assertTrue(CoopRefinement.feasible(plan, personal, mapOf("sword" to 1)))
        assertFalse(CoopRefinement.feasible(plan, personal, emptyMap()))
        // a's own copy can't be given to b
        assertFalse(CoopRefinement.feasible(plan, mapOf("a" to mapOf("sword" to 2)), emptyMap()))
    }

    @Test
    fun sameArtifactTwiceIsInfeasible() {
        val plan = mapOf("a" to mapOf("artifact1" to "totem", "artifact2" to "totem"))
        assertFalse(CoopRefinement.feasible(plan, emptyMap(), mapOf("totem" to 5)))
    }

    @Test
    fun personalCopyOnTeammateIsNotSwapped() {
        val plan = mapOf(
            "tank" to mapOf("rune" to "greater_healing_rune"),
            "sup" to mapOf("rune" to "healing_rune"),
        )
        val personal = mapOf("tank" to mapOf("greater_healing_rune" to 1), "sup" to mapOf("healing_rune" to 1))
        val moves = CoopRefinement.moves(plan, "sup", "rune", listOf("tank", "sup"), slots,
            listOf("greater_healing_rune"), { type.getValue(it) }, anyone, personal, emptyMap())
        assertTrue(moves.isEmpty(), "a copy the tank holds itself can't be handed to the support")
    }

    @Test
    fun swapAllowedWhenCopiesAreInTheBank() {
        val plan = mapOf(
            "tank" to mapOf("rune" to "greater_healing_rune"),
            "sup" to mapOf("rune" to "healing_rune"),
        )
        val bank = mapOf("greater_healing_rune" to 1, "healing_rune" to 1)
        val moves = CoopRefinement.moves(plan, "sup", "rune", listOf("tank", "sup"), slots,
            listOf("greater_healing_rune"), { type.getValue(it) }, anyone, emptyMap(), bank)
        assertEquals(listOf("sup rune: healing_rune -> greater_healing_rune (swap with tank rune)"), moves.map { it.label })
    }

    @Test
    fun climbAcceptsImprovementsWithinBudget() = runTest {
        val start = mapOf("a" to mapOf("weapon" to "w0"))
        val value = mapOf("w0" to 0, "w1" to 1, "w2" to 3, "w3" to 2)
        var sims = 0
        val result = CoopRefinement.climb(
            start = start, startScore = 0, positions = listOf("a" to "weapon"), budget = 10, passes = 3,
            movesFor = { p, n, s ->
                listOf("w1", "w2", "w3").filter { it != p.getValue(n)[s] }
                    .map { CoopRefinement.Move(mapOf(n to mapOf(s to it)), it) }
            },
            score = { p -> sims++; value.getValue(p.getValue("a").getValue("weapon")) },
            accepts = { new, cur -> new > cur },
        )
        assertEquals("w2", result.plan.getValue("a")["weapon"])
        assertEquals(3, result.score)
        assertEquals(sims, result.sims)

        val capped = CoopRefinement.climb(
            start = start, startScore = 0, positions = listOf("a" to "weapon"), budget = 1, passes = 3,
            movesFor = { p, n, s -> listOf("w1", "w2").filter { it != p.getValue(n)[s] }.map { CoopRefinement.Move(mapOf(n to mapOf(s to it)), it) } },
            score = { p -> value.getValue(p.getValue("a").getValue("weapon")) },
            accepts = { new, cur -> new > cur },
        )
        assertEquals(1, capped.sims)
        assertEquals("w1", capped.plan.getValue("a")["weapon"])
    }

    @Test
    fun refineAcceptsNeedsMarginInTheNoisyBand() {
        val cur = CoopScore(0.50, 60.0, 0)
        assertFalse(CoopOptimizer.refineAccepts(CoopScore(0.52, 40.0, 0), cur))
        assertTrue(CoopOptimizer.refineAccepts(CoopScore(0.54, 70.0, 0), cur))
        // Both always losing: closer to killing the boss wins.
        assertTrue(CoopOptimizer.refineAccepts(CoopScore(0.0, Double.MAX_VALUE, 0, 0.2), CoopScore(0.0, Double.MAX_VALUE, 0, 0.6)))
        // Both near-certain wins: faster wins.
        assertTrue(CoopOptimizer.refineAccepts(CoopScore(0.97, 40.0, 0), CoopScore(0.97, 60.0, 0)))
    }
}
