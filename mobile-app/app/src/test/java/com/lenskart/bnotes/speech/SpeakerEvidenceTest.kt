package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerEvidenceTest {
    private fun span(start: Double, end: Double, id: Int) = DiarizationSpan(start, end, id)

    private fun SpeakerTimeline.label(from: Double, until: Double): String =
        align(Utterance("id", "unmatched", "Unknown", "speech", from, until)).single().speakerId

    @Test fun firstVoiceMustQualifyAcrossChunksAndGetsItsOnsetBack() {
        val evidence = SpeakerEvidence()
        assertTrue(evidence.accept(listOf(span(0.45, 0.72, 7))).isEmpty())
        assertTrue(evidence.accept(listOf(span(0.72, 1.04, 7))).isEmpty())
        val confirmed = evidence.accept(listOf(span(1.04, 1.05, 7)))
        val timeline = SpeakerTimeline().apply { addAll(confirmed) }
        assertEquals("speaker_0", timeline.label(0.45, 0.55))
        assertEquals("speaker_0", timeline.label(1.04, 1.05))
    }

    @Test fun isolatedPulsesCannotAccumulateAcrossPausesOrReserveALabel() {
        val evidence = SpeakerEvidence()
        repeat(20) { i ->
            val at = i * 0.5
            assertTrue(evidence.accept(listOf(span(at, at + 0.08, 9))).isEmpty())
        }
        val timeline = SpeakerTimeline().apply {
            addAll(evidence.accept(listOf(span(10.0, 10.8, 5))))
            addAll(evidence.accept(listOf(span(11.0, 11.9, 9))))
        }
        assertEquals("unmatched", timeline.label(0.0, 0.08))
        assertEquals("speaker_0", timeline.label(10.0, 10.8))
        assertEquals("speaker_1", timeline.label(11.0, 11.9))
    }

    @Test fun overlapAndDuplicateWindowsCannotCreateEvidence() {
        val evidence = SpeakerEvidence()
        val original = span(0.0, 0.32, 1)
        assertTrue(evidence.accept(listOf(original, original, span(0.1, 0.4, 1))).isEmpty())
        assertTrue(evidence.accept(listOf(span(0.1, 0.5, 1))).isEmpty())
        assertTrue(evidence.accept(listOf(span(0.5, 1.5, 1), span(0.5, 1.5, 2))).isEmpty())
        val accepted = evidence.accept(listOf(span(1.5, 1.9, 2)))
        assertTrue(accepted.isEmpty())
    }

    @Test fun silenceAndBriefOverlapAreExcludedFromTotalButDoNotLoseRealSpeech() {
        val evidence = SpeakerEvidence()
        val timeline = SpeakerTimeline()
        timeline.addAll(evidence.accept(listOf(span(0.0, 1.0, 3))))
        val pending = evidence.accept(listOf(
            span(1.0, 1.3, 9), span(1.2, 1.3, 3), span(1.35, 1.74, 9)
        ))
        assertEquals(setOf(3), pending.map { it.rawSpeakerId }.toSet())
        timeline.addAll(pending)
        timeline.addAll(evidence.accept(listOf(span(1.74, 1.75, 9))))
        assertEquals("speaker_1", timeline.label(1.0, 1.19))
        assertEquals("speaker_0", timeline.label(1.2, 1.3))
        assertEquals("unmatched", timeline.label(1.31, 1.34))
        assertEquals("speaker_1", timeline.label(1.35, 1.75))
    }

    @Test fun fullFileAndStreamingAgreeDespiteEarlyGhostsAndOverlappingVoices() {
        val chunks = listOf(
            listOf(span(0.0, 0.03, 1), span(0.1, 0.72, 4)),
            listOf(span(0.72, 1.44, 4), span(0.8, 1.44, 5)),
            listOf(span(1.44, 1.8, 4), span(1.44, 1.8, 5), span(1.84, 2.16, 8)),
            listOf(span(2.16, 2.8, 8), span(2.8, 2.88, 1)),
            listOf(span(2.88, 3.6, 1)),
            listOf(span(3.6, 4.32, 12)),
            listOf(span(4.35, 4.44, 4))
        )
        val gate = SpeakerEvidence()
        val live = SpeakerTimeline()
        for (chunk in chunks) live.addAll(gate.accept(chunk))
        val file = SpeakerTimeline().apply { addAll(SpeakerEvidence().accept(chunks.flatten().reversed())) }
        val ranges = listOf(0.0 to 0.03, 0.1 to 0.72, 0.8 to 1.8, 1.84 to 2.1, 2.8 to 3.6,
            3.6 to 4.32, 4.35 to 4.44)
        val expected = listOf("unmatched", "speaker_0", "speaker_0", "speaker_1", "speaker_2",
            "speaker_3", "speaker_0")
        assertEquals(expected, ranges.map { (a, b) -> live.label(a, b) })
        assertEquals(expected, ranges.map { (a, b) -> file.label(a, b) })
    }

    @Test fun confirmedSpeakersKeepShortRepliesAndSimultaneousActivity() {
        val evidence = SpeakerEvidence()
        evidence.accept(listOf(span(0.0, 1.0, 7), span(1.0, 2.0, 8)))
        val overlap = evidence.accept(listOf(span(8.0, 8.06, 7), span(8.0, 8.06, 8)))
        assertEquals(setOf(7, 8), overlap.map { it.rawSpeakerId }.toSet())
        assertEquals(listOf(span(30.0, 30.08, 8)), evidence.accept(listOf(span(30.0, 30.08, 8))))
    }

    @Test fun malformedScoresCannotSuppressAFollowingVoice() {
        val evidence = SpeakerEvidence()
        val real = span(0.0, 1.0, 4)
        assertEquals(listOf(real), evidence.accept(listOf(span(Double.NaN, 3.0, 1),
            span(0.0, Double.POSITIVE_INFINITY, 2), span(1.0, 0.4, 3), span(0.0, 2.0, -1), real)))
    }

    @Test fun streamingTextFollowsConfirmedSpeakersBeforeAnEndpoint() {
        val timeline = SpeakerTimeline()
        val gate = SpeakerEvidence()
        val words = listOf(TimedWord("Hello", 0.05, 0.3), TimedWord("ठीक", 1.2, 1.6))
        timeline.addAll(gate.accept(listOf(span(0.0, 0.35, 2))))
        assertTrue(timeline.preview("Hello", words.take(1), 0.0, 0.35).isEmpty())
        timeline.addAll(gate.accept(listOf(span(0.35, 1.0, 2), span(0.75, 0.95, 3), span(1.0, 1.9, 5))))
        val live = timeline.preview("Hello ठीक", words, 0.0, 1.9)
        assertEquals(listOf("Speaker 1", "Speaker 2"), live.map { it.speakerLabel })
        assertEquals(listOf("Hello", "ठीक"), live.map { it.text })
        assertTrue(live.none { it.isFinal })
        assertTrue(timeline.preview("another thought", emptyList(), 5.0, 6.0).isEmpty())
    }
}
