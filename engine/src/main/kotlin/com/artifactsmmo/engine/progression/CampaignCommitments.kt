package com.artifactsmmo.engine.progression

import com.artifactsmmo.core.task.BankReservations
import com.artifactsmmo.domain.progression.CampaignRun
import com.artifactsmmo.domain.progression.CampaignStatus
import com.artifactsmmo.domain.progression.CampaignHelper
import com.artifactsmmo.domain.progression.CampaignHelperStatus

/** Durable intent lives in CampaignRun; this installs its live claim in the shared ledger. */
internal class CampaignCommitments(private val ledger: BankReservations) {
    fun changed(run: CampaignRun, bank: Map<String, Int>?) {
        val id = run.taskId ?: return
        if (run.status != CampaignStatus.RUNNING) {
            ledger.release(owner(id))
            ledger.release("campaign:$id")
        } else if (bank != null) {
            val granted = ledger.reserve(owner(id), setOf(run.character), run.materialCommitments, bank,
                managed = true, expiresAtMillis = run.expiresAtMillis)
            require(granted == run.materialCommitments) { "Bank commitments changed; review remaining materials before another slice" }
        }
    }

    fun helperChanged(run: CampaignRun, helper: CampaignHelper, bank: Map<String, Int>?) {
        val id = helper.taskId ?: return
        if (run.status != CampaignStatus.RUNNING || helper.status == CampaignHelperStatus.DELIVERED) {
            ledger.release(owner(id))
            ledger.release("campaign:$id")
        } else if (bank != null) {
            val granted = ledger.reserve(owner(id), setOf(helper.character), helper.materialCommitments, bank,
                managed = true, expiresAtMillis = run.expiresAtMillis)
            require(granted == helper.materialCommitments) { "Helper material commitments changed; review before another action" }
        }
    }

    companion object {
        fun owner(taskId: Long) = "campaign:bill:$taskId"
    }
}
