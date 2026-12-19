package com.lenskart.bnotes.speech

import kotlin.math.abs

// The model sometimes spells an entire English clause phonetically in Hindi.
// Compare two *recognitions of the same PCM*. Never generate Latin text by
// transliterating Hindi, or let a competing English guess remove a negation.
private val hindiWords = setOf(
    "मैं", "मैंने", "मुझे", "मेरा", "मेरे", "आप", "हम", "वह", "यह", "ये", "वो", "हमने", "तुम",
    "आज", "कल", "का", "की", "के", "को", "ने", "पर", "में", "भी", "से", "तक", "लिए", "साथ",
    "और", "या", "कि", "तो", "ही", "जो", "कोई", "क्या", "कब", "क्यों", "कैसे", "कौन", "कहाँ",
    "है", "हैं", "हूँ", "हूं", "हो", "था", "थी", "थे", "रहा", "रही", "रहे", "होगा", "होगी",
    "न", "ना", "नहीं", "नही", "नहि", "नहिं", "मत", "हाँ", "हां", "कर", "करो", "करनी", "करना", "करने", "लो", "दे",
    "मेरी", "मुझसे", "मुझको", "तुम्हारा", "तुम्हारे", "तुम्हारी", "आपका", "आपकी", "आपके",
    "उसका", "उसकी", "उसके", "इसका", "इसकी", "इसके", "हमारा", "हमारी", "हमारे", "उनका", "उनकी", "उनके",
    "उसे", "इसे", "मुझ", "हमको", "अपना", "अपने", "अपनी", "पास", "आ", "आया", "आए", "आना", "गए",
    "पहले", "बाद", "अभी", "फिर", "बस", "शाम", "सुबह", "बजे", "मई", "सर", "वन", "बहुत", "कुछ",
    "एक", "दो", "तीन", "चार", "पाँच", "पांच", "छह", "सात", "आठ", "नौ", "दस", "सौ", "हजार", "हज़ार", "लाख",
    "दूंगा", "दूंगी", "दूँगा", "दूँगी", "गया", "गई", "भेज", "बात", "काम", "जाना"
)
private val englishGrammar = setOf(
    "a", "an", "the", "to", "for", "by", "about", "and", "of", "with", "from", "in", "at", "on",
    "i", "we", "he", "she", "they", "me", "us", "you", "it", "this", "that", "my", "your", "our",
    "is", "am", "are", "was", "do", "can", "could", "will", "would", "should", "not", "have", "has",
    "what", "why", "when", "who", "how", "please", "let"
)

private fun String.core() = trim { it.isPunctuation() }.lowercase()
private fun String.isEnglishWord() = isNotEmpty() && all { it in 'a'..'z' || it == '\'' || it == '-' || it == '’' }

// Approximate consonant agreement only supplies evidence for a match. Ignore
// vowels and doubled consonants, which routinely differ between the scripts.
private fun soundKey(word: String): String {
    val normalized = word.replace("dge", "j").replace("ch", "च").replace("sh", "श")
        .replace("ph", "f").replace("th", "t").replace("ck", "k").replace("qu", "kv").replace("x", "ks")
    return buildString {
        for (c in normalized) {
            val sound = when (c) {
                'क','ख','q','c' -> 'k'
                'ग','घ' -> 'g'
                'च','छ' -> 'C'
                'ज','झ','z' -> 'j'
                'ट','ठ','त','थ' -> 't'
                'ड','ढ','द','ध' -> 'd'
                'ं','ण','न','ञ','ङ' -> 'n'
                'प' -> 'p'
                'फ' -> 'f'
                'ब','भ' -> 'b'
                'म' -> 'm'
                'र' -> 'r'
                'ल' -> 'l'
                'व','w' -> 'v'
                'श','ष' -> 'S'
                'स' -> 's'
                'ह' -> 'h'
                'य','y','a','e','i','o','u' -> continue
                in 'a'..'z' -> c
                else -> continue
            }
            if (lastOrNull() != sound) append(sound)
        }
    }
}

private fun replacement(original: String, alternate: String): String {
    // A matching consonant key can still produce "meting" for मीटिंग.
    // Prefer its known spelling while retaining correct model capitalization.
    val known = HinglishLexicon[HinglishLexicon.key(original.core())]
    if (known != null && (known.lowercase() != alternate.core() || known.any(Char::isUpperCase))) {
        return renderEnglish(original, known)
    }
    val punctuation = original.takeLastWhile { it.isPunctuation() }.replace('।', '.')
    // A forced-English stream can put punctuation across a Hindi word it
    // skipped. Keep the original punctuation at that boundary.
    val prefix = original.takeWhile { it.isPunctuation() }
    val body = if (prefix.isEmpty()) alternate else prefix + alternate.trimStart { it.isPunctuation() }
    return if (punctuation.isEmpty()) body else body.trimEnd { it.isPunctuation() } + punctuation
}

private fun TimedWord.canSwitch(): Boolean {
    val core = text.core()
    return core !in hindiWords && core.any { it in 'अ'..'ह' } &&
        core.none { it.isDigit() || it in 'a'..'z' }
}

// Two 80 ms encoder frames, with a little tolerance for float rounding.
private const val MATCH_SECONDS = .17
private val clauseEnd = setOf(',', '.', '!', '?', '।', '॥', '…')
private val sentenceEnd = setOf('.', '!', '?', '।', '॥')
private val negatives = setOf("नॉट", "डोंट", "डोन्ट", "कैन्ट", "कांट", "नेवर", "नो", "not", "no", "never", "cannot")
private fun String.isNegative() = this in negatives || endsWith("n't") || endsWith("n’t")

private val greetings = setOf("please", "hello", "hi", "hey")

/** Number of agreeing consonants, or zero when the two decodes disagree. */
private fun agreement(a: TimedWord, b: TimedWord): Int {
    val key = soundKey(b.text.core())
    return if (key == soundKey(a.text.core())) key.length else 0
}

/**
 * Compare consecutive spans, not token indices. One decoder may output two
 * words for one, or fail to emit the start/end of an English sentence.
 * Never cross Hindi connectors, existing Latin, numbers or a long pause.
 */
internal fun mergeHinglish(primary: List<TimedWord>, english: List<TimedWord>): List<TimedWord> {
    if (primary.isEmpty() || english.isEmpty()) return primary
    val result = ArrayList<TimedWord>(primary.size)
    var i = 0
    var j = 0
    while (i < primary.size) {
        val earliest = maxOf(primary[i].startSec - MATCH_SECONDS, primary.getOrNull(i - 1)?.endSec ?: 0.0)
        while (j < english.size && english[j].startSec < earliest) j++
        // Leave a Hindi prefix intact even if the competing pass omitted it.
        if (!primary[i].canSwitch() || j == english.size ||
            english[j].startSec - primary[i].startSec > MATCH_SECONDS ||
            !english[j].text.core().isEnglishWord()) {
            result.add(primary[i++])
            continue
        }
        val start = i++
        while (i < primary.size && primary[i].canSwitch() &&
            primary[i - 1].text.lastOrNull() !in clauseEnd &&
            primary[i].startSec - primary[i - 1].endSec < .9) i++
        val original = primary.subList(start, i)
        val until = minOf(primary[i - 1].startSec + MATCH_SECONDS,
            primary.getOrNull(i)?.startSec ?: Double.MAX_VALUE)
        val first = j
        while (j < english.size && english[j].startSec < until) j++
        if (j == first) {
            result.addAll(original)
            continue
        }
        val alternate = english.subList(first, j)
        // Agreement elsewhere is insufficient if a pass missed a negation.
        // Keep the complete primary span, including its word boundaries.
        if (original.count { it.text.core().isNegative() } != alternate.count { it.text.core().isNegative() }) {
            result.addAll(original)
            continue
        }
        val aligned = IntArray(original.size) { -1 }
        val sounds = IntArray(original.size)
        var cursor = 0
        for ((k, word) in original.withIndex()) {
            fun distance(n: Int) = abs(alternate[n].startSec - word.startSec)
            while (cursor + 1 < alternate.size && distance(cursor + 1) < distance(cursor)) cursor++
            if (cursor >= alternate.size || distance(cursor) > MATCH_SECONDS) continue
            val next = original.getOrNull(k + 1)
            if (next != null && abs(next.startSec - alternate[cursor].startSec) < distance(cursor)) continue
            if (!alternate[cursor].text.core().isEnglishWord()) continue
            aligned[k] = cursor
            sounds[k] = agreement(word, alternate[cursor++])
        }
        val grammar = alternate.count { it.text.core() in englishGrammar }
        val anchors = sounds.count { it >= 2 }
        val shortPhrase = anchors == 1 && original.size in 3..5 && aligned.all { it >= 0 } &&
            sounds.count { it > 0 } >= 2 && original.size == alternate.size &&
            alternate.all { (it.logProbability ?: 0f) > -1f }
        val clause = (anchors >= 2 || shortPhrase) && grammar >= 2 && aligned.count { it >= 0 } * 2 >= original.size &&
            alternate.all { it.text.core().isEnglishWord() } &&
            abs(original.first().startSec - alternate.first().startSec) <= MATCH_SECONDS &&
            abs(original.last().startSec - alternate.last().startSec) <= MATCH_SECONDS &&
            alternate.last().endSec <= (primary.getOrNull(i)?.startSec ?: Double.MAX_VALUE)

        if (clause) {
            // A short opening word can be missing from auto while it waits
            // for an endpoint. Limit recovery to greetings and requests.
            val before = english.getOrNull(first - 1)
            if (before != null && before.text.core() in greetings &&
                before.startSec >= (result.lastOrNull()?.endSec ?: 0.0) &&
                alternate.first().startSec - before.endSec in 0.0..0.5 &&
                before.endSec <= original.first().startSec) result.add(before)
            val sameGrid = original.size == alternate.size && original.indices.all {
                abs(original[it].startSec - alternate[it].startSec) <= MATCH_SECONDS
            }
            if (sameGrid) {
                for (k in original.indices) {
                    result.add(original[k].copy(text = replacement(original[k].text, alternate[k].text)))
                }
            } else {
                // Segmentation differs. Use complete, timed model words.
                result.addAll(alternate)
            }
            if (i == primary.size && anchors >= 3 && j < english.size) {
                appendContinuation(result, english, j)
            }
        } else {
            // Isolated technical terms need close phonetic agreement. A
            // confidence score alone cannot identify the right script.
            for ((k, word) in original.withIndex()) {
                val alt = alternate.getOrNull(aligned[k])
                val supported = sounds[k] >= 3 && (alt?.logProbability ?: 0f) > -.75f
                val paired = sounds[k] >= 2 && anchors >= 2 &&
                    (sounds[k] >= 3 || (sounds.getOrNull(k - 1) ?: 0) >= 3 ||
                        (sounds.getOrNull(k + 1) ?: 0) >= 3) &&
                    (alt?.logProbability ?: 0f) > (if (anchors >= 3) -2f else -.75f)
                val short = grammar > 0 && anchors >= 2 && alt?.text?.core() in englishGrammar &&
                    (alt?.logProbability ?: 0f) > -.75f
                if (alt == null || !(supported || paired || short)) result.add(word)
                else result.add(word.copy(text = replacement(word.text, alt.text.trimEnd { it.isPunctuation() })))
            }
        }
    }
    return result
}

// Validate short stretches independently. A pause or an uncertain word in a
// later stretch must never remove English that was already well supported.
private fun appendContinuation(result: MutableList<TimedWord>, words: List<TimedWord>, start: Int) {
    var first = start
    var accepted = start
    var grammar = 0
    var confident = true
    var previousEnd = result.last().endSec
    for (i in start until words.size) {
        val word = words[i]
        val core = word.text.core()
        if (word.startSec - previousEnd !in 0.0..0.6 || !core.isEnglishWord()) break
        if (core.isNegative()) {
            // This continuation has no matching primary audio tokens. Never
            // publish the "I will" part of "I will not" on its own.
            while (accepted > start && words[accepted - 1].text.lastOrNull() !in sentenceEnd) accepted--
            break
        }
        if ((word.logProbability ?: 0f) <= -2f) break
        if (word.endSec - words[first].startSec > 4.0) {
            if (accepted != i) break
            first = i
            grammar = 0
            confident = true
        }
        if (core in englishGrammar) grammar++
        confident = confident && (word.logProbability ?: -2f) > -.75f
        if (grammar >= 2 || (confident && i - first >= 2 && grammar > 0)) accepted = i + 1
        previousEnd = word.endSec
    }
    result.addAll(words.subList(start, accepted))
}
