package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.core.task.BankReservations

/** Enforced at the shared client's item-withdraw boundary, including legacy consumers. */
internal class CampaignBankGuard(
    private val client: ArtifactsMMOClient,
    private val reservations: BankReservations,
    private val yieldToPriorityWork: suspend (String, List<SimpleItem>) -> Unit = { _, _ -> },
) {
    suspend fun check(character: String, items: List<SimpleItem>) {
        val requested = items.mapTo(mutableSetOf()) { it.code }
        fun competingClaims() = reservations.all().filter { it.owner.startsWith("campaign:") && character !in it.characters }
        // Ordinary banking (including a campaign's own withdrawal) has no dependency
        // on approval/config/queue reads when it is not competing with a live claim.
        if (competingClaims().none { claim -> claim.items.keys.any { it in requested } }) return
        yieldToPriorityWork(character, items)
        val claims = competingClaims()
        val protected = claims.flatMap { it.items.keys }.toSet()
        for ((code, rows) in items.groupBy { it.code }.filterKeys { it in protected }) {
            val held = claims.sumOf { it.items[code] ?: 0 }
            val physical = client.bank.getBankItems(itemCode = code, size = 25).data.sumOf { it.quantity }
            require(rows.sumOf { it.quantity } <= (physical - held).coerceAtLeast(0)) {
                "$code is reserved for an in-flight campaign withdrawal; retry after it completes"
            }
        }
    }
}
