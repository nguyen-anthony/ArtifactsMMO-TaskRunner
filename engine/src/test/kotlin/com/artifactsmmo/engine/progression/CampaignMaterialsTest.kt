package com.artifactsmmo.engine.progression

import com.artifactsmmo.domain.progression.*
import kotlin.test.*

class CampaignMaterialsTest {
    private fun run() = CampaignRun("slice", "goal", 9, "9.0.0", "craft", "crafting", "root", 1, 0, 1,
        "crafter", 100, setOf("root", "left", "right", "bar", "ore", "training"), setOf("ore_rocks"), 1_000, 100_000,
        recipes = mapOf(
            "root" to CampaignRecipe("jewelrycrafting", 35, 1, mapOf("left" to 1, "right" to 1)),
            "left" to CampaignRecipe("mining", 1, 1, mapOf("bar" to 2)),
            "right" to CampaignRecipe("mining", 1, 1, mapOf("bar" to 2)),
            "bar" to CampaignRecipe("mining", 1, 2, mapOf("ore" to 3)),
            "training" to CampaignRecipe("jewelrycrafting", 30, 1, mapOf("bar" to 1))))

    @Test fun `training and root branches share actual inventory and bank once with intermediate yields`() {
        val run = run().copy(training = CampaignTraining("training", "jewelrycrafting", 32, 35, 2))
        val bill = CampaignMaterials.plan(run, 0, 32, mapOf("bar" to 1), mapOf("bar" to 3))
        assertEquals(mapOf("bar" to 3), bill.commitments)
        assertEquals(mapOf("ore" to 3), bill.shortages, "two missing bars require one intermediate craft")
        val unlocked = CampaignMaterials.plan(run, 0, 35, mapOf("bar" to 1), mapOf("bar" to 3))
        assertEquals(mapOf("bar" to 3), unlocked.commitments)
        assertTrue(unlocked.shortages.isEmpty())
    }

    @Test fun `official completion or exhausted root attempts never reserve another root batch`() {
        assertTrue(CampaignMaterials.plan(run(), 1, null, emptyMap(), mapOf("bar" to 10)).commitments.isEmpty())
        assertTrue(CampaignMaterials.plan(run().copy(rootCraftAttempts = 1), 0, null, emptyMap(), mapOf("bar" to 10)).commitments.isEmpty())
    }

    @Test fun `oversized recursive demand fails closed instead of wrapping quantities`() {
        val run = run().copy(recipes = run().recipes + ("root" to CampaignRecipe("jewelrycrafting", 35, 1, mapOf("bar" to Int.MAX_VALUE))))
        assertFailsWith<IllegalArgumentException> { CampaignMaterials.plan(run, 0, null, emptyMap(), emptyMap()) }
    }
}
