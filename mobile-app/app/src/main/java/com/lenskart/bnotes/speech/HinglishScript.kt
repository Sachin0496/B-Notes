package com.lenskart.bnotes.speech

// Short sounds may be Hindi, initials, or English function words. Require
// corroborating words in the same clause. Never treat Hindi ही as "he",
// घर के पास as "pass", or वन as "one" using neighboring English alone.
private val contextual = mapOf(
    "एंड" to "and", "ऐंड" to "and", "बट" to "but", "इट्स" to "its",
    "कैन" to "can", "कुड" to "could", "वुड" to "would", "शुड" to "should",
    "विल" to "will", "हैव" to "have", "हैज" to "has", "इज" to "is",
    "एम" to "am", "आर" to "are", "यू" to "you", "वी" to "we",
    "आई" to "I", "मी" to "me", "माय" to "my", "योर" to "your",
    "दिस" to "this", "दैट" to "that", "इट" to "it", "द" to "the",
    "ए" to "a", "अ" to "a", "अन" to "an", "टू" to "to", "फॉर" to "for",
    "विद" to "with", "फ्रॉम" to "from", "हाउ" to "how", "व्हाट" to "what",
    "डोंट" to "don't", "डोन्ट" to "don't", "नॉट" to "not", "नेवर" to "never",
    "वेट" to "wait"
)
private val articles = setOf("a", "an", "the")
private val initials = setOf("I", "we", "you", "me", "am", "are", "to")
private val afterI = setOf("am", "have", "will", "can", "need", "want", "would", "should", "don't")
private val clauseBreak = setOf(',', '.', '!', '?', '।', '॥', '…')
private val nonSpace = Regex("""\S+""")

internal fun renderEnglish(original: String, spelling: String): String {
    val prefix = original.takeWhile { it.isPunctuation() }
    val suffix = original.takeLastWhile { it.isPunctuation() }.replace('।', '.')
    return prefix + spelling + suffix
}

private fun restoreScript(tokens: List<String>, clock: List<TimedWord>): List<String> {
    val keys = tokens.map { token ->
        val core = token.trim { it.isPunctuation() }
        if (core.any { it in 'अ'..'ह' }) HinglishLexicon.key(core) else core.lowercase()
    }
    val english = keys.map { key ->
        HinglishLexicon[key] ?: contextual[key] ?: key.takeIf { it.any { ch -> ch in 'a'..'z' } }
    }
    val restored = tokens.toMutableList()
    var start = 0
    while (start < tokens.size) {
        if (english[start] == null) {
            start++
            continue
        }
        var end = start + 1
        while (end < tokens.size && english[end] != null && tokens[end - 1].lastOrNull() !in clauseBreak &&
            (clock.isEmpty() || clock[end].startSec - clock[end - 1].endSec < .9)) end++

        // A sequence of initials alone (e.g. ए आर) gives no language evidence.
        val hasContext = end - start >= 2 && (start until end).any {
            english[it] !in initials && english[it] !in articles
        }
        for (i in start until end) {
            val key = keys[i]
            val word = english[i] ?: continue
            if (key !in contextual && HinglishLexicon[key] == null) continue
            val next = if (i + 1 < end) english[i + 1] else null
            if (key in contextual) {
                if (!hasContext || (word in articles && next == null)) continue
                // आई is also a Hindi verb ("arrived").
                if (key == "आई" && next !in afterI) continue
            }
            val spelling = if (key == "इट्स" && next in articles) "it's" else word
            restored[i] = renderEnglish(tokens[i], spelling)
        }
        start = end
    }
    return restored
}

/** One shared decision for live previews and committed, speaker-timed text. */
internal fun selectHinglishText(primary: RecognizedText, alternate: List<TimedWord>): RecognizedText {
    if (primary.text.none { it in 'अ'..'ह' }) return primary
    val merged = mergeHinglish(primary.words, alternate)
    if (merged.isEmpty()) {
        // Bad subword timings must not blank a readable transcript or create
        // synthetic speaker times. Preserve its original spacing as well.
        val tokens = nonSpace.findAll(primary.text).map { it.value }.toList()
        val restored = restoreScript(tokens, emptyList()).iterator()
        return primary.copy(text = nonSpace.replace(primary.text) { restored.next() })
    }
    val text = restoreScript(merged.map { it.text }, merged)
    val words = merged.mapIndexed { i, word -> if (word.text == text[i]) word else word.copy(text = text[i]) }
    return if (words == primary.words) primary else RecognizedText(text.joinToString(" "), words)
}
