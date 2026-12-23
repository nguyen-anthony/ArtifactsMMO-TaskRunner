package com.artifactsmmo.engine.progression

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/** Engine-owned lifecycle, not an API-read side effect. Does not perform game actions itself. */
class CampaignScheduler(private val controller: CampaignController, private val log: (String) -> Unit = {}) {
    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            try { controller.tick() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { log("Campaign scheduler could not persist reconciliation; no new work authorized.") }
            delay(30_000)
        }
    }
}
