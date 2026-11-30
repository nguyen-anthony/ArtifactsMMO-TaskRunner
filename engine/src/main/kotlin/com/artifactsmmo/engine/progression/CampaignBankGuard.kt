package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.core.task.BankReservations

/** Enforced at the shared client's item-withdraw boundary, including legacy consumers. */
internal class CampaignBankGuard(private val client: ArtifactsMMOClient, private val reservations: BankReservations) {
    suspend fun check(character: String, items: List<SimpleItem>) {
        val claims = reservations.all().filter { it.owner.startsWith("campaign:") && character !in it.characters }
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
