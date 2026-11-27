package com.artifactsmmo.client.gateway

import java.util.concurrent.ConcurrentLinkedDeque

/** Rolling one-hour count of API calls per normalized path (diagnostics for /api/rates). */
class RequestStats(private val windowMillis: Long = 3_600_000, private val clock: Clock = SystemClock) {
    private class Hit(val at: Long, val key: String)
    private val hits = ConcurrentLinkedDeque<Hit>()

    fun record(category: String, method: String, path: String) {
        val now = clock.nowMillis()
        hits.addLast(Hit(now, "$category $method ${normalize(path)}"))
        trim(now)
    }

    /** Most frequent keys in the window, descending. */
    fun top(limit: Int = 20): List<Pair<String, Int>> {
        trim(clock.nowMillis())
        return hits.groupingBy { it.key }.eachCount().entries
            .sortedByDescending { it.value }.take(limit).map { it.key to it.value }
    }

    private fun trim(now: Long) {
        while (true) {
            val first = hits.peekFirst() ?: return
            if (first.at > now - windowMillis) return
            hits.pollFirst()
        }
    }

    companion object {
        private val MY_FIXED = setOf("bank", "characters", "details", "grandexchange", "pending_items", "logs", "achievements", "accounts")

        /** `/my/Bob/action/fight` -> `/my/{name}/action/fight`; `/items/copper_ore` -> `/items/…`. */
        fun normalize(path: String): String {
            val segs = path.substringBefore('?').trim('/').split('/').filter { it.isNotEmpty() }
            if (segs.isEmpty()) return "/"
            return if (segs[0] == "my") {
                val rest = segs.drop(1).toMutableList()
                if (rest.isNotEmpty() && rest[0] !in MY_FIXED) rest[0] = "{name}"
                "/my/" + rest.take(3).joinToString("/")
            } else if (segs.size > 1) "/${segs[0]}/…" else "/${segs[0]}"
        }
    }
}
