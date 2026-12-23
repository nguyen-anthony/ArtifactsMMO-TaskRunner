package com.artifactsmmo.client.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The latest full character object seen in any API response, so `GET /characters/{name}`
 * can be answered without spending a request from the (2000/hour) data bucket.
 *
 * Every action response already contains the acting character's new state, and a character
 * only changes through its own actions (apart from rare external effects such as a GE sell
 * order filling, which [ttlMillis] bounds). Each entry carries an ordering stamp: actions are
 * stamped when their response arrives, GETs when they were sent, so a GET that was in flight
 * while an action ran can never overwrite the action's newer result.
 */
class CharacterCache(
    private val ttlMillis: Long = 60_000,
    private val clock: Clock = SystemClock,
) {
    private class Entry(val json: JsonObject?, val stamp: Long, val storedAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    val enabled: Boolean get() = ttlMillis > 0

    /** Cached character JSON, or null when unknown, invalidated or older than the TTL. */
    fun get(name: String): JsonObject? {
        if (!enabled) return null
        val e = entries[name] ?: return null
        return e.json?.takeIf { clock.nowMillis() - e.storedAt <= ttlMillis }
    }

    /** Records every character found in a response `data` field; returns their names. */
    fun observe(data: JsonElement?, stamp: Long): Set<String> {
        if (!enabled) return emptySet()
        val seen = mutableSetOf<String>()
        fun visit(el: JsonElement?) {
            val obj = el as? JsonObject ?: return
            if (!looksLikeCharacter(obj)) return
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return
            seen += name
            put(name, obj, stamp)
        }
        when (data) {
            is JsonArray -> data.forEach(::visit)
            is JsonObject -> {
                visit(data)
                // data.character, data.receiver_character, data.characters[] (group fights), ...
                data.values.forEach { v -> if (v is JsonArray) v.forEach(::visit) else visit(v) }
            }
            else -> Unit
        }
        return seen
    }

    /** Forget [name] until a response stamped at or after [stamp] arrives. */
    fun invalidate(name: String, stamp: Long) {
        entries.merge(name, Entry(null, stamp, clock.nowMillis())) { old, new -> if (old.stamp > new.stamp) old else new }
    }

    private fun put(name: String, obj: JsonObject, stamp: Long) {
        entries.merge(name, Entry(obj, stamp, clock.nowMillis())) { old, new -> if (old.stamp > new.stamp) old else new }
    }

    private fun looksLikeCharacter(o: JsonObject) =
        "name" in o && "cooldown_expiration" in o && "inventory" in o && "hp" in o
}
