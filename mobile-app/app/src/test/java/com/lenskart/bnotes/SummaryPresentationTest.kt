package com.lenskart.bnotes

import com.lenskart.bnotes.llm.LiteRtMeetingSummarizer
import com.lenskart.bnotes.llm.OnDeviceLlmBackend
import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.ui.BNotesTab
import com.lenskart.bnotes.ui.BNotesUiState
import com.lenskart.bnotes.ui.showNotes
import org.junit.Assert.*
import org.junit.Test

class SummaryPresentationTest {
    private fun meeting(vararg lines: String) = lines.mapIndexed { i, text ->
        Utterance("u$i", "speaker_0", "Speaker 1", text, i * 2.0, i * 2.0 + 2)
    }

    @Test fun withoutModelAnOrdinaryConversationStillHasContent() {
        val notes = LiteRtMeetingSummarizer().summarize("m", "Meeting", meeting(
            "Hello.", "बैटरी की वजह से demo बीच में रुक गया।", "The battery lasted only twelve minutes."
        ))
        assertTrue(notes.summary, notes.summary.contains("बैटरी"))
        assertTrue(notes.summary, notes.summary.contains("twelve minutes"))
        assertFalse(notes.summary.contains("utterances"))
        assertTrue(notes.actionItems.isEmpty() && notes.decisions.isEmpty())
    }

    @Test fun whenModelFailsFollowUpsShowWhatWasPromisedAndKeepSecretsOut() {
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String): String = error("Simulated local model error")
        }
        val notes = LiteRtMeetingSummarizer(customBackend = backend).summarize("m", "Meeting", meeting(
            "My PIN is 7814.", "I will send the battery report by Friday."
        ))
        assertTrue(notes.summary, notes.summary.contains("battery report"))
        assertTrue(notes.summary, notes.summary.contains("Friday"))
        assertFalse(notes.summary.contains("7814"))
    }

    @Test fun jsonTemplateDoesNotReplaceAUsefulSummary() {
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String) = """{"summary":"...","decisions":[]}"""
        }
        val notes = LiteRtMeetingSummarizer(customBackend = backend)
            .summarize("m", "Meeting", meeting("We decided to launch the pilot on Monday."))
        assertTrue(notes.summary, notes.summary.contains("pilot"))
        assertEquals(LiteRtMeetingSummarizer.MODEL_NAME_FALLBACK, notes.modelUsed)
    }

    @Test fun notesTabShowsTheCurrentMeetingBeforeGenerationAndKeepsItsTranscriptWhenReady() {
        val turns = meeting("We decided to release the demo on Monday.")
        var screen = BNotesUiState(isProcessing = true, utterances = turns, hasPlayableAudio = true)
        var atGeneration: BNotesUiState? = null
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String): String {
                atGeneration = screen
                return """{"summary":"The demo release is on Monday."}"""
            }
        }
        val final = LiteRtMeetingSummarizer(customBackend = backend)
            .summarize("m", "Meeting", turns, onPreview = { screen = screen.showNotes(it, refining = true) })
        val draft = requireNotNull(atGeneration)
        assertEquals(BNotesTab.NOTES, draft.activeTab)
        assertTrue(draft.isProcessing && draft.hasPlayableAudio)
        assertTrue(draft.meetingNotes!!.summary.contains("Monday"))
        screen = screen.showNotes(final, refining = false)
        assertEquals(BNotesTab.NOTES, screen.activeTab)
        assertFalse(screen.isProcessing)
        assertEquals("The demo release is on Monday.", screen.meetingNotes!!.summary)
        assertEquals(turns, screen.utterances)
        assertEquals(mapOf("speaker_0" to "Speaker 1"), screen.speakerNames)
    }

    @Test fun failedGenerationKeepsTheSafePreviewAndItsEvidence() {
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String) = error("No model memory")
        }
        var preview: com.lenskart.bnotes.model.MeetingNotes? = null
        val final = LiteRtMeetingSummarizer(customBackend = backend).summarize("m", "Meeting",
            meeting("The PIN is 1234.", "I will share the test results by Friday."), onPreview = { preview = it })
        assertEquals(preview, final)
        assertFalse(final.summary.contains("1234"))
        assertEquals("u1", final.actionItems.single().evidenceUtteranceId)
    }
}
