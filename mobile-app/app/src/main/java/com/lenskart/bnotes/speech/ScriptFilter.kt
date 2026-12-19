package com.lenskart.bnotes.speech

import java.lang.Character.UnicodeScript
import java.lang.Character.UnicodeScript.COMMON
import java.lang.Character.UnicodeScript.DEVANAGARI
import java.lang.Character.UnicodeScript.INHERITED
import java.lang.Character.UnicodeScript.LATIN

// Nemotron's token list contains <xx-YY>, <unk> and <blk> alongside speech.
private val noiseTag = Regex(
    """(?i)<(?:[a-z]{2}-[a-z]{2}|/?s|blk)>|""" +
        """[<\[(]\s*(?:unk|noise|music|silence|inaudible|no[ _]?speech|blank(?:[ _]audio)?|pad)\s*[>\])]"""
)
private const val CLOSING_PUNCTUATION = ",.!?;:…。！？।॥)]}”’"

/**
 * Keep the decoder's spelling, including combining marks. If requested, record
 * the original UTF-16 offset of each output character for subword timestamps.
 */
internal fun SpeechLanguage.filterTranscript(raw: String, sourceOffsets: IntArray? = null): String {
    val text = StringBuilder(raw.length)
    var lettersAndMarks = 0
    var foreign = 0
    var hasDigit = false
    var base: UnicodeScript? = null
    var previousEnd = 0
    var removed = false
    fun copyRange(from: Int, end: Int) {
        for (j in from until end) {
            sourceOffsets?.set(text.length, j)
            text.append(raw[j])
        }
    }

    var i = 0
    while (i < raw.length) {
        val start = i
        val c = raw[i]
        val tag = if (c in "<[(") noiseTag.matchAt(raw, i) else null
        val cp = raw.codePointAt(i)
        i += tag?.value?.length ?: Character.charCount(cp)
        val script = UnicodeScript.of(cp)
        val keep = when {
            tag != null || c.isWhitespace() -> false
            Character.isLetter(cp) -> {
                // Do not strip Hindi words (potentially a negation) to produce
                // a misleading English-only sentence in explicit English mode.
                if (script == DEVANAGARI && this == SpeechLanguage.ENGLISH) return ""
                val supported = script == LATIN || script == DEVANAGARI
                if (supported) lettersAndMarks++ else foreign++
                base = if (supported) script else null
                supported
            }
            c.category == CharCategory.NON_SPACING_MARK || c.category == CharCategory.COMBINING_SPACING_MARK ||
                c.category == CharCategory.ENCLOSING_MARK -> {
                val attached = base != null && (script == base || script == INHERITED)
                if (attached) lettersAndMarks++
                attached
            }
            c == '\u200C' || c == '\u200D' -> base == DEVANAGARI
            else -> {
                base = null
                if (Character.isDigit(cp)) {
                    val supported = script == COMMON || script == DEVANAGARI
                    if (supported) hasDigit = true else foreign++
                    supported
                } else {
                    c.isPunctuation() || c.category == CharCategory.CURRENCY_SYMBOL ||
                        c.category == CharCategory.MATH_SYMBOL
                }
            }
        }
        if (!keep) {
            base = null
            if (!c.isWhitespace()) removed = true
            continue
        }

        if (text.isEmpty() && removed && c in CLOSING_PUNCTUATION) continue
        if (text.isNotEmpty() && start > previousEnd) {
            if (!removed) {
                copyRange(previousEnd, start)
            } else if (c !in CLOSING_PUNCTUATION && text.last() !in "([{“‘") {
                // Never paste the two sides of a dropped fragment into a new word or number.
                sourceOffsets?.set(text.length, previousEnd)
                text.append(' ')
            }
        }
        copyRange(start, i)
        removed = false
        previousEnd = i
    }
    // Incidental digits or an acronym in an otherwise unrelated script are
    // insufficient evidence. A clean number alone is still a valid answer.
    if (foreign > 0 && foreign >= lettersAndMarks) return ""
    return if (lettersAndMarks > 0 || hasDigit) text.toString() else ""
}
