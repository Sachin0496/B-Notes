package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance
import java.util.TreeMap
import kotlin.math.abs

/** Complete word in the original script, with absolute recording times in seconds. */
data class TimedWord(
    val text: String, val startSec: Double, val endSec: Double,
    val logProbability: Float? = null
)

/**
 * One index per recording. Supply chronological batches of recording-global cluster IDs.
 * Assign labels on arrival, so looking up a later turn first cannot renumber anyone.
 * Fragments from overlapping windows of the same speaker count only once.
 */
class SpeakerTimeline {
    private val speakers = linkedMapOf<Int, Speaker>()

    @Synchronized
    fun addAll(spans: List<DiarizationSpan>) {
        for (span in spans.sortedWith(compareBy({ it.startSec }, { it.rawSpeakerId }))) {
            if (!span.startSec.isFinite() || !span.endSec.isFinite() || span.endSec <= span.startSec) continue
            val speaker = speakers.getOrPut(span.rawSpeakerId) { Speaker(speakers.size) }
            speaker.add(span.startSec, span.endSec)
        }
    }

    /** Only show a provisional label when a confirmed voice actually overlaps this text. */
    internal fun preview(text: String, words: List<TimedWord>, start: Double, end: Double): List<Utterance> {
        val partial = Utterance("live", "", "", text, start, end, isFinal = false)
        return align(partial, words).filter { it.speakerId.isNotEmpty() }
    }

    fun alignAll(
        utterances: List<Utterance>,
        wordsById: Map<String, List<TimedWord>> = emptyMap()
    ): List<Utterance> {
        if (wordsById.isEmpty()) return utterances.flatMap { align(it) }
        // A replay can contain turns that were already split. Reserve their evidence IDs first.
        val ids = utterances.mapTo(hashSetOf()) { it.id }
        return buildList(utterances.size) {
            for (turn in utterances) {
                for (part in align(turn, wordsById[turn.id].orEmpty())) {
                    var id = part.id
                    if (id != turn.id) {
                        while (!ids.add(id)) id += "~"
                    }
                    add(if (id == part.id) part else part.copy(id = id))
                }
            }
        }
    }

    @Synchronized
    fun align(utterance: Utterance, words: List<TimedWord> = emptyList()): List<Utterance> {
        val start = utterance.startSec
        val end = utterance.endSec
        if (speakers.isEmpty() || !start.isFinite() || !end.isFinite() || end <= start) return listOf(utterance)

        val offsets = wordOffsets(utterance, words)
        val labels = if (offsets != null) wordSpeakers(words) else null
        if (offsets == null || labels == null) {
            val speaker = dominant(start, end) ?: return listOf(utterance)
            return listOf(utterance.copy(speakerId = speaker.id, speakerLabel = speaker.label))
        }

        val parts = mutableListOf<Utterance>()
        var first = 0
        var from = start
        for (i in 1..words.size) {
            if (i < words.size && labels[i] == labels[first]) continue
            val speaker = checkNotNull(labels[first])
            // A break in the middle of a pause preserves both words and contiguous replay.
            val until = if (i == words.size) end else (words[i - 1].endSec + words[i].startSec) / 2
            val textStart = if (first == 0) 0 else offsets[first]
            val textEnd = if (i == words.size) utterance.text.length else offsets[i - 1] + words[i - 1].text.length
            parts += utterance.copy(
                id = if (first == 0) utterance.id else "${utterance.id}~w$first",
                speakerId = speaker.id,
                speakerLabel = speaker.label,
                text = utterance.text.substring(textStart, textEnd),
                startSec = from,
                endSec = until
            )
            first = i
            from = until
        }
        return parts
    }

    /** Reject stale, partial or subword timings. Slice the original Unicode text without retokenizing. */
    private fun wordOffsets(turn: Utterance, words: List<TimedWord>): IntArray? {
        if (words.isEmpty()) return null
        val offsets = IntArray(words.size)
        var cursor = 0
        var previousEnd = turn.startSec
        for ((i, word) in words.withIndex()) {
            if (!word.startSec.isFinite() || !word.endSec.isFinite() || word.startSec < previousEnd ||
                word.endSec <= word.startSec || word.endSec > turn.endSec ||
                word.text.isEmpty() || word.text.any { it.isWhitespace() }) return null
            while (cursor < turn.text.length && turn.text[cursor].isWhitespace()) cursor++
            if (!turn.text.startsWith(word.text, cursor)) return null
            offsets[i] = cursor
            cursor += word.text.length
            if (cursor < turn.text.length && !turn.text[cursor].isWhitespace()) return null
            previousEnd = word.endSec
        }
        while (cursor < turn.text.length && turn.text[cursor].isWhitespace()) cursor++
        return offsets.takeIf { cursor == turn.text.length }
    }

    private fun wordSpeakers(words: List<TimedWord>): Array<Speaker?>? {
        val labels = arrayOfNulls<Speaker>(words.size)
        var last = -1
        for ((i, word) in words.withIndex()) {
            val prior = labels.getOrNull(last)
            val speaker = dominant(word.startSec, word.endSec, prior) ?: continue
            // Fill unobserved words from the closer timed neighbor, including leading silence.
            for (j in last + 1 until i) {
                labels[j] = if (prior != null &&
                    words[j].startSec + words[j].endSec <= words[last].endSec + word.startSec
                ) prior else speaker
            }
            labels[i] = speaker
            last = i
        }
        if (last < 0) return null
        labels.fill(labels[last], last + 1)
        return labels
    }

    /** Ties keep the previous voice, then the first speaker to enter the recording. */
    private fun dominant(start: Double, end: Double, prior: Speaker? = null): Speaker? {
        var best: Speaker? = null
        var longest = 0.0
        for (speaker in speakers.values) {
            val seconds = speaker.overlap(start, end)
            if (seconds <= 0.0) continue
            if (best == null || seconds > longest + 1e-8 ||
                (speaker == prior && abs(seconds - longest) <= 1e-8)) {
                best = speaker
                longest = seconds
            }
        }
        return best
    }

    /** Disjoint [start, end) intervals. Queries visit only the predecessor and intersecting runs. */
    private class Speaker(index: Int) {
        val id = "speaker_$index"
        val label = "Speaker ${index + 1}"
        private val runs = TreeMap<Double, Double>()

        fun add(start: Double, end: Double) {
            val previous = runs.floorEntry(start)
            if (previous != null && previous.value >= end) return
            val from = if (previous != null && previous.value >= start) previous.key else start
            var until = end
            var next = runs.higherEntry(from)
            while (next != null && next.key <= until) {
                until = maxOf(until, next.value)
                runs.remove(next.key)
                next = runs.higherEntry(from)
            }
            runs[from] = until
        }

        fun overlap(start: Double, end: Double): Double {
            val previous = runs.floorEntry(start)
            var total = 0.0
            if (previous != null && previous.value > start) {
                if (previous.value >= end) return end - start
                total = previous.value - start
            }
            for ((from, until) in runs.subMap(start, false, end, false)) {
                total += minOf(until, end) - from
            }
            return total
        }
    }
}
