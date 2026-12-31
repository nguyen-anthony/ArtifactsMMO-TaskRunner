package com.artifactsmmo.client.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Where a character was seen in an API response, with the action that put it there when the
 * response came from an action (`data.cooldown`). [stamp] orders sightings like [CharacterCache].
 */
data class CharacterSighting(
    val name: String,
    val x: Int,
    val y: Int,
    val layer: String,
    val skin: String?,
    /** Cooldown reason of the action ("movement", "fight", "gathering", ...), null for plain reads. */
    val reason: String?,
    val startedAt: String?,
    val expiresAt: String?,
    val stamp: Long,
) {
    companion object {
        /** Every character object in a response `data` field (same shapes as [CharacterCache.observe]). */
        fun from(data: JsonElement?, stamp: Long): List<CharacterSighting> {
            val cooldown = (data as? JsonObject)?.get("cooldown") as? JsonObject
            val out = mutableListOf<CharacterSighting>()
            fun visit(el: JsonElement?) {
                val o = el as? JsonObject ?: return
                if (!("name" in o && "x" in o && "y" in o && "cooldown_expiration" in o)) return
                val name = o.str("name") ?: return
                val x = (o["x"] as? JsonPrimitive)?.intOrNull ?: return
                val y = (o["y"] as? JsonPrimitive)?.intOrNull ?: return
                out += CharacterSighting(
                    name, x, y, o.str("layer") ?: "overworld", o.str("skin"),
                    reason = cooldown?.str("reason"), startedAt = cooldown?.str("started_at"),
                    expiresAt = cooldown?.str("expiration") ?: o.str("cooldown_expiration"), stamp = stamp,
                )
            }
            when (data) {
                is JsonArray -> data.forEach(::visit)
                is JsonObject -> {
                    visit(data)
                    data.values.forEach { v -> if (v is JsonArray) v.forEach(::visit) else visit(v) }
                }
                else -> Unit
            }
            return out
        }

        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    }
}
