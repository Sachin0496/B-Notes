package com.lenskart.bnotes.guard

import com.lenskart.bnotes.model.HitlApprovalPacket
import java.io.File
import java.nio.file.Files

/** Bind approval to the exact immutable proposal the user saw. Never restore a
 * write callback after process death. A recorded approval can't be replayed. */
class ReviewedWrites(private val ledger: ActionLedger) {
    private data class Proposal(val packet: HitlApprovalPacket, val execute: () -> Unit, val cancel: () -> Unit)
    private var pending: Proposal? = null

    @Synchronized fun request(
        meetingId: String, action: String, target: String, summary: String,
        reason: String = "", cancel: () -> Unit = {}, execute: () -> Unit
    ): HitlApprovalPacket? {
        check(pending == null) { "Review the previous action first." }
        return when (val outcome = ledger.submit(meetingId, action, target, summary, reason)) {
            is ActionExecutionResult.Executed -> { execute(); null }
            is ActionExecutionResult.PendingApproval -> outcome.packet.also {
                pending = Proposal(it, execute, cancel)
            }
        }
    }

    @Synchronized fun resolve(packet: HitlApprovalPacket, approve: Boolean): Boolean {
        val job = pending?.takeIf { it.packet == packet } ?: return false
        val entry = if (approve) ledger.approve(packet.approvalId) else ledger.reject(packet.approvalId)
        pending = null
        if (entry == null || entry.meetingId != packet.meetingId || entry.actionType != packet.actionType) return false
        if (approve) job.execute() else job.cancel()
        return true
    }
}

/** Opt-in audio expiry is deliberately separate from deleting the reviewed notes. */
fun expireAudio(directory: File, days: Int, nowMs: Long): Int {
    if (days !in setOf(1, 7, 30)) return 0
    val cutoff = nowMs - days * 86_400_000L
    val pattern = Regex("""mtg-[A-Za-z0-9-]+\.wav""")
    return directory.listFiles().orEmpty().count {
        pattern.matches(it.name) && it.isFile && !Files.isSymbolicLink(it.toPath()) &&
            it.lastModified() in 1..cutoff && it.delete()
    }
}
