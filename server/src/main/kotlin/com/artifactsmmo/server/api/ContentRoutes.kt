package com.artifactsmmo.server.api

import com.artifactsmmo.client.models.DataPage
import com.artifactsmmo.core.task.CoopOptimizer
import com.artifactsmmo.domain.task.EquipPlan
import com.artifactsmmo.domain.task.MemberPlan
import com.artifactsmmo.domain.task.UtilityPlan
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** Slim game-content entries for the web UI's pickers. */
@Serializable data class MonsterDto(
    val code: String, val name: String, val level: Int, val type: String, val reachable: Boolean = true,
    /** Item codes the monster can drop (for per-task keep/discard choices). */
    val drops: List<String> = emptyList(),
)
@Serializable data class ResourceDto(val code: String, val name: String, val skill: String, val level: Int, val reachable: Boolean = true)
@Serializable data class ItemDto(val code: String, val name: String, val level: Int, val type: String, val craftSkill: String?)
/** [contentType]/[contentCode]: what the event spawns ("monster"/"resource"/"npc"). */
@Serializable data class EventDto(val code: String, val name: String, val contentType: String, val contentCode: String)
@Serializable data class RaidDto(val code: String, val name: String, val monster: String)
@Serializable data class NpcItemDto(val code: String, val currency: String, val buyPrice: Int?, val sellPrice: Int?)
/** [permanent]: has a fixed map tile (not an event-only merchant); [reachable]: that tile is accessible now. */
@Serializable data class NpcDto(
    val code: String, val name: String, val type: String,
    val permanent: Boolean = false, val reachable: Boolean = true,
)

@Serializable data class Catalog(
    val monsters: List<MonsterDto>, val resources: List<ResourceDto>, val items: List<ItemDto>,
    val events: List<EventDto> = emptyList(), val raids: List<RaidDto> = emptyList(),
    val npcs: List<NpcDto> = emptyList(),
)

/**
 * NPCs with [permanent] set: they have a static map tile ([staticTileCodes], from
 * `/maps?content_type=npc`) and aren't spawned by an event ([eventNpcCodes]).
 */
internal fun classifyNpcs(npcs: List<NpcDto>, staticTileCodes: Set<String>, eventNpcCodes: Set<String>): List<NpcDto> =
    npcs.map { it.copy(permanent = it.code in staticTileCodes && it.code !in eventNpcCodes) }.sortedBy { it.name }

@Serializable data class LoadoutRequest(val character: String, val monsterCode: String)
@Serializable
data class LoadoutResponse(
    val baselineWinRate: Double, val winRate: Double,
    val equip: List<EquipPlan>, val utilities: List<UtilityPlan>,
)

@Serializable data class CoopRequest(
    val members: List<String>, val monsterCode: String, val tankOverride: String? = null,
    /** Longer sim-guided gear search (~400 sims instead of ~90). */
    val deep: Boolean = false,
)

/** Hand-edited group plan: member -> slot -> item code ("" = empty slot). */
@Serializable data class CoopEvaluateRequest(
    val members: List<String>, val monsterCode: String, val tankOverride: String? = null,
    val loadouts: Map<String, Map<String, String>> = emptyMap(),
    val utilities: Map<String, Map<String, String>> = emptyMap(),
)
@Serializable
data class CoopResponse(
    val tank: String,
    val baselineWinRate: Double,
    val winRate: Double,
    val avgWinTurns: Double,
    /** False = not beatable with what the team currently owns (gear, inventory, bank, potions). */
    val winnable: Boolean,
    val plans: Map<String, MemberPlan>,
    /** Full planned gear per member (slot -> item), for editing. */
    val loadouts: Map<String, Map<String, String>> = emptyMap(),
    /** Planned utilities per member (utility1/utility2 -> item). */
    val utilityLoadouts: Map<String, Map<String, String>> = emptyMap(),
)

private fun CoopOptimizer.CoopOptimizationResult.toResponse() = CoopResponse(
    tank = tankName,
    baselineWinRate = baselineWinRate,
    winRate = optimizedWinRate,
    avgWinTurns = avgWinTurns,
    winnable = winnable,
    plans = participants.associate { p ->
        p.characterName to MemberPlan(
            equip = p.equipActions.map { EquipPlan(it.slot, it.itemCode, it.source) },
            utilities = p.utilityActions.map { UtilityPlan(it.slot, it.itemCode, it.quantity, it.source) },
            reservePotions = p.reservePotions, foodCode = p.foodCode, foodQuantity = p.foodQuantity,
            transitionCosts = p.transitionCosts, spareKeys = p.spareKeys, loadout = p.targetLoadout,
        )
    },
    loadouts = participants.associate { it.characterName to it.targetLoadout },
    utilityLoadouts = participants.associate { p -> p.characterName to p.utilityActions.associate { it.slot to it.itemCode } },
)

/**
 * Game content changes rarely, so the whole catalog is fetched once (a few dozen GETs from
 * the data bucket) and kept in memory until restart.
 */
private val catalogLock = Mutex()
@Volatile private var catalog: Catalog? = null

private suspend fun <T> allPages(fetch: suspend (Int) -> DataPage<T>): List<T> {
    val out = mutableListOf<T>()
    var page = 1
    while (true) {
        val p = fetch(page)
        out += p.data
        if (p.data.isEmpty() || page >= (p.pages ?: 1)) break
        page++
    }
    return out
}

fun Route.contentAndSimRoutes(b: ApiBackend) {
    get("/content") {
        val e = b.engine ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
        val c = catalog ?: catalogLock.withLock {
            catalog ?: run {
                val content = e.client.content
                val events = runCatching {
                    allPages { e.client.events.getEvents(page = it, size = 100) }
                        .map { EventDto(it.code, it.name, it.content.type, it.content.code) }.sortedBy { it.name }
                }.getOrDefault(emptyList())
                val npcs = runCatching {
                    val staticTiles = allPages { content.getMaps(contentType = "npc", page = it, size = 100) }
                        .mapNotNullTo(HashSet()) { it.interactions.content?.code }
                    val eventNpcs = events.filter { it.contentType == "npc" }.mapTo(HashSet()) { it.contentCode }
                    classifyNpcs(
                        allPages { content.getNPCs(page = it, size = 100) }.map { NpcDto(it.code, it.name, it.type) },
                        staticTiles, eventNpcs,
                    )
                }.getOrDefault(emptyList())
                Catalog(
                    monsters = allPages { content.getMonsters(page = it, size = 100) }
                        .map { MonsterDto(it.code, it.name, it.level, it.type, drops = it.drops.map { d -> d.code }.distinct()) }.sortedBy { it.level },
                    resources = allPages { content.getResources(page = it, size = 100) }
                        .map { ResourceDto(it.code, it.name, it.skill, it.level) }.sortedBy { it.level },
                    items = allPages { content.getItems(page = it, size = 100) }
                        .map { ItemDto(it.code, it.name, it.level, it.type, it.craft?.skill) }.sortedBy { it.level },
                    events = events,
                    raids = runCatching {
                        allPages { e.client.raids.getRaids(page = it, size = 50) }
                            .map { RaidDto(it.code, it.name, it.monster) }.sortedBy { it.name }
                    }.getOrDefault(emptyList()),
                    npcs = npcs,
                ).also { catalog = it }
            }
        }
        // Reachability depends on the account's achievements, so it's computed per request
        // (cheap: in-memory route search) rather than cached with the content.
        val monsters = e.contentCache.reachableContentCodes("monster")
        val resources = e.contentCache.reachableContentCodes("resource")
        val npcs = e.contentCache.reachableContentCodes("npc")
        call.respond(c.copy(
            monsters = c.monsters.map { it.copy(reachable = it.code in monsters) },
            resources = c.resources.map { it.copy(reachable = it.code in resources) },
            npcs = c.npcs.map { it.copy(reachable = it.code in npcs) },
        ))
    }

    // What an NPC trades: buyPrice = we can buy it, sellPrice = we can sell it (null = not traded that way).
    get("/content/npcs/{code}/items") {
        val e = b.engine ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
        val code = call.parameters["code"]!!
        val items = runCatching { e.contentCache.getNpcCatalog(code) }
            .getOrElse { return@get call.respond(HttpStatusCode.BadGateway, ApiError("could not load NPC items: ${it.message}")) }
        call.respond(items.map { NpcItemDto(it.code, it.currency, it.buyPrice, it.sellPrice) }.sortedBy { it.code })
    }

    // Best gear + utilities for one character vs a monster (uses the fight simulator, ~seconds).
    post("/sim/loadout") {
        val e = b.engine ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
        val req = call.receive<LoadoutRequest>()
        val char = e.helper.refreshCharacter(req.character)
        val r = e.gearOptimizer.optimizeWithCacheHint(char, req.monsterCode)
        call.respond(LoadoutResponse(
            baselineWinRate = r.baselineScore.winRate, winRate = r.optimizedScore.winRate,
            equip = r.equipActions.map { EquipPlan(it.slot, it.itemCode, it.source) },
            utilities = r.utilityActions.map { UtilityPlan(it.slot, it.itemCode, it.quantity, it.source) },
        ))
    }

    // Per-member provisioning plans for a boss/raid group (feed into BossFight.plans).
    post("/sim/coop") {
        val e = b.engine ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
        val req = call.receive<CoopRequest>()
        val result = e.coop.optimizeForBossFight(
            req.members, req.monsterCode, req.tankOverride,
            refine = if (req.deep) CoopOptimizer.RefineEffort.DEEP else CoopOptimizer.RefineEffort.NORMAL,
        )
        call.respond(result.toResponse())
    }

    // Simulate + plan a hand-edited group loadout (400 with the reasons when it isn't possible).
    post("/sim/coop/evaluate") {
        val e = b.engine ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
        val req = call.receive<CoopEvaluateRequest>()
        val loadouts = req.members.associateWith { name ->
            CoopOptimizer.ManualLoadout(req.loadouts[name].orEmpty(), req.utilities[name].orEmpty())
        }
        val result = try {
            e.coop.planWithLoadouts(req.members, req.monsterCode, req.tankOverride, loadouts)
        } catch (ex: IllegalArgumentException) {
            return@post call.respond(HttpStatusCode.BadRequest, ApiError(ex.message ?: "invalid loadout"))
        }
        call.respond(result.toResponse())
    }

    // Owned, usable items per member and slot (gear + utility1/utility2) for the loadout editor.
    get("/sim/coop/options") {
        val e = b.engine ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError("engine not running"))
        val members = call.request.queryParameters["members"].orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (members.isEmpty()) return@get call.respond(HttpStatusCode.BadRequest, ApiError("members required"))
        call.respond(e.coop.loadoutOptions(members))

    }
}
