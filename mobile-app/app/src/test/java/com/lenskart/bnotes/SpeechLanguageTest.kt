package com.lenskart.bnotes

import com.lenskart.bnotes.llm.LiteRtMeetingSummarizer
import com.lenskart.bnotes.llm.OnDeviceLlmBackend
import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.speech.SpeechLanguage
import com.lenskart.bnotes.speech.usableTranscript
import org.junit.Assert.*
import org.junit.Test

class SpeechLanguageTest {
    private fun turn(text: String) = Utterance("one", "speaker_0", "Speaker 1", text, 9.2, 11.4)

    @Test fun languageHintsMatchTheEncoderAndSupportCodeSwitches() {
        assertEquals("en-US", SpeechLanguage.ENGLISH.prompt)
        assertEquals("hi-IN", SpeechLanguage.HINDI.prompt)
        assertEquals("auto", SpeechLanguage.HINGLISH.prompt)
        assertTrue(SpeechLanguage.HINGLISH.accepts("मैं Friday तक Android build भेज दूंगा।"))
        assertTrue(SpeechLanguage.ENGLISH.accepts("Let's ship by Friday."))
        assertFalse(SpeechLanguage.ENGLISH.accepts("회의"))
        assertFalse(SpeechLanguage.HINGLISH.accepts("中"))
        assertTrue(usableTranscript(listOf(turn("कल भेज दूंगी।"))))
        assertTrue(usableTranscript(listOf(turn("Budget approved."))))
        assertFalse(usableTranscript(listOf(turn("…"))))
    }

    @Test fun oneStrayCharacterCannotTriggerLanguageOrMeetingClaims() {
        var calls = 0
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String): String {
                calls++
                return """{"summary":"The speaker spoke Korean."}"""
            }
        }
        val result = LiteRtMeetingSummarizer(customBackend = backend)
            .summarize("meeting","Mic",listOf(turn("中")),17.7)
        assertEquals(0, calls)
        assertEquals("insufficient-speech", result.modelUsed)
        assertFalse(result.summary.contains("Korean"))
        assertTrue(result.actionItems.isEmpty() && result.decisions.isEmpty())
    }

    @Test fun unsupportedLanguageClaimCannotSlipIntoOtherwiseValidSummary() {
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String) =
                """{"summary":"The speaker is speaking Korean. The team approved the pilot."}"""
        }
        val notes = LiteRtMeetingSummarizer(customBackend = backend)
            .summarize("m","Meeting",listOf(turn("We decided to launch the pilot.")))
        assertEquals("The team approved the pilot.", notes.summary)
    }
}
