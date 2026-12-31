package com.artifactsmmo.server.api

import com.artifactsmmo.engine.map.CharacterPosition
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class MapTileDto(
    val id: Int,
    val x: Int,
    val y: Int,
    val layer: String,
    val name: String,
    val skin: String,
    /** "open", "locked" (achievement missing), "blocked" (never walkable). */
    val access: String,
    val contentType: String? = null,
    val contentCode: String? = null,
    val transition: MapTransitionDto? = null,
    /** Achievements still needed to enter a locked tile. */
    val missing: List<String> = emptyList(),
)

@Serializable
data class MapTransitionDto(val x: Int, val y: Int, val layer: String)

@Serializable
data class MapDto(val dataDateMillis: Long?, val tiles: List<MapTileDto>)

/** Static map (from the engine's map file, no API calls) and live character positions. */
fun Route.mapRoutes(b: ApiBackend) {
    route("/map") {
        get {
            val e = b.engine ?: return@get call.respond(io.ktor.http.HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
            val cache = e.contentCache
            val open = cache.accessibleMapIds()
            val tiles = cache.allTiles().map { m ->
                val missing = cache.missingAchievements(m)
                MapTileDto(
                    id = m.mapId, x = m.x, y = m.y, layer = m.layer, name = m.name, skin = m.skin,
                    access = when {
                        m.access.type == "blocked" -> "blocked"
                        m.mapId in open -> "open"
                        else -> "locked"
                    },
                    contentType = m.interactions.content?.type, contentCode = m.interactions.content?.code,
                    transition = m.interactions.transition?.let { MapTransitionDto(it.x, it.y, it.layer) },
                    missing = missing,
                )
            }
            call.response.header(HttpHeaders.CacheControl, "private, max-age=300")
            call.respond(MapDto(cache.mapDataDateMillis, tiles))
        }
        get("/positions") {
            val e = b.engine ?: return@get call.respond(io.ktor.http.HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
            call.respond<List<CharacterPosition>>(e.positions.snapshot())
        }
    }
}
