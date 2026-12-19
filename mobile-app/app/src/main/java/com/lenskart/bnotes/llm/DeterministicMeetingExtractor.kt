package com.lenskart.bnotes.llm

import com.lenskart.bnotes.guard.OfflineGuard
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.DecisionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance
import java.util.UUID

/**
 * Pure-Kotlin multilingual deterministic meeting extractor supporting
 * English, Hindi (Devanagari), and Hinglish (Roman Hindi-English code-switched).
 *
 * Guarantees:
 * - Dropped / cancelled / rejected ideas go to [MeetingNotes.droppedIdeas] (`EdgeStatus.DROPPED`)
 *   and NEVER into [MeetingNotes.decisions].
 * - Mid-meeting revisions mark older conflicting entries `EdgeStatus.SUPERSEDED` with `supersededBy`
 *   while keeping only the revised value `EdgeStatus.ACTIVE`.
 * - Ownerless items ALWAYS get [ActionItem.OPEN_OWNER] (`isOpen = true`).
 * - Dateless items ALWAYS get [ActionItem.NO_DATE].
 */
class DeterministicMeetingExtractor {

    enum class RevisionKind {
        DATE,
        OWNER,
        GENERAL
    }

    data class DetectedRevision(
        val kind: RevisionKind,
        val oldValue: String,
        val newValue: String,
        val utteranceId: String,
        val timestampSec: Double,
        val rawClause: String
    )

    fun extract(
        meetingId: String,
        title: String,
        utterances: List<Utterance>,
        durationSec: Double? = null
    ): MeetingNotes {
        val startMs = System.currentTimeMillis()
        val computedDuration = durationSec ?: utterances.maxOfOrNull { it.endSec } ?: 0.0

        val decisions = mutableListOf<DecisionItem>()
        val droppedIdeas = mutableListOf<DecisionItem>()
        val actionItems = mutableListOf<ActionItem>()
        val verifierNotes = mutableListOf<String>()

        for (utterance in utterances) {
            val clauses = splitClauses(utterance.text)
            for (rawClause in clauses) {
                val clause = rawClause.trim()
                if (clause.length < 3) continue
                // Skip clauses that were completely neutralized by OfflineGuard
                val withoutPlaceholders = clause.replace(OfflineGuard.BLOCKED_PLACEHOLDER, "").trim()
                if (withoutPlaceholders.replace(Regex("[^\\p{L}\\p{M}\\p{N}]"), "").isEmpty()) {
                    continue
                }

                // 1. Check mid-meeting revisions / judge changes FIRST
                val revision = detectRevisionInClause(clause, utterance.id, utterance.startSec)
                if (revision != null) {
                    applyRevision(revision, decisions, actionItems, verifierNotes)
                    continue
                }

                // 2. Check dropped / cancelled / rejected ideas BEFORE decisions or actions
                if (isDroppedClause(clause)) {
                    val text = cleanText(clause)
                    if (droppedIdeas.none { normalizeKey(it.text) == normalizeKey(text) }) {
                        droppedIdeas.add(
                            DecisionItem(
                                id = newId("drop"),
                                text = text,
                                evidenceUtteranceId = utterance.id,
                                evidenceTimestampSec = utterance.startSec,
                                status = EdgeStatus.DROPPED,
                                reason = "Marked dropped/cancelled in transcript",
                                confidence = utterance.confidence
                            )
                        )
                    }
                    continue
                }

                // 3. Check explicit decisions
                val matchedDecision = isDecisionClause(clause)

                // 4. Check action items (explicit owner, self-commitment, or ownerless open task)
                val extractedAction = extractActionItem(clause, utterance)

                if (extractedAction != null) {
                    val dupKey = "${normalizeKey(extractedAction.owner)}|${normalizeKey(extractedAction.task)}|${normalizeKey(extractedAction.dueDate)}"
                    val exists = actionItems.any {
                        "${normalizeKey(it.owner)}|${normalizeKey(it.task)}|${normalizeKey(it.dueDate)}" == dupKey
                    }
                    if (!exists) {
                        actionItems.add(extractedAction)
                    }
                }

                if (matchedDecision && (extractedAction == null || !isPureActionSentence(clause))) {
                    val text = cleanText(clause)
                    if (decisions.none { normalizeKey(it.text) == normalizeKey(text) }) {
                        decisions.add(
                            DecisionItem(
                                id = newId("dec"),
                                text = text,
                                evidenceUtteranceId = utterance.id,
                                evidenceTimestampSec = utterance.startSec,
                                status = EdgeStatus.ACTIVE,
                                confidence = utterance.confidence
                            )
                        )
                    }
                }
            }
        }

        val summary = buildSummary(title, utterances, decisions, droppedIdeas, actionItems)
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

        return MeetingNotes(
            meetingId = meetingId,
            title = title,
            durationSec = computedDuration,
            summary = summary,
            decisions = decisions,
            droppedIdeas = droppedIdeas,
            actionItems = actionItems,
            utterances = utterances,
            modelUsed = MODEL_NAME,
            processingTimeMs = elapsedMs,
            verifierNotes = verifierNotes
        )
    }

    /** Detects revision cues across all utterances for reuse by [com.lenskart.bnotes.verifier.NotesVerifier]. */
    fun detectRevisions(utterances: List<Utterance>): List<DetectedRevision> {
        val result = mutableListOf<DetectedRevision>()
        for (utterance in utterances) {
            for (clause in splitClauses(utterance.text)) {
                val rev = detectRevisionInClause(clause.trim(), utterance.id, utterance.startSec)
                if (rev != null) {
                    result.add(rev)
                }
            }
        }
        return result
    }

    /** Public helper shared with [com.lenskart.bnotes.verifier.NotesVerifier]. */
    fun isDroppedClause(text: String): Boolean {
        val lower = text.lowercase()
        return DROPPED_ENGLISH_REGEX.containsMatchIn(lower) ||
            DROPPED_HINGLISH_SUBSTRINGS.any { lower.contains(it) } ||
            DROPPED_HINDI_SUBSTRINGS.any { text.contains(it) }
    }

    /** Public helper to extract an explicit due date substring verbatim from text, or null if none. */
    fun extractDueDate(text: String): String? {
        for (regex in DUE_DATE_REGEXES) {
            val match = regex.find(text)
            if (match != null) {
                return cleanDueDate(match.groupValues[1].ifBlank { match.value })
            }
        }
        for (token in HINDI_DUE_DATE_TOKENS) {
            if (text.contains(token)) {
                return token
            }
        }
        return null
    }

    private fun detectRevisionInClause(
        clause: String,
        utteranceId: String,
        timestampSec: Double
    ): DetectedRevision? {
        // 1. Change owner / reassign
        CHANGE_OWNER_REGEX.find(clause)?.let { match ->
            val oldOwner = match.groupValues.getOrNull(1).orEmpty().trim()
            val newOwner = cleanEndpoint(match.groupValues[2])
            if (newOwner.isNotBlank()) {
                return DetectedRevision(RevisionKind.OWNER, oldOwner, newOwner, utteranceId, timestampSec, clause)
            }
        }
        REASSIGN_OWNER_REGEX.find(clause)?.let { match ->
            val newOwner = cleanEndpoint(match.groupValues[1])
            if (newOwner.isNotBlank()) {
                return DetectedRevision(RevisionKind.OWNER, "", newOwner, utteranceId, timestampSec, clause)
            }
        }

        // 2. "not X, make it Y"
        NOT_OLD_MAKE_NEW_REGEX.find(clause)?.let { match ->
            val oldVal = cleanEndpoint(match.groupValues[1])
            val newVal = cleanEndpoint(match.groupValues[2])
            if (oldVal.isNotBlank() && newVal.isNotBlank()) {
                val kind = if (looksLikeDate(newVal) || looksLikeDate(oldVal)) RevisionKind.DATE else RevisionKind.GENERAL
                return DetectedRevision(kind, oldVal, newVal, utteranceId, timestampSec, clause)
            }
        }

        // 3. Hinglish: "nahi <old> nahi <new>"
        HINGLISH_NAHI_REVISION_REGEX.find(clause)?.let { match ->
            val oldVal = cleanEndpoint(match.groupValues[1])
            val newVal = cleanEndpoint(match.groupValues[2])
            if (oldVal.isNotBlank() && newVal.isNotBlank()) {
                val kind = if (looksLikeDate(newVal) || looksLikeDate(oldVal)) RevisionKind.DATE else RevisionKind.GENERAL
                return DetectedRevision(kind, oldVal, newVal, utteranceId, timestampSec, clause)
            }
        }

        // 4. Hinglish / Hindi: "<old> ke bajay <new>" / "<old> ki jagah <new>"
        HINGLISH_KE_BAJAY_REGEX.find(clause)?.let { match ->
            val oldVal = cleanEndpoint(match.groupValues[1])
            val newVal = cleanEndpoint(match.groupValues[2])
            if (oldVal.isNotBlank() && newVal.isNotBlank()) {
                val kind = if (looksLikeDate(newVal) || looksLikeDate(oldVal)) RevisionKind.DATE else RevisionKind.GENERAL
                return DetectedRevision(kind, oldVal, newVal, utteranceId, timestampSec, clause)
            }
        }
        HINDI_KE_BAJAY_REGEX.find(clause)?.let { match ->
            val oldVal = cleanEndpoint(match.groupValues[1])
            val newVal = cleanEndpoint(match.groupValues[2])
            if (oldVal.isNotBlank() && newVal.isNotBlank()) {
                val kind = if (looksLikeDate(newVal) || looksLikeDate(oldVal)) RevisionKind.DATE else RevisionKind.GENERAL
                return DetectedRevision(kind, oldVal, newVal, utteranceId, timestampSec, clause)
            }
        }

        // 5. "change/move/push deadline/date/it to <new>"
        CHANGE_DATE_REGEX.find(clause)?.let { match ->
            val oldVal = match.groupValues[2].trim()
            val newVal = cleanEndpoint(match.groupValues[3])
            if (newVal.isNotBlank()) {
                val kind = if (looksLikeDate(newVal) || match.groupValues[1].lowercase() in setOf("deadline", "date")) {
                    RevisionKind.DATE
                } else {
                    RevisionKind.GENERAL
                }
                return DetectedRevision(kind, oldVal, newVal, utteranceId, timestampSec, clause)
            }
        }

        // 6. "actually make it <new>" / "actually let's use <new>"
        ACTUALLY_MAKE_IT_REGEX.find(clause)?.let { match ->
            val newVal = cleanEndpoint(match.groupValues[1])
            if (newVal.isNotBlank()) {
                val kind = if (looksLikeDate(newVal)) RevisionKind.DATE else RevisionKind.GENERAL
                return DetectedRevision(kind, "", newVal, utteranceId, timestampSec, clause)
            }
        }

        return null
    }

    private fun applyRevision(
        rev: DetectedRevision,
        decisions: MutableList<DecisionItem>,
        actionItems: MutableList<ActionItem>,
        verifierNotes: MutableList<String>
    ) {
        when (rev.kind) {
            RevisionKind.OWNER -> {
                val oldIdx = findTargetActionIndexForOwner(actionItems, rev.oldValue)
                if (oldIdx >= 0) {
                    val oldAction = actionItems[oldIdx]
                    val newAction = ActionItem(
                        id = newId("act"),
                        task = oldAction.task.replaceFirst(oldAction.owner, rev.newValue, ignoreCase = true),
                        owner = rev.newValue,
                        dueDate = oldAction.dueDate,
                        isOpen = false,
                        evidenceUtteranceId = rev.utteranceId,
                        evidenceTimestampSec = rev.timestampSec,
                        status = EdgeStatus.ACTIVE,
                        confidence = 0.9f
                    )
                    actionItems[oldIdx] = oldAction.copy(
                        status = EdgeStatus.SUPERSEDED,
                        supersededBy = newAction.id
                    )
                    actionItems.add(newAction)
                    verifierNotes.add("Revised owner from '${oldAction.owner}' to '${rev.newValue}' (superseded ${oldAction.id})")
                } else {
                    actionItems.add(
                        ActionItem(
                            id = newId("act"),
                            task = cleanText(rev.rawClause),
                            owner = rev.newValue,
                            dueDate = ActionItem.NO_DATE,
                            isOpen = false,
                            evidenceUtteranceId = rev.utteranceId,
                            evidenceTimestampSec = rev.timestampSec,
                            status = EdgeStatus.ACTIVE,
                            confidence = 0.8f
                        )
                    )
                }
            }

            RevisionKind.DATE -> {
                val normalizedDate = extractDueDate(rev.newValue) ?: rev.newValue
                val oldActionIdx = findTargetActionIndexForDate(actionItems, rev.oldValue)
                val oldDecIdx = findTargetDecisionIndex(decisions, rev.oldValue, requireDate = true)

                if (oldActionIdx >= 0 && (oldDecIdx < 0 || actionItems[oldActionIdx].evidenceTimestampSec >= decisions[oldDecIdx].evidenceTimestampSec)) {
                    val oldAction = actionItems[oldActionIdx]
                    val newAction = ActionItem(
                        id = newId("act"),
                        task = if (oldAction.dueDate == ActionItem.NO_DATE) oldAction.task else
                            oldAction.task.replace(oldAction.dueDate, normalizedDate, ignoreCase = true),
                        owner = oldAction.owner,
                        dueDate = normalizedDate,
                        isOpen = oldAction.isOpen,
                        evidenceUtteranceId = rev.utteranceId,
                        evidenceTimestampSec = rev.timestampSec,
                        status = EdgeStatus.ACTIVE,
                        confidence = 0.9f
                    )
                    actionItems[oldActionIdx] = oldAction.copy(
                        status = EdgeStatus.SUPERSEDED,
                        supersededBy = newAction.id
                    )
                    actionItems.add(newAction)
                    verifierNotes.add("Revised due date from '${oldAction.dueDate}' to '$normalizedDate' (superseded ${oldAction.id})")
                } else if (oldDecIdx >= 0) {
                    val oldDec = decisions[oldDecIdx]
                    val oldDateInDec = rev.oldValue.takeIf { it.isNotBlank() } ?: extractDueDate(oldDec.text)
                    val updatedText = if (!oldDateInDec.isNullOrBlank() && oldDec.text.contains(oldDateInDec, ignoreCase = true)) {
                        oldDec.text.replace(Regex(Regex.escape(oldDateInDec), RegexOption.IGNORE_CASE), normalizedDate)
                    } else {
                        "${oldDec.text} (revised to $normalizedDate)"
                    }
                    val newDec = DecisionItem(
                        id = newId("dec"),
                        text = cleanText(updatedText),
                        evidenceUtteranceId = rev.utteranceId,
                        evidenceTimestampSec = rev.timestampSec,
                        status = EdgeStatus.ACTIVE,
                        reason = "Revised from '${oldDec.text}'",
                        confidence = 0.9f
                    )
                    decisions[oldDecIdx] = oldDec.copy(
                        status = EdgeStatus.SUPERSEDED,
                        supersededBy = newDec.id
                    )
                    decisions.add(newDec)
                    verifierNotes.add("Revised decision date to '$normalizedDate' (superseded ${oldDec.id})")
                } else {
                    decisions.add(
                        DecisionItem(
                            id = newId("dec"),
                            text = cleanText("Revised target to $normalizedDate"),
                            evidenceUtteranceId = rev.utteranceId,
                            evidenceTimestampSec = rev.timestampSec,
                            status = EdgeStatus.ACTIVE,
                            reason = "Mid-meeting revision",
                            confidence = 0.85f
                        )
                    )
                }
            }

            RevisionKind.GENERAL -> {
                val oldDecIdx = findTargetDecisionIndex(decisions, rev.oldValue, requireDate = false)
                val newDec = DecisionItem(
                    id = newId("dec"),
                    text = cleanText(rev.newValue),
                    evidenceUtteranceId = rev.utteranceId,
                    evidenceTimestampSec = rev.timestampSec,
                    status = EdgeStatus.ACTIVE,
                    reason = if (rev.oldValue.isNotBlank()) "Revised from '${rev.oldValue}'" else "Mid-meeting revision",
                    confidence = 0.88f
                )
                if (oldDecIdx >= 0) {
                    val oldDec = decisions[oldDecIdx]
                    decisions[oldDecIdx] = oldDec.copy(
                        status = EdgeStatus.SUPERSEDED,
                        supersededBy = newDec.id
                    )
                    verifierNotes.add("Revised decision '${oldDec.text}' -> '${newDec.text}'")
                }
                decisions.add(newDec)
            }
        }
    }

    private fun findTargetActionIndexForOwner(actions: List<ActionItem>, oldOwner: String): Int {
        if (oldOwner.isNotBlank()) {
            val match = actions.indexOfLast {
                it.status == EdgeStatus.ACTIVE && it.owner.contains(oldOwner, ignoreCase = true)
            }
            if (match >= 0) return match
        }
        return actions.indexOfLast { it.status == EdgeStatus.ACTIVE }
    }

    private fun findTargetActionIndexForDate(actions: List<ActionItem>, oldValue: String): Int {
        if (oldValue.isNotBlank()) {
            val match = actions.indexOfLast {
                it.status == EdgeStatus.ACTIVE &&
                    (it.dueDate.contains(oldValue, ignoreCase = true) || it.task.contains(oldValue, ignoreCase = true))
            }
            if (match >= 0) return match
        }
        return actions.indexOfLast { it.status == EdgeStatus.ACTIVE && it.dueDate != ActionItem.NO_DATE }
    }

    private fun findTargetDecisionIndex(
        decisions: List<DecisionItem>,
        oldValue: String,
        requireDate: Boolean
    ): Int {
        if (oldValue.isNotBlank()) {
            val exact = decisions.indexOfLast {
                it.status == EdgeStatus.ACTIVE && it.text.contains(oldValue, ignoreCase = true)
            }
            if (exact >= 0) return exact
            // Token overlap fallback for phrases like "email updates" vs "Email"
            val oldTokens = oldValue.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
            if (oldTokens.isNotEmpty()) {
                val fuzzy = decisions.indexOfLast { dec ->
                    dec.status == EdgeStatus.ACTIVE && oldTokens.any { dec.text.lowercase().contains(it) }
                }
                if (fuzzy >= 0) return fuzzy
            }
        }
        return if (requireDate) {
            decisions.indexOfLast { it.status == EdgeStatus.ACTIVE && extractDueDate(it.text) != null }
                .takeIf { it >= 0 }
                ?: decisions.indexOfLast { it.status == EdgeStatus.ACTIVE }
        } else {
            decisions.indexOfLast { it.status == EdgeStatus.ACTIVE }
        }
    }

    private fun isDecisionClause(clause: String): Boolean {
        val lower = clause.lowercase()
        return DECISION_ENGLISH_REGEX.containsMatchIn(lower) ||
            DECISION_HINGLISH_SUBSTRINGS.any { lower.contains(it) } ||
            DECISION_HINDI_SUBSTRINGS.any { clause.contains(it) }
    }

    private fun isPureActionSentence(clause: String): Boolean =
        AT_MENTION_REGEX.containsMatchIn(clause) ||
            ENGLISH_OWNER_ACTION_REGEX.containsMatchIn(clause) ||
            OWNERLESS_ACTION_REGEX.containsMatchIn(clause.lowercase())

    internal fun extractActionItem(clause: String, utterance: Utterance): ActionItem? {
        if (clause.trimEnd().endsWith('?') || NEGATED_COMMITMENT.containsMatchIn(clause)) return null
        val dueDate = extractDueDate(clause) ?: ActionItem.NO_DATE
        val lower = clause.lowercase()

        // A. Explicit ownerless / unassigned patterns first so we NEVER mistake "Someone" for a person
        if (OWNERLESS_ACTION_REGEX.containsMatchIn(lower) ||
            OWNERLESS_HINGLISH_SUBSTRINGS.any { lower.contains(it) } ||
            OWNERLESS_HINDI_SUBSTRINGS.any { clause.contains(it) }
        ) {
            return ActionItem(
                id = newId("act"),
                task = cleanText(clause),
                owner = ActionItem.OPEN_OWNER,
                dueDate = dueDate,
                isOpen = true,
                evidenceUtteranceId = utterance.id,
                evidenceTimestampSec = utterance.startSec,
                status = EdgeStatus.ACTIVE,
                confidence = utterance.confidence
            )
        }

        // B. @Mention owner (e.g. "@Rahul please share...")
        AT_MENTION_REGEX.find(clause)?.let { match ->
            val owner = match.groupValues[1]
            if (isValidOwnerName(owner)) {
                return buildAction(clause, owner, dueDate, utterance)
            }
        }

        // C. Self-commitment in English, Hinglish, or Hindi -> maps to utterance.speakerLabel
        val isSelfCommit = SELF_COMMIT_ENGLISH_REGEX.containsMatchIn(clause.replace('’', '\'')) ||
            ((HINGLISH_SELF_PRONOUN_REGEX.containsMatchIn(lower) || clause.contains("मैं")) &&
                (HINGLISH_SELF_VERB_REGEX.containsMatchIn(lower) || HINDI_SELF_VERBS.any { clause.contains(it) }))
        if (isSelfCommit) {
            val speaker = utterance.speakerLabel.trim()
            val owner = if (speaker.isNotBlank() && !speaker.equals("Unknown", ignoreCase = true)) {
                speaker
            } else {
                ActionItem.OPEN_OWNER
            }
            return buildAction(clause, owner, dueDate, utterance)
        }

        // D. Named English action ("Priya will...", "Arjun to...", "Neha needs to...")
        ENGLISH_OWNER_ACTION_REGEX.find(clause)?.let { match ->
            val candidate = match.groupValues[1]
            if (isValidOwnerName(candidate)) {
                return buildAction(clause, candidate, dueDate, utterance)
            }
        }

        // E. Hinglish named owner ("Rohan kal tak ... karega", "Meera Monday ko ... bhejegi")
        HINGLISH_NE_ACTION_REGEX.find(clause)?.let { match ->
            val candidate = match.groupValues[1]
            if (isValidOwnerName(candidate)) {
                return buildAction(clause, candidate, dueDate, utterance)
            }
        }
        HINGLISH_NAMED_VERB_REGEX.find(clause)?.let { match ->
            val candidate = match.groupValues[1]
            if (isValidOwnerName(candidate)) {
                return buildAction(clause, candidate, dueDate, utterance)
            }
        }

        // F. Hindi (Devanagari) named owner ("प्रिया शुक्रवार तक रिपोर्ट भेजेगी")
        HINDI_NAMED_ACTION_REGEX.find(clause)?.let { match ->
            val candidate = match.groupValues[1].trim()
            if (candidate.length >= 2 && candidate !in HINDI_NON_OWNER_WORDS) {
                return buildAction(clause, candidate, dueDate, utterance)
            }
        }

        return null
    }

    private fun buildAction(
        clause: String,
        owner: String,
        dueDate: String,
        utterance: Utterance
    ): ActionItem = ActionItem(
        id = newId("act"),
        task = cleanText(clause),
        owner = owner,
        dueDate = dueDate,
        isOpen = owner == ActionItem.OPEN_OWNER,
        evidenceUtteranceId = utterance.id,
        evidenceTimestampSec = utterance.startSec,
        status = EdgeStatus.ACTIVE,
        confidence = utterance.confidence
    )

    private fun buildSummary(
        title: String,
        utterances: List<Utterance>,
        decisions: List<DecisionItem>,
        droppedIdeas: List<DecisionItem>,
        actionItems: List<ActionItem>
    ): String {
        if (utterances.isEmpty()) {
            return "No spoken content was captured for $title."
        }
        val activeDecisions = decisions.filter { it.status == EdgeStatus.ACTIVE }
        val activeActions = actionItems.filter { it.status == EdgeStatus.ACTIVE }
        // Keep the local preview grounded in the transcript even for a conversation
        // with no formal decisions. Skip old task text when a correction superseded it.
        val highlights = mutableListOf<String>()
        fun addPoint(raw: String) {
            val point = cleanText(raw)
            if (point.isBlank() || OfflineGuard.BLOCKED_PLACEHOLDER in point ||
                "[REDACTED" in point || point.none { it.isLetter() }) return
            if (highlights.any { normalizeKey(it) == normalizeKey(point) }) return
            highlights += when {
                point.length > 240 -> point.take(240).substringBeforeLast(' ').trimEnd() + "…"
                point.last() in ".!?।" -> point
                else -> "$point."
            }
        }
        for (decision in activeDecisions.take(2)) addPoint(decision.text)
        for (action in activeActions.take(2)) {
            val revised = actionItems.any { it.supersededBy == action.id }
            if (revised) {
                utterances.firstOrNull { it.id == action.evidenceUtteranceId }?.let { addPoint(it.text) }
            } else {
                addPoint(action.task)
            }
        }
        if (highlights.isEmpty() && droppedIdeas.isNotEmpty()) {
            addPoint(droppedIdeas.last().text)
        }
        if (highlights.isEmpty()) {
            val clauses = utterances.asSequence().flatMap { splitClauses(it.text).asSequence() }
                .filter { it.any(Char::isWhitespace) && !it.contains(OfflineGuard.BLOCKED_PLACEHOLDER) }
                .distinctBy { normalizeKey(it) }
                .toList()
            // Prefer informative clauses, then put them back in the order spoken.
            clauses.withIndex().sortedByDescending { it.value.length.coerceAtMost(200) }
                .take(2).sortedBy { it.index }.forEach { addPoint(it.value) }
        }
        return highlights.joinToString(" ").ifBlank { "No clear points were captured. Review the transcript below." }
    }

    internal fun splitClauses(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        return text
            .split(Regex("(?<=[.!?।;])\\s+|\\s+(?=(?i:actually,?\\s+make\\s+(?:it|that)\\b)|समवन शुड |कोई |[Ss]omeone should )"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun cleanText(text: String): String =
        text.trim().replace(Regex("\\s{2,}"), " ").trimEnd(';', ',')

    private fun cleanEndpoint(raw: String): String =
        raw.trim().trimEnd('.', '!', '?', '।', ',', ';').trim()

    private fun cleanDueDate(raw: String): String =
        raw.trim()
            .removePrefix("by ")
            .removePrefix("By ")
            .removePrefix("on ")
            .removePrefix("On ")
            .removePrefix("before ")
            .removePrefix("Before ")
            .removePrefix("till ")
            .removePrefix("Till ")
            .removePrefix("until ")
            .removePrefix("Until ")
            .trim()
            .trimEnd('.', ',', ';', '।')

    private fun looksLikeDate(text: String): Boolean = extractDueDate(text) != null

    private fun isValidOwnerName(candidate: String): Boolean {
        if (candidate.length < 2) return false
        return candidate.lowercase() !in NON_OWNER_WORDS
    }

    private fun normalizeKey(value: String): String =
        value.lowercase().trim().replace(Regex("[^a-z0-9\\p{L}\\p{M}]+"), " ").trim()

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID().toString().take(8)}"

    companion object {
        const val MODEL_NAME = "deterministic-offline-extractor"

        private val NEGATED_COMMITMENT = Regex(
            """(?i)\b(?:will\s+not|won['’]?t|cannot|can['’]?t|should\s+not|must\s+not|no\s+need\s+to|nahi[n]?\s+(?:kar|bhej)\p{L}*)\b|नहीं\s+(?:कर|भेज)"""
        )

        private val NON_OWNER_WORDS = setOf(
            "we", "they", "someone", "somebody", "anyone", "anybody", "everyone", "everybody",
            "team", "i", "it", "this", "that", "there", "here", "let", "lets", "please",
            "maybe", "actually", "also", "then", "now", "okay", "ok", "sure", "yes", "no",
            "so", "but", "and", "or", "if", "when", "after", "before", "next", "last",
            "decided", "agreed", "planned", "approved", "confirmed", "finalized", "finalised",
            "first", "second", "today", "tomorrow", "yesterday", "monday", "tuesday",
            "wednesday", "thursday", "friday", "saturday", "sunday", "jan", "feb", "mar",
            "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec", "koi", "hum",
            "hume", "humein", "main", "mai", "mein", "drop", "scrap", "cancel", "skip",
            "email", "slack", "cloud", "demo", "pricing", "dark", "offline", "bluetooth",
            "voice", "auto", "ios", "android", "system", "ignore", "mark", "delete"
        )

        private val HINDI_NON_OWNER_WORDS = setOf(
            "हम", "हमें", "कोई", "किसी", "मैं", "मैंने", "यह", "वह", "इस", "उस", "टीम", "सभी",
            "ऑफ़लाइन", "ऑफलाइन", "क्लाउड", "ऑटो", "अब", "कल", "आज", "परसों", "कृपया", "तो", "लेकिन"
        )

        private val DROPPED_ENGLISH_REGEX = Regex(
            "\\b(?:drop|dropped|scrap|scrapped|cancel|cancelled|canceled|skip|skipped|shelve|shelved|" +
                "park|parked|let'?s\\s+not|we\\s+won'?t|decided\\s+against|no\\s+longer|rule\\s+out|" +
                "ruled\\s+out|don'?t\\s+do|not\\s+doing|abort|aborted)\\b"
        )

        private val DROPPED_HINGLISH_SUBSTRINGS = listOf(
            "chhodo", "chodo", "rehne do", "rahne do", "mat karo", "cancel karo",
            "drop karo", "skip karo", "nahi karenge", "nahin karenge", "nahi chahiye",
            "nahin chahiye", "band karo", "hata do", "nahi karna"
        )

        private val DROPPED_HINDI_SUBSTRINGS = listOf(
            "रद्द", "छोड़ दो", "छोड़ देते", "नहीं करेंगे", "नहीं चाहिए",
            "रहने दो", "मत करो", "हटा दो", "बंद करो"
        )

        private val DECISION_ENGLISH_REGEX = Regex(
            "\\b(?:decided|agreed|confirmed|finalized|finalised|approved|let'?s\\s+go\\s+with|" +
                "we\\s+will\\s+use|we'?ll\\s+use|we\\s+chose|settled\\s+on|locked\\s+in|" +
                "going\\s+forward\\s+with|decision\\s+is|consensus\\s+is)\\b"
        )

        private val DECISION_HINGLISH_SUBSTRINGS = listOf(
            "final hai", "decide hua", "fix kiya", "confirm hai", "pakka hai",
            "lock kiya", "use karenge", "use karte hain"
        )

        private val DECISION_HINDI_SUBSTRINGS = listOf(
            "तय हुआ", "पक्का है", "फ़ैसला", "फैसला", "स्वीकृत", "कन्फर्म है", "फाइनल है"
        )

        private val CHANGE_OWNER_REGEX = Regex(
            "(?i)\\bchange\\s+owner(?:\\s+of\\s+[^,]+?)?(?:\\s+from\\s+([A-Za-z][A-Za-z0-9_-]*))?\\s+to\\s+(@?[A-Za-z][A-Za-z0-9_-]*)"
        )
        private val REASSIGN_OWNER_REGEX = Regex(
            "(?i)\\b(?:reassign\\s+(?:it|this|that|the\\s+task)\\s+to|hand\\s+(?:it|this|that)\\s+over\\s+to)\\s+(@?[A-Za-z][A-Za-z0-9_-]*)"
        )
        private val NOT_OLD_MAKE_NEW_REGEX = Regex(
            "(?i)\\bnot\\s+([^,;]+?)\\s*,\\s*(?:make\\s+it|use|let'?s\\s+do|go\\s+with|switch\\s+to|change\\s+to|shift\\s+to)\\s+([^.!?।;]+)"
        )
        private val HINGLISH_NAHI_REVISION_REGEX = Regex(
            "(?i)\\b(?:nahi|nahin)\\s+([^,;]+?)\\s+(?:nahi|nahin)\\s+([^.!?।;]+)"
        )
        private val HINGLISH_KE_BAJAY_REGEX = Regex(
            "(?i)^(.+?)\\s+(?:ke\\s+bajay|ki\\s+jagah)\\s+([^.!?।;]+)"
        )
        private val HINDI_KE_BAJAY_REGEX = Regex(
            "^(.+?)\\s+(?:के\\s+बजाय|की\\s+जगह)\\s+([^.!?।;]+)"
        )
        private val CHANGE_DATE_REGEX = Regex(
            "(?i)\\b(?:change|move|push|shift|update)\\s+(?:the\\s+)?(deadline|date|meeting|launch|release|demo|it|that|this)(?:\\s+from\\s+([^\\s,]+(?:\\s+[A-Za-z0-9]+)?))?\\s+to\\s+([^.!?।;]+)"
        )
        private val ACTUALLY_MAKE_IT_REGEX = Regex(
            "(?i)\\bactually,?\\s+(?:let'?s\\s+)?(?:make\\s+(?:it|that)|move\\s+it\\s+to|do|use)\\s+([^.!?।;]+)"
        )

        private val OWNERLESS_ACTION_REGEX = Regex(
            "\\b(?:someone\\s+should|somebody\\s+should|someone\\s+needs\\s+to|somebody\\s+needs\\s+to|" +
                "we\\s+need\\s+to|we\\s+should|need\\s+to\\s+verify|need\\s+to\\s+check|needs\\s+to\\s+be|" +
                "todo:|action\\s+item:|anyone\\s+can|team\\s+should|team\\s+needs\\s+to|don'?t\\s+forget\\s+to|" +
                "remember\\s+to)\\b"
        )
        private val OWNERLESS_HINGLISH_SUBSTRINGS = listOf(
            "koi ", "kisi ko ", "koi bhi ", "humein ", "hume ", "humko ", "check karna padega", "verify karna hai"
        )
        private val OWNERLESS_HINDI_SUBSTRINGS = listOf(
            "कोई ", "हमें ", "किसी को ", "समवन शुड ", "किसी ने भी "
        )

        private val AT_MENTION_REGEX = Regex("@([A-Za-z][A-Za-z0-9_-]{1,})")

        private val SELF_COMMIT_ENGLISH_REGEX = Regex(
            "(?i)\\b(?:I\\s+will|I'll|I\\s+can|I\\s+am\\s+going\\s+to|I'm\\s+going\\s+to|I\\s+need\\s+to|I\\s+should)\\b"
        )
        private val HINGLISH_SELF_PRONOUN_REGEX = Regex("\\b(?:main|mai|mein)\\b")
        private val HINGLISH_SELF_VERB_REGEX = Regex(
            "\\b(?:karunga|karungi|bhejunga|bhejungi|banayunga|banaunga|banaungi|dekhunga|dekhungi|" +
                "dunga|dungi|likhunga|kar\\s+dunga|kar\\s+dungi|bhej\\s+dunga|bhej\\s+dungi)\\b"
        )
        private val HINDI_SELF_VERBS = listOf(
            "करूँगा", "करूंगा", "करूँगी", "करूंगी", "भेजूँगा", "भेजूंगा",
            "भेजूँगी", "भेजूंगी", "बनाऊँगा", "बनाऊंगा", "बनाऊँगी", "देखूँगा", "देखूँगी", "दूँगा", "दूँगी", "दूंगा", "दूंगी"
        )

        private val ENGLISH_OWNER_ACTION_REGEX = Regex(
            "\\b([A-Z][a-z]{1,20})\\s+(?:will|to|should|needs\\s+to|must|is\\s+going\\s+to|can|shall)\\s+\\w+"
        )
        private val HINGLISH_NE_ACTION_REGEX = Regex(
            "\\b([A-Z][a-z]{1,20})\\s+(?:ne|ko)\\s+.+\\s+(?:karna|bhejna|banana|dekhna|share\\s+karna|fix\\s+karna|update\\s+karna|check\\s+karna)\\s+hai\\b",
            RegexOption.IGNORE_CASE
        )
        private val HINGLISH_NAMED_VERB_REGEX = Regex(
            "\\b([A-Z][a-z]{1,20})\\s+.+\\b(?:karega|karegi|karenge|bhejega|bhejegi|banayega|banayegi|" +
                "dekhega|dekhegi|dega|degi|lega|legi|likhega|likhegi)\\b"
        )
        private val HINDI_NAMED_ACTION_REGEX = Regex(
            "^([^\\s,।.!?]+)\\s+.+(?:करेगा|करेगी|भेजेगा|भेजेगी|बनाएगा|बनाएगी|देखेगा|देखेगी|करना\\s+है|भेजना\\s+है|पूरा\\s+करेगा|पूरा\\s+करेगी)"
        )

        private val DUE_DATE_REGEXES = listOf(
            Regex("(?i)\\b((?:kal|parso|aaj)\\s+tak)\\b"),
            Regex("(?i)\\b(\\d{1,2}(?:st|nd|rd|th)?\\s+(?:jan|january|feb|february|mar|march|apr|april|may|jun|june|jul|july|aug|august|sep|sept|september|oct|october|nov|november|dec|december))\\b"),
            Regex("(?i)\\b((?:jan|january|feb|february|mar|march|apr|april|may|jun|june|jul|july|aug|august|sep|sept|september|oct|october|nov|november|dec|december)\\s+\\d{1,2}(?:st|nd|rd|th)?)\\b"),
            Regex("(?i)\\b(\\d{4}-\\d{2}-\\d{2})\\b"),
            Regex("(?i)\\b(\\d{1,2}/\\d{1,2}(?:/\\d{2,4})?)\\b"),
            Regex("(?i)\\b(?:by|on|before|till|until|to)\\s+(\\d{1,2}(?:st|nd|rd|th))\\b"),
            Regex("(?i)\\b((?:this\\s+)?(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)(?:\\s+(?:ko|tak|morning|afternoon|evening|eod))?)\\b"),
            Regex("(?i)\\b(day\\s+after\\s+tomorrow|end\\s+of\\s+day|end\\s+of\\s+week|next\\s+week|next\\s+month|this\\s+week|tomorrow|today|eod|eow|kal|parso|aaj)\\b")
        )

        private val HINDI_DUE_DATE_TOKENS = listOf(
            "सोमवार तक", "मंगलवार तक", "बुधवार तक", "गुरुवार तक", "शुक्रवार तक", "शनिवार तक", "रविवार तक",
            "सोमवार को", "मंगलवार को", "बुधवार को", "गुरुवार को", "शुक्रवार को", "शनिवार को", "रविवार को",
            "सोमवार", "मंगलवार", "बुधवार", "गुरुवार", "शुक्रवार", "शनिवार", "रविवार",
            "कल तक", "परसों तक", "आज तक", "अगले हफ्ते", "अगले सप्ताह", "कल", "परसों", "आज"
        )
    }
}
