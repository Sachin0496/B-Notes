package com.lenskart.bnotes.model

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lenskart.bnotes.graph.CommitmentMemory
import com.lenskart.bnotes.graph.RevisionChoice
import com.lenskart.bnotes.graph.buildCommitmentMemory
import com.lenskart.bnotes.llm.LiteRtMeetingSummarizer
import com.lenskart.bnotes.speech.withSpeechCheck
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class MeetingPreview(
    val meetingId: String,
    val title: String,
    val summary: String,
    val durationSec: Double,
    val createdAtMs: Long,
    val pending: Int
)

/** Private snapshots store the exact reviewed notes, including names and checked tasks.
 * Cross-meeting links are derived from these snapshots and explicit review choices. */
class MeetingArchive(private val directory: File) {
    private val gson = Gson()
    private val validId = Regex("mtg-[a-zA-Z0-9-]+")

    private val reviews = File(directory, "commitment-reviews.json")

    @Synchronized
    fun save(notes: MeetingNotes) {
        require(validId.matches(notes.meetingId))
        directory.mkdirs()
        writeAtomically(File(directory, "${notes.meetingId}.json"), notes)
    }

    private fun writeAtomically(target: File, data: Any) {
        val pending = Files.createTempFile(directory.toPath(), target.nameWithoutExtension + ".", ".tmp")
        try {
            Files.newBufferedWriter(pending).use { gson.toJson(data, it) }
            Files.move(pending, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    @Synchronized
    fun load(id: String): MeetingNotes? {
        if (!validId.matches(id)) return null
        return runCatching {
            val file = File(directory, "$id.json")
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
            file.bufferedReader().use { reader ->
                gson.fromJson(reader, MeetingNotes::class.java)?.takeIf {
                    it.meetingId == id && it.title.isNotBlank() &&
                        it.utterances.all { turn -> turn.text.isNotBlank() && turn.id.isNotBlank() &&
                            turn.startSec.isFinite() } &&
                        it.actionItems.all { action -> action.task.isNotBlank() && action.id.isNotBlank() } &&
                        (it.sourceAudioId == null || validId.matches(it.sourceAudioId))
                }?.let { notes ->
                    // Legacy snapshots can omit optional collections. Gson bypasses Kotlin defaults.
                    notes.copy(summary = notes.summary.orEmpty(), guardEvents = notes.guardEvents.orEmpty(),
                        verifierNotes = notes.verifierNotes.orEmpty(),
                        utterances = notes.utterances.map { it.copy(speakerLabel = it.speakerLabel.orEmpty()) },
                        actionItems = notes.actionItems.map { it.copy(
                            owner = it.owner.orEmpty(), dueDate = it.dueDate.orEmpty(),
                            evidenceUtteranceId = it.evidenceUtteranceId.orEmpty()
                        ) })
                }?.withSpeechCheck()?.recoverSummary()
            }
        }.getOrNull()
    }

    /** Older snapshots can contain just the template or a count of transcript rows.
     * Recover display text locally without rewriting the file or changing reviewed tasks. */
    private fun MeetingNotes.recoverSummary(): MeetingNotes {
        val saved: String? = summary // Gson can return null for an absent field in an old snapshot.
        val countsOnly = modelUsed == LiteRtMeetingSummarizer.MODEL_NAME_FALLBACK &&
            saved?.startsWith("$title involved ") == true && " utterances." in saved && "Active decisions:" !in saved
        if (!countsOnly && saved != null && saved.any { it.isLetterOrDigit() }) return this
        val recovered = LiteRtMeetingSummarizer().summarize(meetingId, title, utterances, durationSec)
        return copy(summary = recovered.summary, modelUsed = recovered.modelUsed)
    }

    @Synchronized
    fun all(): List<MeetingNotes> = directory.listFiles().orEmpty().asSequence()
        .filter { it.extension == "json" && validId.matches(it.nameWithoutExtension) }
        .mapNotNull { load(it.nameWithoutExtension) }
        .sortedByDescending { it.createdAtMs }
        .toList()

    fun recent(meetings: List<MeetingNotes> = all()): List<MeetingPreview> = meetings.map {
        MeetingPreview(it.meetingId, it.title, it.summary.take(220), it.durationSec, it.createdAtMs,
            it.actionItems.count { item -> !item.isDone && item.status == EdgeStatus.ACTIVE })
    }

    @Synchronized
    fun commitments(meetings: List<MeetingNotes> = all()): CommitmentMemory {
        val choices = readReviews()
        val memory = buildCommitmentMemory(meetings, choices)
        // Preserve ambiguity even after the original candidates are checked off or deleted.
        val ambiguous = memory.revisions.filter { it.candidates.size > 1 && it.id !in choices }
        if (ambiguous.isNotEmpty()) {
            ambiguous.forEach { choices[it.id] = RevisionChoice() }
            writeAtomically(reviews, choices)
        }
        return memory
    }

    /** Null resets a decision, an empty string keeps the original deadline. Ignore callbacks
     * from a stale screen if the underlying evidence or selected task has since disappeared. */
    @Synchronized
    fun reviewRevision(revisionId: String, targetId: String?): CommitmentMemory {
        val meetings = all()
        val choices = readReviews()
        val current = buildCommitmentMemory(meetings, choices)
        val proposal = current.revisions.find { it.id == revisionId } ?: return current
        if (!targetId.isNullOrEmpty() && proposal.candidates.none { it.id == targetId }) return current
        val requireReview = choices[revisionId]?.requireReview == true || proposal.candidates.size > 1
        if (targetId == null && !requireReview) choices.remove(revisionId)
        else choices[revisionId] = RevisionChoice(targetId, requireReview)
        writeAtomically(reviews, choices)
        return buildCommitmentMemory(meetings, choices)
    }

    private fun readReviews(): MutableMap<String, RevisionChoice> {
        if (!reviews.isFile || Files.isSymbolicLink(reviews.toPath())) return mutableMapOf()
        return runCatching {
            reviews.bufferedReader().use { reader ->
                gson.fromJson(reader, JsonObject::class.java).entrySet()
                    .filter { it.value.isJsonObject }
                    .associateTo(mutableMapOf()) { it.key to gson.fromJson(it.value, RevisionChoice::class.java) }
            }
        }.getOrElse { mutableMapOf() }
    }

    @Synchronized
    fun delete(id: String): Boolean {
        if (!validId.matches(id)) return false
        val file = File(directory, "$id.json")
        val choices = readReviews()
        // A deleted target must never cause a different remaining candidate to be auto-selected.
        // Keep only the request for review, without the deleted target's identifier.
        val updated = choices.filterKeys { !it.startsWith("$id:") }.mapValues { (_, choice) ->
            if (choice.targetId?.startsWith("$id:") == true) RevisionChoice() else choice
        }
        if (updated != choices) writeAtomically(reviews, updated)
        // Remove temp snapshots left by interrupted saves, including the original fixed name.
        directory.listFiles().orEmpty().filter { it.name == "$id.tmp" ||
            (it.name.startsWith("$id.") && it.extension == "tmp") }.forEach { it.delete() }
        return file.delete()
    }
}
