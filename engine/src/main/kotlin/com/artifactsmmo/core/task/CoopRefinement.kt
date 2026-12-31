package com.artifactsmmo.core.task

/**
 * Sim-guided refinement of a co-op team loadout: coordinate ascent over single-slot changes
 * (and same-slot-type swaps between members, so e.g. the team's only greater_healing_rune can
 * move from the tank to a support) judged by real fight simulations.
 *
 * The heuristic beam in [CoopOptimizer] picks gear per character from a stat model; it can't see
 * team effects (who the boss hits, rune heals, berserk timing), so it misses kits that the
 * simulator clearly prefers. This pass fixes that within a fixed simulation budget.
 *
 * A plan is `member -> slot -> item code` ("" or missing = empty slot).
 */
internal object CoopRefinement {

    private val ARTIFACT_SLOTS = setOf("artifact1", "artifact2", "artifact3")

    data class Move(val plan: Map<String, Map<String, String>>, val label: String)

    data class Result<S>(val plan: Map<String, Map<String, String>>, val score: S, val sims: Int, val accepted: List<String>)

    /**
     * Copies of each item the team would have to withdraw from the bank: per member, planned
     * copies beyond what that member holds itself ([personal]: equipped + inventory).
     */
    fun bankNeed(plan: Map<String, Map<String, String>>, personal: Map<String, Map<String, Int>>): Map<String, Int> {
        val need = mutableMapOf<String, Int>()
        for ((name, slots) in plan) {
            val own = personal[name].orEmpty()
            slots.values.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().forEach { (code, count) ->
                val fromBank = count - own.getOrDefault(code, 0)
                if (fromBank > 0) need.merge(code, fromBank, Int::plus)
            }
        }
        return need
    }

    /** Every member's artifacts are distinct and the bank covers the team's withdrawals. */
    fun feasible(
        plan: Map<String, Map<String, String>>,
        personal: Map<String, Map<String, Int>>,
        bank: Map<String, Int>,
    ): Boolean {
        for (slots in plan.values) {
            val artifacts = ARTIFACT_SLOTS.mapNotNull { slots[it]?.takeIf { c -> c.isNotEmpty() } }
            if (artifacts.size != artifacts.toSet().size) return false
        }
        return bankNeed(plan, personal).all { (code, qty) -> qty <= bank.getOrDefault(code, 0) }
    }

    private fun with(plan: Map<String, Map<String, String>>, name: String, slot: String, code: String) =
        plan + (name to (plan.getValue(name) + (slot to code)))

    /**
     * Candidate moves from [plan] for one member's [slot]: every candidate item (in the given
     * order) either placed directly (when the bank covers it) or swapped with a teammate who
     * has it planned in a slot of the same type and can use this member's current item.
     */
    fun moves(
        plan: Map<String, Map<String, String>>,
        name: String,
        slot: String,
        order: List<String>,
        slots: List<String>,
        candidates: List<String>,
        slotType: (String) -> String,
        canUse: (member: String, code: String) -> Boolean,
        personal: Map<String, Map<String, Int>>,
        bank: Map<String, Int>,
    ): List<Move> {
        val result = mutableListOf<Move>()
        val seen = mutableSetOf<Map<String, Map<String, String>>>()
        val current = plan.getValue(name)[slot].orEmpty()
        for (code in candidates) {
            if (code == current || code.isEmpty()) continue
            val direct = with(plan, name, slot, code)
            if (feasible(direct, personal, bank)) {
                if (seen.add(direct)) result += Move(direct, "$name $slot: ${current.ifEmpty { "-" }} -> $code")
                continue
            }
            if (current.isEmpty()) continue
            for (other in order) {
                if (other == name || !canUse(other, current)) continue
                val otherSlot = slots.firstOrNull { s ->
                    slotType(s) == slotType(slot) && plan.getValue(other)[s] == code
                } ?: continue
                val swapped = with(direct, other, otherSlot, current)
                if (feasible(swapped, personal, bank) && seen.add(swapped)) {
                    result += Move(swapped, "$name $slot: $current -> $code (swap with $other $otherSlot)")
                }
            }
        }
        return result
    }

    /**
     * Coordinate ascent: for each (member, slot) position in order, simulate the moves of the
     * current plan for that position and take each one [accepts] judges better than the current
     * score. Repeats up to [passes] passes (stopping early when a pass changes nothing) or until
     * [budget] simulations are spent. [score] returns null when a simulation fails (skipped).
     */
    suspend fun <S> climb(
        start: Map<String, Map<String, String>>,
        startScore: S,
        positions: List<Pair<String, String>>,
        budget: Int,
        passes: Int,
        movesFor: (plan: Map<String, Map<String, String>>, name: String, slot: String) -> List<Move>,
        score: suspend (Map<String, Map<String, String>>) -> S?,
        accepts: (candidate: S, current: S) -> Boolean,
        log: (String) -> Unit = {},
    ): Result<S> {
        var plan = start
        var best = startScore
        var sims = 0
        val accepted = mutableListOf<String>()
        val tried = mutableSetOf<Map<String, Map<String, String>>>()
        for (pass in 0 until passes) {
            var improved = false
            for ((name, slot) in positions) {
                val skipped = mutableSetOf<Map<String, Map<String, String>>>()
                while (true) {
                    if (sims >= budget) return Result(plan, best, sims, accepted)
                    val next = movesFor(plan, name, slot).firstOrNull { it.plan !in tried && it.plan !in skipped } ?: break
                    tried += next.plan
                    sims++
                    val s = score(next.plan)
                    if (s == null || !accepts(s, best)) { skipped += next.plan; continue }
                    log("${next.label}: $best -> $s")
                    accepted += next.label
                    plan = next.plan
                    best = s
                    improved = true
                }
            }
            if (!improved) break
        }
        return Result(plan, best, sims, accepted)
    }
}
