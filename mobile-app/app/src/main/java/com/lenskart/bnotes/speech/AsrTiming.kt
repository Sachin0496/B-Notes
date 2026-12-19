package com.lenskart.bnotes.speech

/**
 * Sherpa keeps its lookahead on reset(). The Kotlin result omits the native
 * segment start time, so count encoder shifts, never microphone packets.
 * The bundled Nemotron 3.5 encoder specifies chunk_shift=56 (10 ms frames)
 * and subsampling_factor=8. There is one shift for each decode() call.
 */
internal class AsrAudioWindow(private val initialPadding: Int = 0) {
    companion object {
        const val SHIFT_SAMPLES = 56 * 160
        const val MAX_TURN_SAMPLES = 20 * 16_000
    }

    init { require(initialPadding in 0 until SHIFT_SAMPLES) }

    // Only the first stream has synthetic leading silence. It never enters
    // the recorded buffer, meeting clock or speaker model.
    val leadingSamples: Int get() = if (startSample == 0L) initialPadding else 0

    // A late switch should not require replaying an entire 20-second turn.
    // Stay on the encoder grid so the two recognitions can be time-aligned.
    val englishOffset: Int get() = maxOf(-leadingSamples, decodedSize - 4 * SHIFT_SAMPLES)

    // Up to one shift past rule3, one lookahead window and one input block.
    val samples = FloatArray(MAX_TURN_SAMPLES + 3 * SHIFT_SAMPLES)
    var size = 0
        private set
    var decodedSize = 0
        private set
    var startSample = 0L
        private set

    fun append(block: FloatArray) {
        block.copyInto(samples, size)
        size += block.size
    }

    fun decoded() {
        decodedSize += if (decodedSize == 0) SHIFT_SAMPLES - leadingSamples else SHIFT_SAMPLES
    }

    fun commit() {
        check(decodedSize <= size)
        samples.copyInto(samples, 0, decodedSize, size)
        startSample += decodedSize
        size -= decodedSize
        decodedSize = 0
    }

    fun reset() {
        size = 0
        decodedSize = 0
        startSample = 0L
    }
}

/**
 * Convert Sherpa's subword emission times (in segment-relative seconds) to
 * complete, recording-relative words. It reports no end times. Use at most
 * two 80 ms encoder frames after the last spoken piece, capped by the next word.
 * Never spread a word across a long silence or assign it to flush padding.
 */
internal fun timedWords(
    text: String,
    tokens: Array<String>,
    timestamps: FloatArray,
    startSec: Double,
    endSec: Double,
    language: SpeechLanguage? = null,
    logProbabilities: FloatArray? = null
): List<TimedWord> {
    if (tokens.isEmpty() || tokens.size != timestamps.size || endSec <= startSec) return emptyList()
    // Apply exactly the display filter, including markers spanning multiple
    // tokens. A discarded subword cannot start or prolong a retained word.
    val raw = tokens.joinToString("").replace('▁', ' ')
    val offsets = if (language != null) IntArray(raw.length) else null
    val filtered = language?.filterTranscript(raw, offsets) ?: raw
    var tokenEnd = 0
    var cursor = 0
    val words = ArrayList<TimedWord>()
    val word = StringBuilder()
    var first = 0.0
    var last = 0.0
    var previous = 0f
    val scores = logProbabilities?.takeIf { it.size == tokens.size && it.all(Float::isFinite) }
    var wordScore = 0f
    var lastScored = -1
    fun finishWord() {
        if (word.isEmpty()) return
        words.add(TimedWord(word.toString(), first, minOf(endSec, last + 0.16), scores?.let { wordScore }))
        wordScore = 0f
        word.clear()
    }
    for (i in tokens.indices) {
        val time = timestamps[i]
        if (!time.isFinite() || time < previous) return emptyList()
        previous = time
        val position = minOf(startSec + time, maxOf(startSec, endSec - 0.08))
        tokenEnd += tokens[i].length
        while (cursor < filtered.length && (offsets?.get(cursor) ?: cursor) < tokenEnd) {
            val c = filtered[cursor++]
            if (c.isWhitespace()) {
                finishWord()
            } else {
                // Sentence punctuation can arrive after the next voice has begun.
                // Keep it in the text without extending the preceding speech.
                if (word.isEmpty()) first = position
                if (word.isEmpty() || !c.isPunctuation()) last = position
                if (scores != null && i != lastScored && !c.isPunctuation()) {
                    wordScore += scores[i]
                    lastScored = i
                }
                word.append(c)
            }
        }
    }
    finishWord()
    if (words.isEmpty()) return emptyList()

    // Refuse to split a rewritten transcript (e.g. native text normalization).
    var offset = 0
    for (w in words) {
        while (offset < text.length && text[offset].isWhitespace()) offset++
        if (!text.startsWith(w.text, offset)) return emptyList()
        offset += w.text.length
        if (offset < text.length && !text[offset].isWhitespace()) return emptyList()
    }
    if ((offset until text.length).any { !text[it].isWhitespace() }) return emptyList()

    // RNN-T can emit several words at the same timestamp. Share that frame
    // so no tied word disappears when intersecting it with a speaker turn.
    var i = 0
    while (i < words.size) {
        val start = words[i].startSec
        var next = i + 1
        while (next < words.size && words[next].startSec == start) next++
        val limit = words.getOrNull(next)?.startSec ?: endSec
        val step = minOf(0.08, limit - start) / (next - i)
        for (j in i until next) {
            val from = start + step * (j - i)
            val to = if (j + 1 < next) start + step * (j + 1 - i) else minOf(limit, words[j].endSec)
            if (to <= from) return emptyList()
            words[j] = words[j].copy(startSec = from, endSec = to)
        }
        i = next
    }
    return words
}

// Unicode punctuation excludes combining marks, including vowel signs emitted as separate pieces.
internal fun Char.isPunctuation() = when (category) {
    CharCategory.CONNECTOR_PUNCTUATION, CharCategory.DASH_PUNCTUATION,
    CharCategory.START_PUNCTUATION, CharCategory.END_PUNCTUATION,
    CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
    CharCategory.OTHER_PUNCTUATION -> true
    else -> false
}

internal data class RecognizedText(val text: String, val words: List<TimedWord>)

internal fun recognizedText(
    language: SpeechLanguage, raw: String, tokens: Array<String>, timestamps: FloatArray,
    origin: Double, limit: Double, offsetSamples: Int, scores: FloatArray? = null
): RecognizedText {
    val text = language.displayText(raw)
    if (text.isEmpty()) return RecognizedText("", emptyList())
    // Clamping a negative pre-roll adjustment must not conceal an invalid
    // clock. Keep readable text when there is no trustworthy timing.
    if (offsetSamples != 0 && timestamps.indices.any {
            !timestamps[it].isFinite() || timestamps[it] < 0f || (it > 0 && timestamps[it] < timestamps[it - 1])
        }) return RecognizedText(text, emptyList())
    val offset = offsetSamples.toFloat() / SherpaSpeechEngine.SAMPLE_RATE
    val times = if (offsetSamples == 0) timestamps else FloatArray(timestamps.size) {
        (timestamps[it] + offset).coerceAtLeast(0f)
    }
    return RecognizedText(text, timedWords(text, tokens, times, origin, limit, language, scores))
}

internal fun endSpeechTurn(primaryEndpoint: Boolean, englishActive: Boolean, decoded: Int) =
    decoded >= AsrAudioWindow.MAX_TURN_SAMPLES || (primaryEndpoint && !englishActive)
