package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerTimelineTest {
    private fun turn(start: Double, end: Double, text: String = "hello", id: String = "u") =
        Utterance(id, "speaker_9", "Asha", text, start, end, 0.2f, "auto", true, 0.82f)

    private fun span(start: Double, end: Double, speaker: Int) = DiarizationSpan(start, end, speaker)

    @Test fun liveAndBatchUseFirstAppearanceEvenWhenQueryingInReverse() {
        val first = listOf(span(0.5, 1.0, 17), span(0.0, 0.5, 42))
        val later = listOf(span(1.0, 2.0, 4), span(2.0, 3.0, 42))
        val timeline = SpeakerTimeline()
        timeline.addAll(first)
        val b = turn(0.6, 0.9, id = "b")
        val live = timeline.align(b).single()
        assertEquals("speaker_1", live.speakerId)
        assertEquals("Speaker 2", live.speakerLabel)
        timeline.addAll(later)
        val turns = listOf(b, turn(0.1, 0.3, id = "a"), turn(1.1, 1.9, id = "c"), turn(2.0, 3.0, id = "d"))
        val result = timeline.alignAll(turns)
        assertEquals(live, result.first())
        assertEquals(listOf("speaker_1", "speaker_0", "speaker_2", "speaker_0"), result.map { it.speakerId })
        val batch = SpeakerTimeline().apply { addAll((first + later).reversed()) }
        assertEquals(result, batch.alignAll(turns))
    }

    @Test fun duplicateOverlappingFragmentsAreCountedOnlyOncePerSpeaker() {
        val timeline = SpeakerTimeline()
        timeline.addAll(listOf(span(0.0, 0.4, 9), span(0.7, 1.0, 9), span(0.3, 1.8, 8)))
        timeline.addAll(listOf(span(0.1, 0.9, 9), span(0.0, 0.8, 9), span(0.1, 0.9, 9)))
        assertEquals("speaker_1", timeline.align(turn(0.0, 1.8)).single().speakerId)
        assertEquals("speaker_0", timeline.align(turn(0.45, 0.65)).single().speakerId)
    }

    @Test fun emptyInvalidAndTouchingSpansLeaveUnmatchedSpeechIntact() {
        val timeline = SpeakerTimeline()
        val u = turn(2.0, 3.0)
        assertEquals(listOf(u), timeline.align(u))
        timeline.addAll(listOf(span(Double.NaN, 3.0, 5), span(0.0, Double.POSITIVE_INFINITY, 4),
            span(3.0, 2.0, 6), span(2.0, 2.0, 0), span(1.0, 2.0, 7), span(3.0, 4.0, 8)))
        assertEquals(listOf(u), timeline.align(u))
        assertEquals("speaker_0", timeline.align(turn(1.0, 2.0)).single().speakerId)
    }

    @Test fun oneWordHindiInterruptionSplitsMixedSpeechAndKeepsReplayAndEvidence() {
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(span(10.0, 11.0, 91), span(11.0, 11.25, 5), span(11.25, 13.0, 91)))
        }
        val u = turn(10.0, 13.0, "Budget  ठीक? हाँ! send करो।")
        val words = listOf(
            TimedWord("Budget", 10.1, 10.4), TimedWord("ठीक?", 10.5, 11.0),
            TimedWord("हाँ!", 11.0, 11.25), TimedWord("send", 11.25, 11.9),
            TimedWord("करो।", 12.1, 12.8)
        )
        val parts = timeline.align(u, words)
        assertEquals(listOf("Budget  ठीक?", "हाँ!", "send करो।"), parts.map { it.text })
        assertEquals(listOf("speaker_0", "speaker_1", "speaker_0"), parts.map { it.speakerId })
        assertEquals(listOf(10.0, 11.0, 11.25), parts.map { it.startSec })
        assertEquals(listOf(11.0, 11.25, 13.0), parts.map { it.endSec })
        assertEquals(u.id, parts.first().id)
        assertEquals(3, parts.map { it.id }.toSet().size)
        assertTrue(parts.all { it.confidence == u.confidence && it.rmsBeforeGain == u.rmsBeforeGain &&
            it.languageHint == u.languageHint && it.isFinal == u.isFinal })
        assertEquals(parts, timeline.alignAll(listOf(u), mapOf(u.id to words)))
    }

    @Test fun missingOrUntrustworthyTimingsKeepWholeTextAndUseTotalOverlap() {
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(span(5.0, 6.0, 7), span(6.0, 8.0, 3)))
        }
        val u = turn(5.0, 8.0, "yes नहीं")
        val first = TimedWord("yes", 5.0, 6.0)
        val last = TimedWord("नहीं", 6.0, 7.0)
        val bad = listOf(emptyList(), listOf(first), listOf(first.copy(text = "no"), last),
            listOf(first.copy(startSec = 0.0), last), listOf(first, last.copy(endSec = 8.1)),
            listOf(first.copy(startSec = Double.NaN), last), listOf(first, last.copy(startSec = 5.9)),
            listOf(first, last.copy(endSec = 6.0)), listOf(first, last, last))
        for (words in bad) {
            assertEquals(listOf(u.copy(speakerId = "speaker_1", speakerLabel = "Speaker 2")),
                timeline.align(u, words))
        }
    }

    @Test fun simultaneousSpeechPrefersThePreviousVoiceAndTiesAreDeterministic() {
        val overlaps = listOf(span(0.0, 0.3, 3), span(0.0, 0.3, 8),
            span(0.3, 1.5, 8), span(0.8, 1.5, 3))
        val u = turn(0.0, 1.5, "a b c")
        val words = listOf(TimedWord("a", 0.0, 0.3), TimedWord("b", 0.3, 0.8), TimedWord("c", 0.8, 1.5))
        val timeline = SpeakerTimeline().apply { addAll(overlaps.reversed()) }
        val parts = timeline.align(u, words)
        assertEquals(listOf("a", "b c"), parts.map { it.text })
        assertEquals(listOf("speaker_0", "speaker_1"), parts.map { it.speakerId })
        assertEquals(parts, SpeakerTimeline().apply { addAll(overlaps) }.align(u, words))
    }

    @Test fun uncoveredWordsFollowNearbySpeechWithoutCreatingAThirdSpeaker() {
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(span(0.5, 1.0, 6), span(3.0, 3.5, 2)))
        }
        val u = turn(0.0, 4.0, "a b c d e f")
        val words = listOf(TimedWord("a", 0.0, 0.4), TimedWord("b", 0.5, 1.0),
            TimedWord("c", 1.1, 1.2), TimedWord("d", 2.8, 2.9), TimedWord("e", 3.0, 3.5),
            TimedWord("f", 3.6, 3.9))
        val parts = timeline.align(u, words)
        assertEquals(listOf("a b c", "d e f"), parts.map { it.text })
        assertEquals(listOf("speaker_0", "speaker_1"), parts.map { it.speakerId })
        assertEquals(0.0, parts.first().startSec, 0.0)
        assertEquals(4.0, parts.last().endSec, 0.0)
        assertEquals(parts.first().endSec, parts.last().startSec, 0.0)
        assertTrue(parts.first().endSec in 1.2..2.8)
    }

    @Test fun splittingKeepsExistingEvidenceIdsEvenWhenASourceAlreadyHasADerivedId() {
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(span(0.0, 1.0, 0), span(1.0, 4.0, 1)))
        }
        val u = turn(0.0, 2.0, "hello जी")
        val times = listOf(TimedWord("hello", 0.0, 0.8), TimedWord("जी", 1.1, 1.9))
        val used = timeline.align(u, times).last().id
        val turns = listOf(u, turn(2.0, 4.0, id = used))
        val result = timeline.alignAll(turns, mapOf(u.id to times))
        assertEquals(3, result.map { it.id }.distinct().size)
        assertEquals(u.id, result.first().id)
        assertEquals(used, result.last().id)
        assertEquals(result, timeline.alignAll(turns, mapOf(u.id to times)))
    }

    @Test fun fourHoursOfIncrementalQueriesAlsoAllowSeekingBackToOldTurns() {
        val timeline = SpeakerTimeline()
        repeat(20_000) { step ->
            val start = step * 0.72
            val end = (step + 1) * 0.72
            val speaker = step % 4
            timeline.addAll(listOf(span(start, end, 100 - speaker)))
            assertEquals("speaker_$speaker", timeline.align(turn(start, end)).single().speakerId)
        }
        assertEquals("speaker_1", timeline.align(turn(0.72, 1.44)).single().speakerId)
        assertEquals("speaker_2", timeline.align(turn(7201.44, 7202.16)).single().speakerId)
    }
}
