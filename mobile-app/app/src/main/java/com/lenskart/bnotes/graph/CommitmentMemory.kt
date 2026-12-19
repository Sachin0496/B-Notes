package com.lenskart.bnotes.graph

import com.lenskart.bnotes.guard.OfflineGuard
import com.lenskart.bnotes.llm.DeterministicMeetingExtractor
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.GuardStatus
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance
import java.util.UUID

/** A once-ambiguous correction always requires a choice, even if another task later closes. */
internal data class RevisionChoice(val targetId: String? = null, val requireReview: Boolean = true)

data class CommitmentEvidence(
    val meetingId: String,
    val title: String,
    val utteranceId: String,
    val timestampSec: Double,
    val quote: String
)

data class Commitment(
    val id: String,
    val owner: String,
    val task: String,
    val dueDate: String,
    val evidence: List<CommitmentEvidence>
)

/** Candidate snapshots contain the date *before* the proposed change. */
data class DeadlineRevision(
    val id: String,
    val owner: String,
    val dueDate: String,
    val source: CommitmentEvidence,
    val candidates: List<Commitment>,
    val targetId: String?,
    val reviewed: Boolean
)

data class CommitmentMemory(
    val pending: List<Commitment> = emptyList(),
    val revisions: List<DeadlineRevision> = emptyList(),
    private val reviewedNames: List<Pair<String, String>> = emptyList()
) {
    /** A spelling hint is for the review form only. It never merges two owners. */
    fun nameHints(owner: String, excludingMeetingId: String? = null): List<String> {
        if (owner.length !in 3..64) return emptyList()
        val query = named(owner)?.takeIf { it.length >= 3 } ?: return emptyList()
        val limit = if (query.length >= 6) 2 else 1
        return reviewedNames.asSequence().filter { it.first != excludingMeetingId }
            .map { it.second }.distinctBy(::normalized).filter { it != owner.trim() }
            .map { it to spellingDistance(query, normalized(it)) }
            .filter { it.second <= limit }.sortedBy { it.second }.map { it.first }.take(3).toList()
    }

    /** Retrieve only named, active commitments tied to the current conversation. Never infer
     * identity from a recording-local diarizer label or add these hints to the transcript. */
    fun relatedTo(utterances: List<Utterance>, excludingMeetingId: String? = null): List<String> {
        if (pending.isEmpty() || utterances.isEmpty()) return emptyList()
        val transcript = utterances.map { " ${normalized(it.text)} " }
        val speakers = utterances.mapNotNull { named(it.speakerLabel) }.toSet()
        return pending.mapNotNull { item ->
            val owner = named(item.owner) ?: return@mapNotNull null
            val source = item.evidence.first()
            if (source.meetingId == excludingMeetingId) return@mapNotNull null
            val task = normalized(item.task)
            val specific = task.split(' ').count { it.length >= 3 && it !in setOf("the", "and", "for") } >= 2
            if (owner !in speakers && transcript.none { " $owner " in it || (specific && " $task " in it) })
                return@mapNotNull null
            "${item.owner} · ${item.task} · ${item.dueDate} · ${source.title}"
        }.take(5)
    }
}

private val separators = Regex("[^\\p{L}\\p{M}\\p{N}]+")
private fun normalized(value: String) = value.lowercase().replace(separators, " ").trim()
private val anonymous = Regex(
    """(?:speaker|spk|person|participant|voice|unknown|user|guest|वक्ता|स्पीकर)(?: ?(?:\d+|[a-z]|one|two|three|four|five))?|open unassigned|unassigned|open|someone|somebody|everyone|anyone|team|we|they|you|i|me|self|no owner|tbd|कोई|मैं"""
)
private fun named(owner: String) = normalized(owner).takeIf { name ->
    name.any(Char::isLetter) && !anonymous.matches(name)
}

// Use exact phrases after stripping only known framing words and the extracted trailing date.
// Similar-sounding tasks or a common recipient alone are not sufficient to merge commitments.
internal fun taskLabel(action: ActionItem): String {
    val subject = Regex.escape(action.owner.trim())
    val lead = Regex("""^(?:@?$subject\s+(?:(?:will|to|shall|needs to|please)\s+)|I(?:['’]ll| will)\s+|(?:someone|somebody)\s+(?:should|needs to)\s+|we need to\s+)""", RegexOption.IGNORE_CASE)
    var text = action.task.trim().trimEnd('.', '!', '।').replaceFirst(lead, "")
    if (action.dueDate != ActionItem.NO_DATE && action.dueDate.isNotBlank()) {
        val tail = Regex("""\s+(?:(?:by|on|before|till|until)\s+)?${Regex.escape(action.dueDate)}$""", RegexOption.IGNORE_CASE)
        text = text.replace(tail, "")
    }
    return text.trim().ifEmpty { action.task }
}

private val changeDate = Regex(
    """^(?:please\s+)?(?:move|change|push|shift|update|extend)\s+@?([\p{L}\p{M}.'’-]+(?:\s+[\p{L}\p{M}.'’-]+){0,2})(?:['’]s)?\s+(?:deadline|due date)(?:\s+from\s+(.+?))?\s+to\s+(.+?)\s*[.!।;]?$""",
    RegexOption.IGNORE_CASE
)

private fun key(meetingId: String, vararg fields: String) =
    "$meetingId:" + UUID.nameUUIDFromBytes(fields.joinToString("\u0000").toByteArray())

/** Replay reviewed snapshots in recording order. The only separate persisted state is a map
 * of review choices, never a second copy of the transcript or a mutation of earlier meetings. */
internal fun buildCommitmentMemory(
    meetings: List<MeetingNotes>,
    choices: Map<String, RevisionChoice>
): CommitmentMemory {
    val tasks = linkedMapOf<String, Commitment>()
    val revisions = mutableListOf<DeadlineRevision>()
    val reviewedNames = ArrayDeque<Pair<String, String>>()
    val extractor = DeterministicMeetingExtractor()
    val guard = OfflineGuard()

    fun propose(id: String, due: String, source: CommitmentEvidence, candidates: List<Commitment>, explicit: Boolean) {
        if (candidates.isEmpty() || candidates.all { normalized(it.dueDate) == normalized(due) }) return
        val choice = choices[id]
        val selected = when {
            choice?.targetId != null -> candidates.find { it.id == choice.targetId }
            explicit && choice?.requireReview != true -> candidates.singleOrNull()
            else -> null
        }
        val reviewed = choice?.targetId == "" || (choice?.targetId != null && selected != null)
        revisions += DeadlineRevision(id, candidates.first().owner, due, source, candidates, selected?.id, reviewed)
        if (selected != null) {
            tasks[selected.id] = selected.copy(dueDate = due, evidence = selected.evidence + source)
        }
    }

    for (meeting in meetings.sortedWith(compareBy({ it.createdAtMs }, { it.meetingId }))) {
        val mid = meeting.meetingId
        val safe = guard.sanitize(meeting.utterances)
        val blocked = (safe.guardEvents + meeting.guardEvents).filter { it.status == GuardStatus.BLOCK }
            .map { it.utteranceId }.toSet()
        val turns = safe.utterances.associateBy { it.id }
        fun evidence(id: String, at: Double): CommitmentEvidence {
            val turn = turns[id]
            return CommitmentEvidence(mid, OfflineGuard.safeText(meeting.title), id, turn?.startSec ?: at, turn?.text.orEmpty())
        }

        // A spoken correction can have no extracted action in the new meeting. Only accept a
        // complete affirmative instruction with a recognized date. Questions and negations fail.
        val commands = mutableSetOf<String>()
        for (turn in safe.utterances) {
            if (turn.id in blocked || !turn.isFinal || !turn.text.contains("deadline", true) &&
                !turn.text.contains("due date", true)) continue
            for ((index, clause) in extractor.splitClauses(turn.text).withIndex()) {
                val match = changeDate.matchEntire(clause) ?: continue
                val spokenName = match.groupValues[1].replace('’', '\'').removeSuffix("'s")
                val owner = named(spokenName) ?: continue
                val from = match.groupValues[2]
                val raw = match.groupValues[3]
                val date = extractor.extractDueDate(raw) ?: continue
                if (!raw.equals(date, ignoreCase = true)) continue
                val candidates = tasks.values.filter {
                    named(it.owner) == owner && (from.isEmpty() || normalized(it.dueDate) == normalized(from))
                }
                if (candidates.isEmpty()) continue
                commands.add(turn.id)
                propose(key(mid, turn.id, index.toString(), clause), date, evidence(turn.id, turn.startSec),
                    candidates, explicit = true)
            }
        }

        for (action in meeting.actionItems) {
            if (action.status != EdgeStatus.ACTIVE || action.evidenceUtteranceId in blocked) continue
            if (action.evidenceUtteranceId in commands && (changeDate.matches(action.task) ||
                    action.task.contains("deadline", true) || action.task.contains("due date", true))) continue
            val owner = if (action.isOpen || action.owner.isBlank()) ActionItem.OPEN_OWNER else OfflineGuard.safeText(action.owner.trim())
            val name = named(owner)
            if (action.ownerReviewed && name != null && owner.length <= 64 &&
                owner == action.owner.trim() && owner.none(Char::isISOControl)) {
                val spelling = mid to owner
                reviewedNames.remove(spelling)
                reviewedNames.addFirst(spelling)
                if (reviewedNames.size > 64) reviewedNames.removeLast()
            }
            val task = OfflineGuard.safeText(taskLabel(action))
            if (task == OfflineGuard.BLOCKED_PLACEHOLDER) continue
            val due = OfflineGuard.safeText(action.dueDate).ifBlank { ActionItem.NO_DATE }
            val source = evidence(action.evidenceUtteranceId, action.evidenceTimestampSec)
            val previous = if (name == null) null else tasks.values.singleOrNull {
                it.evidence.first().meetingId != mid && named(it.owner) == name &&
                    normalized(it.task) == normalized(task)
            }
            val id = key(mid, action.id, owner, task, due)
            when {
                action.isDone -> if (previous != null) tasks.remove(previous.id)
                previous == null -> tasks[id] = Commitment(id, owner, task, due, listOf(source))
                due != ActionItem.NO_DATE && previous.dueDate != ActionItem.NO_DATE &&
                    normalized(previous.dueDate) != normalized(due) ->
                    propose(id, due, source, listOf(previous), explicit = false)
                else -> tasks[previous.id] = previous.copy(
                    dueDate = if (due == ActionItem.NO_DATE) previous.dueDate else due,
                    evidence = previous.evidence + source
                )
            }
        }
    }
    val current = tasks.keys
    val visible = revisions.mapNotNull { revision ->
        val candidates = revision.candidates.filter { it.id in current }
        if (candidates.isEmpty() || revision.targetId != null && revision.targetId !in current) null
        else revision.copy(candidates = candidates)
    }
    return CommitmentMemory(tasks.values.toList().asReversed(), visible.asReversed(), reviewedNames.toList())
}
