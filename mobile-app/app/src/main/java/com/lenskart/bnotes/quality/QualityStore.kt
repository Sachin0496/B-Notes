package com.lenskart.bnotes.quality

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.lenskart.bnotes.BuildConfig
import com.lenskart.bnotes.model.MeetingNotes
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class SavedScore(
    val meetingKey: String,
    val revision: String,
    // Older scores only contain a self-reported "live" bit. Missing verification defaults to false.
    @SerializedName("verifiedLive") val live: Boolean,
    val metrics: Measurements,
    val time: Long = System.currentTimeMillis()
)

internal data class QualityHistory(
    val scores: List<SavedScore>,
    val cases: List<Regression>
) {
    // Score each meeting once. WER and DER describe speech quality independently of task success.
    fun liveOutcomes(revision: String): Counts {
        val labeled = scores.filter { it.live && it.revision == revision }
            .distinctBy { it.meetingKey }
            .map { it.metrics.copy(words = null, diarization = null) }
            .filter { it.hasLabels }
        return Counts(labeled.count { it.exact }, labeled.size)
    }

    fun gated(revision: String) = cases.any { !it.latest.passed || it.latest.revision != revision }
}

internal fun MeetingNotes.liveEligible(allowLive: Boolean) = allowLive &&
    meetingId.startsWith("mtg-") && sourceAudioId == null &&
    utterances.any { it.text.isNotBlank() } &&
    actionItems.none { it.ownerReviewed } &&
    verifierNotes.none { it.startsWith("User reviewed owner and date for ") }

/** Use Context.noBackupFilesDir, serialized across all UI and pipeline instances. Call off main. */
class QualityStore(
    directory: File,
    val revision: String = BuildConfig.QUALITY_REVISION
) {
    private val file = File(directory, "meeting-quality.json")
    private val pending = File(directory, "meeting-quality.tmp")

    internal fun read(): QualityHistory = synchronized(lock) {
        if (!file.exists()) return QualityHistory(emptyList(), emptyList())
        file.bufferedReader().use { reader ->
            val data = gson.fromJson(reader, QualityHistory::class.java)
            // Reject incomplete snapshots instead of replacing failed checks with a clean slate.
            checkNotNull(data)
            data.scores.forEach { check(it.meetingKey.isNotBlank() && it.revision.isNotBlank() && it.metrics.hasLabels) }
            data.cases.forEach {
                check(it.id.isNotBlank() && it.meetingKey.isNotBlank() && it.input.turns.isNotEmpty())
                check(it.latest.revision.isNotBlank() && it.latest.measurements.hasLabels)
            }
            data
        }
    }

    internal fun score(
        notes: MeetingNotes,
        reference: Reference,
        live: Boolean,
        allowLive: Boolean = false
    ): SavedScore {
        require(!live || notes.liveEligible(allowLive)) { "Only verified live recordings can be marked as judge cases." }
        val entry = SavedScore(key(notes.meetingId), revision, live, evaluate(notes, reference))
        synchronized(lock) {
            val data = read()
            write(data.copy(scores = listOf(entry) + data.scores.filterNot { it.meetingKey == entry.meetingKey }))
        }
        return entry
    }

    internal fun capture(meetingId: String, draft: ReplayInput): Regression = synchronized(lock) {
        val meetingKey = key(meetingId)
        val id = key(meetingKey + gson.toJson(draft.turns) + gson.toJson(draft.expected))
        val data = read()
        val existing = data.cases.firstOrNull { it.id == id }
        val result = existing?.rerun(revision) ?: Regression(id, meetingKey, draft, draft.run(revision))
        write(data.copy(cases = listOf(result) + data.cases.filterNot { it.id == id }))
        result
    }

    /** Stale or unreadable results fail closed until a successful replay or explicit reset. */
    fun requiresFallback(): Boolean = runCatching { read().gated(revision) }.getOrDefault(true)

    fun replayIfChanged(): Boolean = runCatching { rerun(onlyChanged = true).gated(revision) }.getOrDefault(true)

    internal fun rerun(onlyChanged: Boolean = false): QualityHistory = synchronized(lock) {
        val data = read()
        val updated = data.copy(cases = data.cases.map {
            if (onlyChanged && it.latest.revision == revision) it else it.rerun(revision)
        })
        if (data != updated) write(updated)
        updated
    }

    internal fun deleteCase(id: String) = synchronized(lock) {
        val data = read()
        write(data.copy(cases = data.cases.filterNot { it.id == id }))
    }

    fun deleteMeeting(meetingId: String) = synchronized(lock) {
        val data = read()
        val id = key(meetingId)
        write(data.copy(scores = data.scores.filterNot { it.meetingKey == id }, cases = data.cases.filterNot { it.meetingKey == id }))
    }

    fun clear() = synchronized(lock) {
        Files.deleteIfExists(pending.toPath())
        Files.deleteIfExists(file.toPath())
        Unit
    }

    private fun write(data: QualityHistory) {
        file.parentFile?.mkdirs()
        try {
            pending.bufferedWriter().use { gson.toJson(data, it) }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }

    companion object {
        private val gson = Gson()
        private val lock = Any()
        internal fun key(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
    }
}
