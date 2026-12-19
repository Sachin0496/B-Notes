package com.lenskart.bnotes

import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.speech.reconcileSpeakerNames
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerNamesTest {
    private fun turn(id: String, index: Int, name: String = "Speaker ${index + 1}", seconds: Double = 4.0) =
        Utterance(id, "speaker_$index", name, "test", 0.0, seconds)

    @Test fun renamedSpeakerFollowsTheirWordsWhenFinalIdsChange() {
        val provisional = listOf(turn("a", 0, "Asha"), turn("b", 1, "Vikram"))
        val revised = listOf(turn("a", 1), turn("b", 0))
        assertEquals(listOf("Asha", "Vikram"),
            reconcileSpeakerNames(provisional, revised).map { it.speakerLabel })
    }

    @Test fun oneNameIsNotCopiedToTwoDifferentVoices() {
        val provisional = listOf(turn("a", 0, "Asha", 6.0), turn("b", 0, "Asha", 1.0))
        val revised = listOf(turn("a", 0), turn("b", 1))
        assertEquals(listOf("Asha", "Speaker 2"),
            reconcileSpeakerNames(provisional, revised).map { it.speakerLabel })
    }
}
