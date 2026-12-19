package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance
import org.junit.Assert.*
import org.junit.Test

class SpeakerReviewTest {
    private fun turn(id: Int, speaker: Int, start: Double, end: Double) =
        Utterance("u$id", "speaker_$speaker", "Speaker ${speaker + 1}", "word$id", start, end)

    @Test fun stableVoicesDoNotRunTheSecondModel() {
        val stable = listOf(turn(0, 0, 0.0, 3.0), turn(1, 1, 4.0, 9.5), turn(2, 2, 11.0, 15.0))
        assertSame(stable, reviewSpeakerChanges(stable) { error("Opened a second model") })
        assertSame(stable, reviewSpeakerChanges(stable) { emptyList() })
    }

    @Test fun rapidSwitchesCanBeCorrectedWithoutLosingWordsOrAddingVoices() {
        // One real handoff followed by label churn in the same Hindi sentence.
        val live = listOf(turn(0, 0, 0.0, 5.29), turn(1, 0, 7.44, 7.92), turn(2, 1, 7.92, 8.62),
            turn(3, 0, 8.64, 10.08), turn(4, 1, 10.08, 11.02))
        val stable = live.mapIndexed { i, u -> if (i == 0) u else u.copy(speakerId = "speaker_1", speakerLabel = "Speaker 2") }
        assertEquals(stable, reviewSpeakerChanges(live) { stable })
        assertSame(live, reviewSpeakerChanges(live) { emptyList() })
        assertSame(live, reviewSpeakerChanges(live) { stable.drop(1) })
        assertSame(live, reviewSpeakerChanges(live) { stable + turn(7, 2, 12.0, 14.0) })
        assertSame(live, reviewSpeakerChanges(live) { throw IllegalStateException("Unavailable device") })
    }
}
