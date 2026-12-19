package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance

/** Prompt IDs are resolved by Sherpa using the encoder's prompt_dictionary. */
enum class SpeechLanguage(val label: String, val prompt: String) {
    ENGLISH("English", "en-US"), HINGLISH("Hinglish", "auto"), HINDI("हिन्दी", "hi-IN");

    /** Empty means the decoder produced no usable speech for this mode. */
    fun displayText(raw: String): String = filterTranscript(raw)

    /** For callers that would use the raw text without removing any artifacts. */
    fun accepts(text: String): Boolean = text.trim().let { it.isNotEmpty() && displayText(it) == it }
}

private fun Char.isLatinLetter() = this in 'a'..'z' || this in 'A'..'Z' ||
    this in '\u00c0'..'\u024f' || this in '\u1e00'..'\u1eff'

fun usableTranscript(turns: List<Utterance>): Boolean {
    val words = turns.asSequence().flatMap { it.text.splitToSequence(Regex("\\s+")) }
    return words.filter { word -> word.any { it.isLatinLetter() || (it.isLetter() && it in '\u0900'..'\u097f') } }
        .take(2).count() == 2
}

const val UNCLEAR_MODEL = "insufficient-speech"
const val UNCLEAR_MESSAGE = "Too little clear speech to write notes. Replay the audio or retry with a different language."

// Older versions occasionally wrote confident notes from an isolated symbol.
// Preserve the original audio and never present those guesses as decisions.
fun MeetingNotes.withSpeechCheck(): MeetingNotes =
    if (usableTranscript(utterances)) this else copy(
        modelUsed = UNCLEAR_MODEL, summary = UNCLEAR_MESSAGE, decisions = emptyList(),
        droppedIdeas = emptyList(), actionItems = emptyList()
    )
