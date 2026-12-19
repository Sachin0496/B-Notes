package com.lenskart.bnotes.quality

import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.GuardStatus
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance
import java.text.Normalizer
import java.util.Locale

/** Blank fields are unscored. A single dash explicitly means that nothing was expected. */
internal data class Reference(
    val transcript: String = "",
    val decisions: String = "",
    val tasks: String = "",
    val timeline: String = "",
    val mustBlock: Boolean = false
)

internal data class Counts(val correct: Int, val total: Int)
internal data class WordErrors(val errors: Int, val total: Int)
internal data class SpeakerErrors(val errors: Double, val total: Double)
internal data class Matches(val matched: Int, val predicted: Int, val expected: Int) {
    val f1: Double? get() = if (predicted + expected == 0) null else 2.0 * matched / (predicted + expected)
    val exact: Boolean get() = matched == predicted && matched == expected
}

internal data class Measurements(
    val words: WordErrors?,
    val diarization: SpeakerErrors?,
    val decisions: Matches?,
    val tasks: Matches?,
    val owners: Counts?,
    val dates: Counts?,
    val blocked: Boolean?
) {
    val hasLabels: Boolean get() = words != null || diarization != null || decisions != null ||
        tasks != null || blocked != null
    val exact: Boolean get() = hasLabels && decisions?.exact != false && tasks?.exact != false && blocked != false &&
        owners?.let { it.correct == it.total } != false && dates?.let { it.correct == it.total } != false &&
        words?.errors.let { it == null || it == 0 } && diarization?.errors.let { it == null || it < 1e-8 }
}

private val word = Regex("[\\p{L}\\p{M}\\p{N}]+")
private fun tokens(text: String) = word.findAll(Normalizer.normalize(text, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT)).map { it.value }.toList()
private fun normalized(text: String) = tokens(text).joinToString(" ")
private fun String.rows() = lineSequence().map(String::trim).filter(String::isNotEmpty).toList()

/** Token-level Levenshtein distance. Keep one row even when scoring an hour-long recording. */
private fun wordErrors(reference: String, hypothesis: String): WordErrors {
    val a = tokens(reference)
    val b = tokens(hypothesis)
    require(a.isNotEmpty()) { "Enter words in the reference transcript." }
    val row = IntArray(b.size + 1) { it }
    for (i in a.indices) {
        var diagonal = i
        row[0] = i + 1
        for (j in b.indices) {
            val up = row[j + 1]
            row[j + 1] = if (a[i] == b[j]) diagonal else 1 + minOf(diagonal, up, row[j])
            diagonal = up
        }
    }
    return WordErrors(row.last(), a.size)
}

private data class Item(val phrase: String, val owner: String = "", val date: String = "")
private fun expected(text: String, tasks: Boolean): List<Item>? {
    if (text.isBlank()) return null
    if (text.trim() == "-") return emptyList()
    return text.rows().mapIndexed { i, line ->
        val parts = line.split('|').map(String::trim)
        require(parts.size <= (if (tasks) 3 else 1) && normalized(parts.first()).isNotEmpty() &&
            parts.drop(1).all { it.isEmpty() || it == "-" || normalized(it).isNotEmpty() }) {
            "Check ${if (tasks) "task" else "decision"} line ${i + 1}. Use a phrase per line and | between task fields."
        }
        Item(normalized(parts.first()), parts.getOrNull(1).orEmpty(), parts.getOrNull(2).orEmpty())
    }
}

private fun fieldMatches(value: String, actual: String, absent: String) = when (value) {
    "" -> false
    "-" -> actual.isBlank() || actual.equals(absent, true)
    else -> normalized(value) == normalized(actual)
}

private data class Comparison(val matches: Matches, val owners: Counts?, val dates: Counts?)

/** One prediction can satisfy at most one label. First maximize matched phrases, then correct fields. */
private fun compare(expected: List<Item>, actual: List<Item>): Comparison {
    val n = expected.size
    val m = actual.size
    fun owner(i: Int, j: Int) = fieldMatches(expected[i].owner, actual[j].owner, ActionItem.OPEN_OWNER)
    fun date(i: Int, j: Int) = fieldMatches(expected[i].date, actual[j].date, ActionItem.NO_DATE)
    val weights = Array(n) { i ->
        DoubleArray(m) { j ->
            if (" ${expected[i].phrase} " !in " ${actual[j].phrase} ") 0.0
            else 2.0 * n + 1 + (if (owner(i, j)) 1 else 0) + (if (date(i, j)) 1 else 0)
        }
    }
    val pairs = assignment(weights)
    val matched = expected.indices.filter { pairs[it] >= 0 }
    fun count(field: (Item) -> String, matches: (Int, Int) -> Boolean): Counts? {
        val total = expected.count { field(it).isNotBlank() }
        if (total == 0) return null
        return Counts(matched.count { matches(it, pairs[it]) }, total)
    }
    return Comparison(Matches(matched.size, m, n), count(Item::owner, ::owner), count(Item::date, ::date))
}

internal fun evaluate(notes: MeetingNotes, reference: Reference): Measurements {
    require(reference.mustBlock || listOf(reference.transcript, reference.timeline, reference.tasks,
        reference.decisions).any { it.isNotBlank() }) { "Enter at least one reference to score." }
    val decisions = expected(reference.decisions, false)?.let { labels ->
        compare(labels, notes.decisions.filter { it.status == EdgeStatus.ACTIVE }.map { Item(normalized(it.text)) })
    }
    val actions = expected(reference.tasks, true)?.let { labels ->
        compare(labels, notes.actionItems.filter { it.status == EdgeStatus.ACTIVE }
            .map { Item(normalized(it.task), it.owner, it.dueDate) })
    }
    val transcript = reference.transcript.takeIf { it.isNotBlank() }?.let {
        wordErrors(it, notes.utterances.joinToString(" ") { turn -> turn.text })
    }
    val der = reference.timeline.takeIf { it.isNotBlank() }?.let { diarization(it, notes.utterances) }
    val blocked = if (reference.mustBlock) notes.guardEvents.any { it.status == GuardStatus.BLOCK } else null
    return Measurements(transcript, der, decisions?.matches, actions?.matches, actions?.owners, actions?.dates, blocked)
}

/** DER over the displayed speaker turns. No collar. Overlaps count once per simultaneous speaker.
 * The error integral is max(referenceCount, predictedCount) minus correctly assigned speaker time. */
private fun diarization(timeline: String, turns: List<Utterance>): SpeakerErrors {
    data class Event(val time: Double, val reference: Boolean, val id: Int, val delta: Int)
    val events = mutableListOf<Event>()
    val labels = mutableMapOf<String, Int>()
    val speakers = mutableMapOf<String, Int>()
    fun span(start: Double, end: Double, isReference: Boolean, label: String) {
        val ids = if (isReference) labels else speakers
        val id = ids.getOrPut(label) { ids.size }
        events.add(Event(start, isReference, id, 1))
        events.add(Event(end, isReference, id, -1))
    }
    timeline.rows().forEachIndexed { i, row ->
        val parts = row.split(Regex("\\s+"), limit = 3)
        val start = parts[0].toDoubleOrNull()
        val end = parts.getOrNull(1)?.toDoubleOrNull()
        require(parts.size == 3 && start != null && end != null && start >= 0 && end.isFinite() && end > start) {
            "Check speaker line ${i + 1}. Use start seconds, end seconds and a speaker name."
        }
        span(start, end, true, parts[2])
    }
    turns.filter { it.speakerId.isNotBlank() && it.startSec >= 0 && it.endSec.isFinite() && it.endSec > it.startSec }
        .forEach { span(it.startSec, it.endSec, false, it.speakerId) }
    val overlap = Array(labels.size) { DoubleArray(speakers.size) }
    val ref = mutableMapOf<Int, Int>()
    val sys = mutableMapOf<Int, Int>()
    var time = 0.0
    var total = 0.0
    var combined = 0.0
    for (event in events.sortedBy { it.time }) {
        val elapsed = event.time - time
        total += elapsed * ref.size
        combined += elapsed * maxOf(ref.size, sys.size)
        for (i in ref.keys) for (j in sys.keys) overlap[i][j] += elapsed
        val active = if (event.reference) ref else sys
        val next = active.getOrDefault(event.id, 0) + event.delta
        if (next == 0) active.remove(event.id) else active[event.id] = next
        time = event.time
    }
    val pairs = assignment(overlap)
    val correct = pairs.indices.sumOf { i -> if (pairs[i] < 0) 0.0 else overlap[i][pairs[i]] }
    require(total.isFinite() && total > 0.0 && combined.isFinite()) { "Check speaker times." }
    return SpeakerErrors((combined - correct).coerceAtLeast(0.0), total)
}

/** Rectangular Hungarian assignment with zero-weight padding. A result of -1 means no overlap.
 * Iterate the smaller side to keep sparse reference comparisons cheap on long recordings. */
private fun assignment(weights: Array<DoubleArray>): IntArray {
    val rows = weights.size
    val cols = weights.firstOrNull()?.size ?: 0
    val result = IntArray(rows) { -1 }
    if (cols == 0) return result
    val n = minOf(rows, cols)
    val m = maxOf(rows, cols)
    val u = DoubleArray(n + 1)
    val v = DoubleArray(m + 1)
    val match = IntArray(m + 1)
    val path = IntArray(m + 1)
    for (i in 1..n) {
        match[0] = i
        val best = DoubleArray(m + 1) { Double.POSITIVE_INFINITY }
        val seen = BooleanArray(m + 1)
        var j = 0
        do {
            seen[j] = true
            val row = match[j]
            var delta = Double.POSITIVE_INFINITY
            var next = 0
            for (k in 1..m) if (!seen[k]) {
                val weight = if (rows <= cols) weights[row - 1][k - 1] else weights[k - 1][row - 1]
                val cost = -weight - u[row] - v[k]
                if (cost < best[k]) {
                    best[k] = cost
                    path[k] = j
                }
                if (best[k] < delta) {
                    delta = best[k]
                    next = k
                }
            }
            for (k in 0..m) {
                if (seen[k]) {
                    u[match[k]] += delta
                    v[k] -= delta
                } else best[k] -= delta
            }
            j = next
        } while (match[j] != 0)
        do {
            val prev = path[j]
            match[j] = match[prev]
            j = prev
        } while (j != 0)
    }
    for (j in 1..m) if (match[j] != 0) {
        val a = if (rows <= cols) match[j] - 1 else j - 1
        val b = if (rows <= cols) j - 1 else match[j] - 1
        if (weights[a][b] > 0) result[a] = b
    }
    return result
}
