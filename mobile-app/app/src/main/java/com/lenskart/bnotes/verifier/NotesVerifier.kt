package com.lenskart.bnotes.verifier

import com.lenskart.bnotes.guard.OfflineGuard
import com.lenskart.bnotes.llm.DeterministicMeetingExtractor
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.DecisionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance

/**
 * Independent post-LLM verifier that NEVER trusts self-reported model claims.
 *
 * Enforces:
 * 1. Any `owner` without an assignment in the relevant clause
 *    is forced to [ActionItem.OPEN_OWNER] (`isOpen = true`).
 * 2. Any `dueDate` not grounded in raw utterances is forced to [ActionItem.NO_DATE].
 * 3. Any decision overlapping a dropped/cancelled phrase or matching a dropped idea is moved
 *    out of [MeetingNotes.decisions] into [MeetingNotes.droppedIdeas] (`EdgeStatus.DROPPED`).
 * 4. Applies mid-meeting date/owner revision cues against older active entries (`EdgeStatus.SUPERSEDED`).
 * 5. Attaches best-matching `[mm:ss]` evidence utterance ID & timestamp to every decision/action.
 * 6. Scrubs leaked secrets (API keys, PINs, OTPs, CVVs) from summary, decisions, and action items.
 */
class NotesVerifier(
    private val extractor: DeterministicMeetingExtractor = DeterministicMeetingExtractor()
) {

    fun verify(notes: MeetingNotes, rawUtterances: List<Utterance>): MeetingNotes {
        val verifierNotes = notes.verifierNotes.toMutableList()
        // An unrelated name, speaker label or date elsewhere in the meeting is not evidence.
        val revisions = extractor.detectRevisions(rawUtterances).associateBy { it.utteranceId }
        val utteranceById = rawUtterances.associateBy { it.id }

        // 1. Scrub secrets from summary
        val summaryScrub = OfflineGuard.redactSecrets(notes.summary)
        if (summaryScrub.redactedCount > 0) {
            verifierNotes.add("Scrubbed ${summaryScrub.redactedCount} sensitive credential(s) from summary")
        }
        val cleanSummary = summaryScrub.sanitizedText

        // 2. Start dropped list with scrubbed & evidence-linked dropped ideas
        val verifiedDropped = notes.droppedIdeas.mapNotNull { item ->
            val scrub = OfflineGuard.redactSecrets(item.text)
            val reasonScrub = OfflineGuard.redactSecrets(item.reason)
            if (scrub.redactedCount + reasonScrub.redactedCount > 0) {
                verifierNotes.add("Scrubbed secret from dropped idea '${item.id}'")
            }
            val evidence = resolveEvidence(scrub.sanitizedText, item.evidenceUtteranceId, utteranceById, rawUtterances)
            if (evidence == null) {
                verifierNotes.add("Omitted a dropped idea with no supporting turn.")
                return@mapNotNull null
            }
            item.copy(
                text = scrub.sanitizedText,
                reason = reasonScrub.sanitizedText,
                status = EdgeStatus.DROPPED,
                evidenceUtteranceId = evidence.id,
                evidenceTimestampSec = evidence.startSec
            )
        }.toMutableList()

        // 3. Verify decisions (move dropped/cancelled ideas out of decisions, attach evidence, scrub secrets)
        val verifiedDecisions = mutableListOf<DecisionItem>()
        for (dec in notes.decisions) {
            val scrub = OfflineGuard.redactSecrets(dec.text)
            val reasonScrub = OfflineGuard.redactSecrets(dec.reason)
            if (scrub.redactedCount + reasonScrub.redactedCount > 0) {
                verifierNotes.add("Scrubbed secret from decision '${dec.id}'")
            }
            val cleanedText = scrub.sanitizedText
            val evidence = if (dec.evidenceUtteranceId in revisions &&
                notes.decisions.any { it.supersededBy == dec.id }) utteranceById[dec.evidenceUtteranceId]
            else resolveEvidence(cleanedText, dec.evidenceUtteranceId, utteranceById, rawUtterances)
            if (evidence == null) {
                verifierNotes.add("Omitted a decision with no supporting turn.")
                continue
            }
            if (!extractor.isDroppedClause(cleanedText) &&
                extractor.splitClauses(evidence.text).filter { textOverlaps(cleanedText, it) }
                    .let { it.isNotEmpty() && it.all(extractor::isDroppedClause) }) {
                verifierNotes.add("Omitted a decision contradicted by its source.")
                continue
            }
            val fixed = dec.copy(
                text = cleanedText,
                reason = reasonScrub.sanitizedText,
                evidenceUtteranceId = evidence.id,
                evidenceTimestampSec = evidence.startSec
            )

            val matchesDroppedPhrase = fixed.status == EdgeStatus.ACTIVE && extractor.isDroppedClause(fixed.text)
            val overlapsDroppedItem = fixed.status == EdgeStatus.ACTIVE && verifiedDropped.any {
                textOverlaps(fixed.text, it.text)
            }
            if (matchesDroppedPhrase || overlapsDroppedItem) {
                verifiedDropped.add(
                    fixed.copy(
                        status = EdgeStatus.DROPPED,
                        reason = fixed.reason.ifBlank { "Moved from decisions by verifier (dropped/cancelled idea)" }
                    )
                )
                verifierNotes.add("Moved dropped idea out of active decisions: '${fixed.text}'")
            } else {
                verifiedDecisions.add(fixed)
            }
        }

        // 4. Verify action items (ground owner, ground due date, attach evidence, scrub secrets)
        val verifiedActions = mutableListOf<ActionItem>()
        for (action in notes.actionItems) {
            val taskScrub = OfflineGuard.redactSecrets(action.task)
            if (taskScrub.redactedCount > 0) {
                verifierNotes.add("Scrubbed secret from action item '${action.id}'")
            }
            val cleanTask = taskScrub.sanitizedText

            val evidence = if (action.evidenceUtteranceId in revisions &&
                notes.actionItems.any { it.supersededBy == action.id }) utteranceById[action.evidenceUtteranceId]
            else resolveEvidence(cleanTask, action.evidenceUtteranceId, utteranceById, rawUtterances)
            if (evidence == null) {
                verifierNotes.add("Omitted a follow-up with no supporting turn.")
                continue
            }
            val original = notes.actionItems.firstOrNull { it.supersededBy == action.id }
            val revision = if (original != null) revisions[evidence.id] else null
            val taskTokens = tokenize(cleanTask)
            val clause = revision?.rawClause ?: evidence.let { turn ->
                extractor.splitClauses(turn.text).maxByOrNull {
                    tokenize(it).intersect(taskTokens).size
                }
            }.orEmpty()
            val assignment = extractor.extractActionItem(clause, evidence)
            if (revision == null && (extractor.isDroppedClause(clause) ||
                    (assignment == null && (clause.endsWith("?") ||
                    Regex("""(?i)\b(?:will not|won['’]?t|cannot|can't|nahi|nahin)\b|नहीं""").containsMatchIn(clause))))) {
                verifierNotes.add("Omitted a follow-up contradicted by its source.")
                continue
            }
            val candidateOwner = action.owner.trim()
            val assigned = when (revision?.kind) {
                DeterministicMeetingExtractor.RevisionKind.OWNER -> revision.newValue
                DeterministicMeetingExtractor.RevisionKind.DATE -> original?.owner
                else -> assignment?.owner
            }
            val ownerGrounded = minOf(action.confidence, evidence.confidence) >= 0.60f &&
                candidateOwner.isNotBlank() &&
                !candidateOwner.equals(ActionItem.OPEN_OWNER, ignoreCase = true) &&
                candidateOwner.equals(assigned, ignoreCase = true) &&
                (revision != null || taskTokens.intersect(tokenize(clause)).isNotEmpty())

            val finalOwner: String
            val finalIsOpen: Boolean
            if (ownerGrounded) {
                finalOwner = candidateOwner
                finalIsOpen = false
            } else {
                if (candidateOwner.isNotBlank() && !candidateOwner.equals(ActionItem.OPEN_OWNER, ignoreCase = true)) {
                    verifierNotes.add("Unverified owner '$candidateOwner' forced to ${ActionItem.OPEN_OWNER} for task: '$cleanTask'")
                }
                finalOwner = ActionItem.OPEN_OWNER
                finalIsOpen = true
            }

            val candidateDate = action.dueDate.trim()
            val dateGrounded = candidateDate.isNotBlank() &&
                !candidateDate.equals(ActionItem.NO_DATE, ignoreCase = true) &&
                (isDueDateGrounded(candidateDate, clause.lowercase()) ||
                    (revision?.kind == DeterministicMeetingExtractor.RevisionKind.OWNER &&
                        candidateDate.equals(original?.dueDate, ignoreCase = true)))

            val finalDate = if (dateGrounded) {
                candidateDate
            } else {
                if (candidateDate.isNotBlank() && !candidateDate.equals(ActionItem.NO_DATE, ignoreCase = true)) {
                    verifierNotes.add("Unverified due date '$candidateDate' cleared to ${ActionItem.NO_DATE} for task: '$cleanTask'")
                }
                ActionItem.NO_DATE
            }

            verifiedActions.add(
                action.copy(
                    task = cleanTask,
                    owner = finalOwner,
                    dueDate = finalDate,
                    isOpen = finalIsOpen,
                    evidenceUtteranceId = evidence.id,
                    evidenceTimestampSec = evidence.startSec
                )
            )
        }

        // 5. Apply mid-meeting revision cues to catch any active conflicts missed by the LLM
        applyMissedRevisions(rawUtterances, verifiedDecisions, verifiedActions, verifierNotes)

        return notes.copy(
            summary = cleanSummary,
            decisions = verifiedDecisions,
            droppedIdeas = verifiedDropped,
            actionItems = verifiedActions,
            verifierNotes = verifierNotes.distinct()
        )
    }

    private fun applyMissedRevisions(
        rawUtterances: List<Utterance>,
        decisions: MutableList<DecisionItem>,
        actions: MutableList<ActionItem>,
        verifierNotes: MutableList<String>
    ) {
        val revisions = extractor.detectRevisions(rawUtterances)
        for (rev in revisions) {
            // The extractor may already have linked this correction. Matching on
            // the new weekday alone would also supersede unrelated assignments.
            if (actions.any { old -> old.supersededBy != null && actions.any {
                    it.id == old.supersededBy && it.evidenceUtteranceId == rev.utteranceId
                } } || decisions.any { old -> old.supersededBy != null && decisions.any {
                    it.id == old.supersededBy && it.evidenceUtteranceId == rev.utteranceId
                } }) continue
            when (rev.kind) {
                DeterministicMeetingExtractor.RevisionKind.DATE -> {
                    val newDate = extractor.extractDueDate(rev.newValue) ?: rev.newValue
                    val activeMatches = actions.indices.filter { idx ->
                        val a = actions[idx]
                        a.status == EdgeStatus.ACTIVE &&
                            a.evidenceTimestampSec < rev.timestampSec &&
                            (rev.oldValue.isBlank() || a.dueDate.contains(rev.oldValue, ignoreCase = true)) &&
                            !a.dueDate.equals(newDate, ignoreCase = true)
                    }
                    val newerAction = actions.firstOrNull {
                        it.evidenceUtteranceId == rev.utteranceId && it.status == EdgeStatus.ACTIVE && it.dueDate.contains(newDate, ignoreCase = true)
                    }
                    if (newerAction != null) {
                        for (idx in activeMatches.takeLast(1)) {
                            val old = actions[idx]
                            actions[idx] = old.copy(status = EdgeStatus.SUPERSEDED, supersededBy = newerAction.id)
                            verifierNotes.add("Verifier superseded outdated action '${old.id}' (${old.dueDate} -> $newDate)")
                        }
                    }

                    val oldDecMatches = decisions.indices.filter { idx ->
                        val d = decisions[idx]
                        d.status == EdgeStatus.ACTIVE &&
                            d.evidenceTimestampSec < rev.timestampSec &&
                            (rev.oldValue.isBlank() || d.text.contains(rev.oldValue, ignoreCase = true)) &&
                            !d.text.contains(newDate, ignoreCase = true)
                    }
                    val newerDec = decisions.firstOrNull {
                        it.evidenceUtteranceId == rev.utteranceId && it.status == EdgeStatus.ACTIVE && it.text.contains(newDate, ignoreCase = true)
                    }
                    if (newerDec != null) {
                        for (idx in oldDecMatches.takeLast(1)) {
                            val old = decisions[idx]
                            decisions[idx] = old.copy(status = EdgeStatus.SUPERSEDED, supersededBy = newerDec.id)
                            verifierNotes.add("Verifier superseded outdated decision '${old.id}'")
                        }
                    }
                }

                DeterministicMeetingExtractor.RevisionKind.OWNER -> {
                    val newerAction = actions.firstOrNull {
                        it.evidenceUtteranceId == rev.utteranceId && it.status == EdgeStatus.ACTIVE && it.owner.equals(rev.newValue, ignoreCase = true)
                    } ?: continue
                    val oldMatches = actions.indices.filter { idx ->
                        val a = actions[idx]
                        a.status == EdgeStatus.ACTIVE &&
                            a.id != newerAction.id &&
                            a.evidenceTimestampSec < rev.timestampSec &&
                            (rev.oldValue.isBlank() || a.owner.equals(rev.oldValue, ignoreCase = true)) &&
                            !a.owner.equals(rev.newValue, ignoreCase = true)
                    }
                    for (idx in oldMatches.takeLast(1)) {
                        val old = actions[idx]
                        actions[idx] = old.copy(status = EdgeStatus.SUPERSEDED, supersededBy = newerAction.id)
                        verifierNotes.add("Verifier superseded reassigned action '${old.id}' (${old.owner} -> ${rev.newValue})")
                    }
                }

                DeterministicMeetingExtractor.RevisionKind.GENERAL -> {
                    if (rev.oldValue.isBlank()) continue
                    val newerDec = decisions.firstOrNull {
                        it.status == EdgeStatus.ACTIVE && textOverlaps(it.text, rev.newValue)
                    } ?: continue
                    for (idx in decisions.indices) {
                        val d = decisions[idx]
                        if (d.status == EdgeStatus.ACTIVE &&
                            d.id != newerDec.id &&
                            d.evidenceTimestampSec < rev.timestampSec &&
                            d.text.contains(rev.oldValue, ignoreCase = true)
                        ) {
                            decisions[idx] = d.copy(status = EdgeStatus.SUPERSEDED, supersededBy = newerDec.id)
                            verifierNotes.add("Verifier superseded revised decision '${d.id}'")
                        }
                    }
                }
            }
        }
    }

    private fun isDueDateGrounded(dueDate: String, combinedLowerText: String): Boolean {
        val normalized = dueDate.lowercase().trim()
            .removePrefix("by ")
            .removePrefix("on ")
            .removePrefix("before ")
            .removePrefix("till ")
            .removePrefix("until ")
            .trim()
        if (normalized.isEmpty()) return false
        return combinedLowerText.contains(normalized) ||
            combinedLowerText.replace(Regex("\\s+"), " ").contains(normalized.replace(Regex("\\s+"), " "))
    }

    private fun textOverlaps(a: String, b: String): Boolean {
        val tokensA = tokenize(a)
        val tokensB = tokenize(b)
        if (tokensA.isEmpty() || tokensB.isEmpty()) return false
        val normA = tokensA.joinToString(" ")
        val normB = tokensB.joinToString(" ")
        if (normA.contains(normB) || normB.contains(normA)) return true
        val intersect = tokensA.intersect(tokensB).size
        val minSize = minOf(tokensA.size, tokensB.size)
        return intersect.toDouble() / minSize.toDouble() >= 0.5
    }

    private fun resolveEvidence(
        query: String,
        existingId: String,
        utteranceById: Map<String, Utterance>,
        rawUtterances: List<Utterance>
    ): Utterance? {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return null
        fun score(turn: Utterance): Int {
            if (OfflineGuard.BLOCKED_PLACEHOLDER in turn.text) return 0
            val shared = tokens.intersect(tokenize(turn.text)).size
            return if (shared * 2 >= tokens.size) shared else 0
        }
        // A model-provided ID is just a hint. A different turn needs
        // independent lexical support too, including dates and amounts.
        val cited = utteranceById[existingId]
        if (cited != null && score(cited) > 0) return cited
        var best: Utterance? = null
        var high = 0
        for (turn in rawUtterances) {
            val overlap = score(turn)
            if (overlap > high) {
                best = turn
                high = overlap
            }
        }
        return best
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9\\p{L}\\p{M}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()

    companion object {
        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "will", "into", "about",
            "have", "has", "was", "were", "are", "been", "being", "our", "your", "their",
            "to", "of", "in", "on", "at", "by", "as", "is", "be", "or", "we", "it", "an"
        )
    }
}
