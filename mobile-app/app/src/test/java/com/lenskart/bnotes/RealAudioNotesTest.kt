package com.lenskart.bnotes

import com.lenskart.bnotes.llm.LiteRtMeetingSummarizer
import com.lenskart.bnotes.llm.OnDeviceLlmBackend
import com.lenskart.bnotes.model.Utterance
import org.junit.Assert.*
import org.junit.Test

class RealAudioNotesTest {
    @Test fun recordedDecisionAndCommitmentAreDistinctAndCannotBeReversed() {
        val turns = listOf(
            Utterance("one", "speaker_0", "Speaker 1", "Decided to launch the offline pilot next week.  I will send the final budget by Friday", 0.0, 5.3),
            Utterance("two", "speaker_1", "Speaker 2", "मैं कल तक रिपोर्ट भेज दूंगी।  कोई मीटिंग रूम बुक कर लो", 7.4, 11.2)
        )
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String) =
                """{"summary":"A Japanese speaker talked. The pilot was dropped due to lack of consensus.","actionItems":[]}"""
        }
        val notes = LiteRtMeetingSummarizer(customBackend = backend).summarize("meet", "Pilot", turns)
        assertTrue(notes.decisions.any { it.text.contains("pilot") })
        assertFalse(notes.actionItems.any { it.owner == "Decided" })
        assertTrue(notes.actionItems.any { it.isOpen && it.task.contains("रूम") })
        assertFalse(notes.summary.contains("dropped"))
        assertFalse(notes.summary.contains("Japanese"))
    }
}
