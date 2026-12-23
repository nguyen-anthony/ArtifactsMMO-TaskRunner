package com.artifactsmmo.server.api

import com.artifactsmmo.domain.progression.ProgressionConfig
import com.artifactsmmo.domain.progression.ProgressionState
import com.artifactsmmo.domain.progression.CampaignStartRequest
import com.artifactsmmo.domain.progression.MultiGoalStartRequest
import com.artifactsmmo.engine.progression.CampaignController
import com.artifactsmmo.engine.config.TypedConfigs
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.http.HttpStatusCode

/** Preview GETs remain read-only. Execution requires separate goal approval and explicit resume. */
fun Route.progressionRoutes(b: ApiBackend) {
    val configs = TypedConfigs(b.configStore)
    val offlineControls = CampaignController(configs, b.queue, { error("Engine not running") })
    suspend fun state(refresh: Boolean = false): ProgressionState = b.progression?.state(refresh)
        ?: ProgressionState(configs.progression(), lastError = "Engine not running; configuration remains editable.")

    route("/progression") {
        get("/execution") { call.respond((b.campaign ?: offlineControls).state()) }
        post("/execution/approve") {
            val campaign = b.campaign ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Engine not running"))
            call.respond(campaign.approve(call.receive<CampaignStartRequest>()))
        }
        post("/execution/campaigns/approve") {
            val campaign = b.campaign ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Engine not running"))
            call.respond(campaign.approveMulti(call.receive<MultiGoalStartRequest>()))
        }
        for (operation in listOf("pause", "resume", "stop")) {
            post("/execution/campaigns/{id}/$operation") {
                val campaign = b.campaign ?: if (operation == "resume")
                    return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Engine not running")) else offlineControls
                call.respond(campaign.controlMulti(requireNotNull(call.parameters["id"]), operation))
            }
        }
        post("/execution/{id}/pause") {
            val campaign = b.campaign ?: offlineControls
            call.respond(campaign.pause(requireNotNull(call.parameters["id"])))
        }
        post("/execution/{id}/resume") {
            val campaign = b.campaign ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Engine not running"))
            call.respond(campaign.resume(requireNotNull(call.parameters["id"])))
        }
        post("/execution/{id}/stop") {
            val campaign = b.campaign ?: offlineControls
            call.respond(campaign.stop(requireNotNull(call.parameters["id"])))
        }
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
