package com.artifactsmmo.server.api

import com.artifactsmmo.domain.progression.ProgressionConfig
import com.artifactsmmo.domain.progression.ProgressionState
import com.artifactsmmo.engine.config.TypedConfigs
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

/** Session-protected dry-run API. There is deliberately no enqueue/execute endpoint. */
fun Route.progressionRoutes(b: ApiBackend) {
    val configs = TypedConfigs(b.configStore)
    suspend fun state(refresh: Boolean = false): ProgressionState = b.progression?.state(refresh)
        ?: ProgressionState(configs.progression(), lastError = "Engine not running; configuration remains editable.")

    route("/progression") {
        get { call.respond(state()) }
        post("/refresh") { call.respond(state(refresh = true)) }
        put("/config") {
            val config = call.receive<ProgressionConfig>()
            config.validate()
            b.engine?.characters?.toSet()?.let { known ->
                require(listOfNotNull(config.equipmentCrafter, config.leadCook, config.leadAlchemist).all { it in known } &&
                    config.excludedCharacters.all { it in known }) { "unknown character in progression configuration" }
            }
            val service = b.progression
            if (service != null) call.respond(service.save(config))
            else { configs.putProgression(config); call.respond(state()) }
        }
    }
}
