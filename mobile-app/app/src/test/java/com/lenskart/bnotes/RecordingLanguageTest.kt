package com.lenskart.bnotes

import com.lenskart.bnotes.speech.SpeechLanguage
import com.lenskart.bnotes.ui.BNotesUiState
import com.lenskart.bnotes.ui.RecordingInput
import com.lenskart.bnotes.ui.restoreSpeechLanguage
import com.lenskart.bnotes.ui.withSpeechLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingLanguageTest {
    @Test fun newAndUnrecognizedPreferencesUseAuto() {
        assertEquals(SpeechLanguage.HINGLISH, BNotesUiState().speechLanguage)
        assertEquals(SpeechLanguage.HINGLISH, restoreSpeechLanguage(null))
        assertEquals(SpeechLanguage.HINGLISH, restoreSpeechLanguage("unsupported"))
    }

    @Test fun savedLanguageNamesRestoreTheSelectedModeForEitherInput() {
        for (input in RecordingInput.entries) {
            val idle = BNotesUiState(input = input)
            val english = idle.withSpeechLanguage(SpeechLanguage.ENGLISH)
            assertEquals(SpeechLanguage.ENGLISH, restoreSpeechLanguage(english.speechLanguage.name))
            val hindi = english.withSpeechLanguage(SpeechLanguage.HINDI)
            assertEquals(SpeechLanguage.HINDI, restoreSpeechLanguage(hindi.speechLanguage.name))
            assertEquals(SpeechLanguage.HINGLISH, hindi.withSpeechLanguage(SpeechLanguage.HINGLISH).speechLanguage)
            assertEquals(input, hindi.input)
        }
    }

    @Test fun languageStaysFixedThroughCaptureAndProcessing() {
        val english = BNotesUiState(speechLanguage = SpeechLanguage.ENGLISH)
        for (busy in listOf(english.copy(isRecording = true), english.copy(isProcessing = true))) {
            assertEquals(busy, busy.withSpeechLanguage(SpeechLanguage.HINDI))
        }
    }
}
