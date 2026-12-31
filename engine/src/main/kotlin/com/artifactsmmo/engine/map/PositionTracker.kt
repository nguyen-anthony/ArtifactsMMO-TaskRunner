package com.artifactsmmo.engine.map

import com.artifactsmmo.client.gateway.CharacterSighting
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

/**
 * A character's latest map position. [fromX]/[fromY]/[fromLayer] is where it was before the
 * latest change and [reason]/[startedAt]/[expiresAt] describe the action (cooldown) that moved it,
 * so the UI can animate a move over the cooldown later.
 */
@Serializable
data class CharacterPosition(
    val character: String,
    val x: Int,
    val y: Int,
    val layer: String,
    val skin: String? = null,
    val fromX: Int? = null,
    val fromY: Int? = null,
    val fromLayer: String? = null,
    val reason: String? = null,
    val startedAt: String? = null,
    val expiresAt: String? = null,
    val updatedAtMillis: Long = 0,
)

/**
 * Character positions learned for free from API responses (every action returns the character).
 * Older sightings (by stamp) never overwrite newer ones; [characters] limits tracking to the account.
 */
class PositionTracker(
    private val characters: () -> Set<String>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val pos: CharacterPosition, val stamp: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val _updates = MutableSharedFlow<CharacterPosition>(extraBufferCapacity = 256)
    /** Every accepted change (new tile, or a new action on the same tile). */
    val updates: SharedFlow<CharacterPosition> = _updates

    fun snapshot(): List<CharacterPosition> = entries.values.map { it.pos }.sortedBy { it.character }

    fun observe(sightings: List<CharacterSighting>) {
        val mine = characters()
        for (s in sightings) {
            if (mine.isNotEmpty() && s.name !in mine) continue
            var changed: CharacterPosition? = null
            entries.compute(s.name) { _, old ->
                if (old != null && old.stamp > s.stamp) return@compute old
                val prev = old?.pos
                val moved = prev == null || prev.x != s.x || prev.y != s.y || prev.layer != s.layer
                val pos = CharacterPosition(
                    character = s.name, x = s.x, y = s.y, layer = s.layer, skin = s.skin ?: prev?.skin,
                    fromX = if (moved) prev?.x else prev!!.fromX, fromY = if (moved) prev?.y else prev!!.fromY,
                    fromLayer = if (moved) prev?.layer else prev!!.fromLayer,
                    reason = s.reason ?: prev?.reason.takeIf { !moved },
                    startedAt = s.startedAt ?: prev?.startedAt.takeIf { !moved },
                    expiresAt = s.expiresAt, updatedAtMillis = clock(),
                )
                // Plain reads at the same spot with no new action don't need a UI update.
                if (moved || (s.reason != null && s.startedAt != prev?.startedAt)) changed = pos
                Entry(pos, s.stamp)
            }
            changed?.let { _updates.tryEmit(it) }
        }
    }
}
