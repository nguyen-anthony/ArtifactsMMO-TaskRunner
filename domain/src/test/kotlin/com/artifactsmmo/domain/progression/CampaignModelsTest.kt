package com.artifactsmmo.domain.progression

import kotlinx.serialization.json.*
import kotlin.test.*

class CampaignModelsTest {
    private val json = Json { encodeDefaults = true }
    private fun run() = CampaignRun("slice", "goal", 9, "9.0.0", "craft", "crafting", "necklace", 100,
        0, 1, "crafter", 100, setOf("necklace", "training", "ore"), setOf("ore_rocks"), 1_000, 100_000)

    @Test fun `old approval records and requests never acquire training authority through defaults`() {
        val old = JsonObject(json.encodeToJsonElement(CampaignRun.serializer(), run()).jsonObject.filterKeys {
            it !in setOf("training", "phase", "recipes", "materialCommitments", "materialShortages", "helpers") })
        val restored = json.decodeFromJsonElement(CampaignRun.serializer(), old)
        assertNull(restored.training)
        assertTrue(restored.recipes.isEmpty())
        assertTrue(restored.helpers.isEmpty())
        val request = json.decodeFromString<CampaignStartRequest>("""{"goalId":"goal","character":"crafter","previewCapturedAtMillis":1000}""")
        assertNull(request.trainingRecipeCode)
        assertEquals(0, request.maxTrainingCrafts)
        assertFalse(request.acknowledgeExecution)
        assertTrue(request.helpers.isEmpty())
    }

    @Test fun `training caps pending debit and bounded material bill survive JSON round trip`() {
        val original = run().copy(training = CampaignTraining("training", "jewelrycrafting", 32, 35, 10,
            craftAttempts = 2, lastLevel = 33, lastXp = 50, pendingCraft = true, noXpObservations = 1),
            phase = CampaignPhase.TRAINING,
            recipes = mapOf("training" to CampaignRecipe("jewelrycrafting", 30, 1, mapOf("ore" to 2))),
            materialCommitments = mapOf("ore" to 10), materialShortages = mapOf("ore" to 8),
            helpers = listOf(CampaignHelper("helper-1", "miner", "ore", 8, 20, setOf("ore"), setOf("ore_rocks"),
                taskId = 2, deliveredUnits = 2, actionAttempts = 5, pendingDelivery = CampaignDelivery(2, 4, 2, 5))))
        val state = CampaignExecutionState(listOf(original))
        assertEquals(state, json.decodeFromString<CampaignExecutionState>(json.encodeToString(CampaignExecutionState.serializer(), state)))
    }
}
