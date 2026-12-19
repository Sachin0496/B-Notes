package com.lenskart.bnotes.guard

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.ApprovalStatus
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.GuardStatus
import com.lenskart.bnotes.model.HitlApprovalPacket
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.RiskTier
import com.lenskart.bnotes.model.formatTimestamp
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.UUID

/** Persisted entry inside the risk-tiered HITL [ActionLedger]. */
data class LedgerEntry(
    val approvalId: String,
    val meetingId: String,
    val actionType: String,
    val riskTier: RiskTier,
    val targetLabel: String,
    val dryRunDiff: String,
    val reasonFlagged: String,
    val status: ApprovalStatus,
    val createdAtMs: Long,
    val resolvedAtMs: Long? = null
) {
    fun toPacket(): HitlApprovalPacket = HitlApprovalPacket(
        approvalId = approvalId,
        meetingId = meetingId,
        actionType = actionType,
        riskTier = riskTier,
        targetLabel = targetLabel,
        dryRunDiff = dryRunDiff,
        reasonFlagged = reasonFlagged,
        status = status,
        createdAtMs = createdAtMs
    )
}

/** Result returned when submitting an action to [ActionLedger.submit]. */
sealed class ActionExecutionResult {
    data class Executed(val entry: LedgerEntry, val output: String = "") : ActionExecutionResult()
    data class PendingApproval(val packet: HitlApprovalPacket) : ActionExecutionResult()
}

/** Persistence interface for [ActionLedger] (in-memory for JVM tests, SQLite WAL on Android). */
interface LedgerStore : Closeable {
    fun insertEntry(entry: LedgerEntry)
    fun updateStatus(approvalId: String, status: ApprovalStatus, resolvedAtMs: Long)
    /** Return a receipt only for the caller that consumed the pending request. */
    fun resolvePending(approvalId: String, status: ApprovalStatus, resolvedAtMs: Long): LedgerEntry? =
        synchronized(this) {
            require(status != ApprovalStatus.PENDING)
            val entry = getEntry(approvalId) ?: return null
            if (entry.status != ApprovalStatus.PENDING) return null
            updateStatus(approvalId, status, resolvedAtMs)
            entry.copy(status = status, resolvedAtMs = resolvedAtMs)
        }
    fun purge(meetingId: String): Int
    fun getEntry(approvalId: String): LedgerEntry?
    fun listEntries(meetingId: String? = null): List<LedgerEntry>
    fun listPending(): List<HitlApprovalPacket>
    override fun close() {}
}

/** Pure-Kotlin thread-safe in-memory [LedgerStore] for JVM unit tests and fallback. */
class InMemoryLedgerStore : LedgerStore {
    private val entries = linkedMapOf<String, LedgerEntry>()

    @Synchronized
    override fun insertEntry(entry: LedgerEntry) {
        check(entry.approvalId !in entries) { "Duplicate approval ID" }
        entries[entry.approvalId] = entry
    }

    @Synchronized
    override fun updateStatus(approvalId: String, status: ApprovalStatus, resolvedAtMs: Long) {
        val existing = entries[approvalId] ?: return
        if (existing.status != ApprovalStatus.PENDING || status == ApprovalStatus.PENDING) return
        entries[approvalId] = existing.copy(status = status, resolvedAtMs = resolvedAtMs)
    }

    @Synchronized
    override fun purge(meetingId: String): Int {
        val before = entries.size
        entries.values.removeAll { it.meetingId == meetingId }
        return before - entries.size
    }

    @Synchronized
    override fun getEntry(approvalId: String): LedgerEntry? = entries[approvalId]

    @Synchronized
    override fun listEntries(meetingId: String?): List<LedgerEntry> =
        if (meetingId == null) {
            entries.values.toList()
        } else {
            entries.values.filter { it.meetingId == meetingId }
        }

    @Synchronized
    override fun listPending(): List<HitlApprovalPacket> =
        entries.values
            .filter { it.status == ApprovalStatus.PENDING }
            .map { it.toPacket() }
}

/**
 * Android SQLite WAL-mode [LedgerStore] using strictly parameterized `?` queries & [ContentValues].
 */
class SqliteLedgerStore(private val dbFile: File) : LedgerStore {

    private val db: SQLiteDatabase by lazy {
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).also { database ->
            database.enableWriteAheadLogging()
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS action_ledger (
                    approval_id TEXT PRIMARY KEY,
                    meeting_id TEXT NOT NULL,
                    action_type TEXT NOT NULL,
                    risk_tier TEXT NOT NULL,
                    target_label TEXT NOT NULL,
                    dry_run_diff TEXT NOT NULL,
                    reason_flagged TEXT NOT NULL,
                    status TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    resolved_at_ms INTEGER
                )
                """.trimIndent()
            )
        }
    }

    override fun insertEntry(entry: LedgerEntry) {
        val values = ContentValues().apply {
            put("approval_id", entry.approvalId)
            put("meeting_id", entry.meetingId)
            put("action_type", entry.actionType)
            put("risk_tier", entry.riskTier.name)
            put("target_label", entry.targetLabel)
            put("dry_run_diff", entry.dryRunDiff)
            put("reason_flagged", entry.reasonFlagged)
            put("status", entry.status.name)
            put("created_at_ms", entry.createdAtMs)
            if (entry.resolvedAtMs != null) {
                put("resolved_at_ms", entry.resolvedAtMs)
            } else {
                putNull("resolved_at_ms")
            }
        }
        db.insertOrThrow("action_ledger", null, values)
    }

    override fun updateStatus(approvalId: String, status: ApprovalStatus, resolvedAtMs: Long) {
        resolvePending(approvalId, status, resolvedAtMs)
    }

    override fun resolvePending(approvalId: String, status: ApprovalStatus, resolvedAtMs: Long): LedgerEntry? {
        require(status != ApprovalStatus.PENDING)
        val entry = getEntry(approvalId) ?: return null
        val values = ContentValues().apply {
            put("status", status.name)
            put("resolved_at_ms", resolvedAtMs)
        }
        // Compare and set in SQLite so another connection cannot also claim the action.
        val changed = db.update(
            "action_ledger", values, "approval_id = ? AND status = ?",
            arrayOf(approvalId, ApprovalStatus.PENDING.name)
        )
        return if (changed == 1) entry.copy(status = status, resolvedAtMs = resolvedAtMs) else null
    }

    override fun purge(meetingId: String): Int =
        db.delete("action_ledger", "meeting_id = ?", arrayOf(meetingId))

    override fun getEntry(approvalId: String): LedgerEntry? {
        db.rawQuery(
            """
            SELECT approval_id, meeting_id, action_type, risk_tier, target_label,
                   dry_run_diff, reason_flagged, status, created_at_ms, resolved_at_ms
            FROM action_ledger
            WHERE approval_id = ?
            """.trimIndent(),
            arrayOf(approvalId)
        ).use { cursor ->
            return if (cursor.moveToNext()) rowToEntry(cursor) else null
        }
    }

    override fun listEntries(meetingId: String?): List<LedgerEntry> {
        val sql: String
        val args: Array<String>?
        if (meetingId == null) {
            sql = """
                SELECT approval_id, meeting_id, action_type, risk_tier, target_label,
                       dry_run_diff, reason_flagged, status, created_at_ms, resolved_at_ms
                FROM action_ledger
                ORDER BY created_at_ms ASC
            """.trimIndent()
            args = null
        } else {
            sql = """
                SELECT approval_id, meeting_id, action_type, risk_tier, target_label,
                       dry_run_diff, reason_flagged, status, created_at_ms, resolved_at_ms
                FROM action_ledger
                WHERE meeting_id = ?
                ORDER BY created_at_ms ASC
            """.trimIndent()
            args = arrayOf(meetingId)
        }
        val result = mutableListOf<LedgerEntry>()
        db.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(rowToEntry(cursor))
            }
        }
        return result
    }

    override fun listPending(): List<HitlApprovalPacket> {
        val result = mutableListOf<HitlApprovalPacket>()
        db.rawQuery(
            """
            SELECT approval_id, meeting_id, action_type, risk_tier, target_label,
                   dry_run_diff, reason_flagged, status, created_at_ms, resolved_at_ms
            FROM action_ledger
            WHERE status = ?
            ORDER BY created_at_ms ASC
            """.trimIndent(),
            arrayOf(ApprovalStatus.PENDING.name)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(rowToEntry(cursor).toPacket())
            }
        }
        return result
    }

    private fun rowToEntry(cursor: android.database.Cursor): LedgerEntry = LedgerEntry(
        approvalId = cursor.getString(0),
        meetingId = cursor.getString(1),
        actionType = cursor.getString(2),
        riskTier = RiskTier.valueOf(cursor.getString(3)),
        targetLabel = cursor.getString(4),
        dryRunDiff = cursor.getString(5),
        reasonFlagged = cursor.getString(6),
        status = ApprovalStatus.valueOf(cursor.getString(7)),
        createdAtMs = cursor.getLong(8),
        resolvedAtMs = if (cursor.isNull(9)) null else cursor.getLong(9)
    )

    override fun close() {
        db.close()
    }
}

/**
 * Risk-tiered Human-in-the-Loop (HITL) action ledger + Obsidian-compatible Markdown formatter.
 *
 * - `LOW` risk (`save_meeting_note`, `rename_speaker`, `toggle_action`): auto-executes locally with dry-run diff.
 * - `HIGH` risk (`export_markdown`, `delete_meeting`, unknown actions, or ANY action when
 *   [cautiousMode] is enabled): pauses and returns a [HitlApprovalPacket].
 */
class ActionLedger(
    private val store: LedgerStore = InMemoryLedgerStore(),
    @Volatile var cautiousMode: Boolean = false
) : Closeable {

    fun riskTierFor(actionType: String): RiskTier {
        if (cautiousMode) return RiskTier.HIGH
        return when (actionType.lowercase().trim()) {
            "save_meeting_note", "rename_speaker", "toggle_action" -> RiskTier.LOW
            "export_markdown", "delete_meeting" -> RiskTier.HIGH
            else -> RiskTier.HIGH
        }
    }

    fun submit(
        meetingId: String,
        actionType: String,
        targetLabel: String,
        dryRunDiff: String,
        reason: String = ""
    ): ActionExecutionResult {
        val normalizedAction = actionType.lowercase().trim()
        val effectiveTier = if (meetingId.isBlank() || meetingId == "*") RiskTier.HIGH else riskTierFor(normalizedAction)
        val safeReason = OfflineGuard.redactSecrets(reason).sanitizedText
        val nowMs = System.currentTimeMillis()
        val approvalId = "apr-${UUID.randomUUID()}"
        val safeDiff = OfflineGuard.redactSecrets(dryRunDiff).sanitizedText
        val safeTarget = OfflineGuard.redactSecrets(targetLabel).sanitizedText

        return if (effectiveTier == RiskTier.LOW) {
            val entry = LedgerEntry(
                approvalId = approvalId,
                meetingId = meetingId,
                actionType = normalizedAction,
                riskTier = RiskTier.LOW,
                targetLabel = safeTarget,
                dryRunDiff = safeDiff,
                reasonFlagged = safeReason.ifBlank { "Auto-approved low-risk local action" },
                status = ApprovalStatus.APPROVED,
                createdAtMs = nowMs,
                resolvedAtMs = nowMs
            )
            store.insertEntry(entry)
            ActionExecutionResult.Executed(entry)
        } else {
            val flaggedReason = when {
                safeReason.isNotBlank() -> safeReason
                meetingId.isBlank() || meetingId == "*" -> "No single meeting selected"
                cautiousMode -> "Escalated to HITL approval because cautiousMode is enabled"
                normalizedAction == "delete_meeting" -> "Destructive action permanently removes meeting record"
                normalizedAction == "export_markdown" -> "Export writes meeting transcript outside private app DB"
                else -> "Unclassified action defaults to HIGH risk approval"
            }
            val entry = LedgerEntry(
                approvalId = approvalId,
                meetingId = meetingId,
                actionType = normalizedAction,
                riskTier = RiskTier.HIGH,
                targetLabel = safeTarget,
                dryRunDiff = safeDiff,
                reasonFlagged = flaggedReason,
                status = ApprovalStatus.PENDING,
                createdAtMs = nowMs,
                resolvedAtMs = null
            )
            store.insertEntry(entry)
            ActionExecutionResult.PendingApproval(entry.toPacket())
        }
    }

    fun approve(approvalId: String): LedgerEntry? =
        store.resolvePending(approvalId, ApprovalStatus.APPROVED, System.currentTimeMillis())

    fun reject(approvalId: String): LedgerEntry? =
        store.resolvePending(approvalId, ApprovalStatus.REJECTED, System.currentTimeMillis())

    fun purge(meetingId: String): Int = store.purge(meetingId)

    fun pendingApprovals(): List<HitlApprovalPacket> = store.listPending()

    fun history(meetingId: String? = null): List<LedgerEntry> = store.listEntries(meetingId)

    /**
     * Formats [notes] into Obsidian-compatible Markdown with YAML frontmatter, Summary,
     * Decisions, Dropped & Revised, checkbox Action Items, and speaker-labelled Transcript.
     */
    fun formatMarkdown(notes: MeetingNotes): String {
        val sb = StringBuilder()
        // Re-scan old archives too. Never trust text attached to a blocked evidence ID.
        val rescanned = OfflineGuard().sanitize(notes.utterances)
        val blockedIds = (notes.guardEvents + rescanned.guardEvents)
            .filter { it.status == GuardStatus.BLOCK && it.utteranceId.isNotBlank() }
            .mapTo(hashSetOf()) { it.utteranceId }
        val blockedText = notes.utterances.asSequence().filter { it.id in blockedIds }
            .map { it.text.trim() }.filter { it.isNotBlank() && it != OfflineGuard.BLOCKED_PLACEHOLDER }
            .distinct().toList()
        val decisions = notes.decisions.filterNot { it.evidenceUtteranceId in blockedIds }
        val dropped = notes.droppedIdeas.filterNot { it.evidenceUtteranceId in blockedIds }
        val actions = notes.actionItems.filterNot { it.evidenceUtteranceId in blockedIds }
        fun scrub(text: String) =
            if (blockedText.any { text.contains(it, ignoreCase = true) }) OfflineGuard.BLOCKED_PLACEHOLDER
            else OfflineGuard.safeText(text)
        fun yaml(text: String) = scrub(text).replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\r", "\\r").replace("\n", "\\n")

        sb.appendLine("---")
        sb.appendLine("id: \"${yaml(notes.meetingId)}\"")
        sb.appendLine("title: \"${yaml(notes.title)}\"")
        sb.appendLine("duration_sec: ${"%.1f".format(Locale.US, notes.durationSec)}")
        sb.appendLine("duration: \"${formatTimestamp(notes.durationSec)}\"")
        sb.appendLine("model: \"${yaml(notes.modelUsed)}\"")
        sb.appendLine("processing_ms: ${notes.processingTimeMs}")
        sb.appendLine("created_at_ms: ${notes.createdAtMs}")
        sb.appendLine("tags: [b-notes, meeting, offline]")
        sb.appendLine("---")
        sb.appendLine()
        sb.appendLine("# ${scrub(notes.title)}")
        sb.appendLine()

        sb.appendLine("## Summary")
        sb.appendLine(scrub(notes.summary).ifBlank { "_No summary generated._" })
        sb.appendLine()

        sb.appendLine("## Decisions")
        val activeDecisions = decisions.filter { it.status == EdgeStatus.ACTIVE }
        if (activeDecisions.isEmpty()) {
            sb.appendLine("_No active decisions recorded._")
        } else {
            for (d in activeDecisions) {
                val ts = formatTimestamp(d.evidenceTimestampSec)
                sb.appendLine("- [${ts}] ${scrub(d.text)}")
            }
        }
        sb.appendLine()

        sb.appendLine("## Dropped & Revised")
        val supersededDecisions = decisions.filter { it.status == EdgeStatus.SUPERSEDED }
        val supersededActions = actions.filter { it.status == EdgeStatus.SUPERSEDED }
        if (dropped.isEmpty() && supersededDecisions.isEmpty() && supersededActions.isEmpty()) {
            sb.appendLine("_None._")
        } else {
            for (drop in dropped) {
                val ts = formatTimestamp(drop.evidenceTimestampSec)
                val reasonSuffix = if (drop.reason.isNotBlank()) " — _${scrub(drop.reason)}_" else ""
                sb.appendLine("- **DROPPED** [${ts}] ~~${scrub(drop.text)}~~$reasonSuffix")
            }
            for (rev in supersededDecisions) {
                val ts = formatTimestamp(rev.evidenceTimestampSec)
                val by = rev.supersededBy?.let { " → superseded by `${scrub(it)}`" }.orEmpty()
                sb.appendLine("- **SUPERSEDED** [${ts}] ~~${scrub(rev.text)}~~$by")
            }
            for (rev in supersededActions) {
                val ts = formatTimestamp(rev.evidenceTimestampSec)
                val by = rev.supersededBy?.let { " → superseded by `${scrub(it)}`" }.orEmpty()
                sb.appendLine("- **SUPERSEDED ACTION** [${ts}] ~~${scrub(rev.task)} (${scrub(rev.owner)}, ${scrub(rev.dueDate)})~~$by")
            }
        }
        sb.appendLine()

        sb.appendLine("## Action Items")
        val activeActions = actions.filter { it.status == EdgeStatus.ACTIVE }
        if (activeActions.isEmpty()) {
            sb.appendLine("_No active action items._")
        } else {
            for (item in activeActions) {
                val check = if (item.isDone) "x" else " "
                val ts = formatTimestamp(item.evidenceTimestampSec)
                val ownerLabel = if (item.isOpen || item.owner == ActionItem.OPEN_OWNER) {
                    "**${ActionItem.OPEN_OWNER}**"
                } else {
                    "**${scrub(item.owner)}**"
                }
                sb.appendLine("- [$check] ${scrub(item.task)} — Owner: $ownerLabel | Due: `${scrub(item.dueDate)}` [${ts}]")
            }
        }
        sb.appendLine()

        if (notes.guardEvents.isNotEmpty() || notes.verifierNotes.isNotEmpty()) {
            sb.appendLine("## Security & Verification")
            for (event in notes.guardEvents) {
                val detail = if (event.status == GuardStatus.BLOCK) OfflineGuard.BLOCKED_PLACEHOLDER else scrub(event.detail)
                sb.appendLine("- Guard [${event.status.name}/${scrub(event.category)}]: $detail")
            }
            for (vNote in notes.verifierNotes) {
                sb.appendLine("- Verifier: ${scrub(vNote)}")
            }
            sb.appendLine()
        }

        sb.appendLine("## Transcript")
        if (notes.utterances.isEmpty()) {
            sb.appendLine("_Empty transcript._")
        } else {
            for (utt in rescanned.utterances) {
                val ts = formatTimestamp(utt.startSec)
                val speaker = scrub(utt.speakerLabel.ifBlank { utt.speakerId })
                val line = if (utt.id in blockedIds) OfflineGuard.BLOCKED_PLACEHOLDER else utt.text
                sb.appendLine("- **[${ts}] $speaker:** $line")
            }
        }

        return sb.toString()
    }

    override fun close() {
        store.close()
    }
}
