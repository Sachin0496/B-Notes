package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance
import org.junit.Assert.*
import org.junit.Test

class AsrTimingTest {
    @Test fun endpointKeepsLookaheadAndQuietAudioOnTheRecordingClock() {
        val pcm = AsrAudioWindow()
        val frame = FloatArray(1600) { 0.0001f }
        repeat(69) { pcm.append(frame) }
        repeat(12) { pcm.decoded() }
        assertEquals(107_520, pcm.decodedSize)
        pcm.commit()
        assertEquals(107_520L, pcm.startSample)
        assertEquals(2880, pcm.size)
        assertArrayEquals(FloatArray(2880) { 0.0001f }, pcm.samples.copyOf(pcm.size), 0f)
        repeat(56) { pcm.append(frame) }
        repeat(10) { pcm.decoded() }
        pcm.commit()
        assertEquals(197_120L, pcm.startSample)
        assertEquals(2880, pcm.size)
        pcm.reset()
        assertEquals(0L, pcm.startSample)
        assertEquals(0, pcm.size)
        assertEquals(0, pcm.decodedSize)
    }

    @Test fun groupsCodeSwitchedPiecesAndPunctuationAtTheActualDecoderOffset() {
        val words = timedWords(
            "मैं Friday तक।  Send it!",
            arrayOf(" मैं", " ", "F", "ri", "day", "▁त", "क", "।", " ", " Send", " it", "!"),
            floatArrayOf(.8f, 1f, 1.04f, 1.04f, 1.2f, 1.36f, 1.44f, 1.6f, 1.7f, 1.84f, 2f, 2.32f),
            6.72, 9.0
        )
        assertEquals(listOf("मैं", "Friday", "तक।", "Send", "it!"), words.map { it.text })
        assertEquals(7.52, words.first().startSec, 1e-6)
        assertEquals(7.76, words[1].startSec, 1e-6)
        assertEquals(8.88, words.last().endSec, 1e-6)
        assertTrue(words.zipWithNext().all { (a, b) -> a.endSec <= b.startSec })
    }

    @Test fun delayedHindiPunctuationDoesNotAssignTheLastWordToTheNextSpeaker() {
        // Observed RNN-T emissions from a quiet voice followed by a short pause and a new voice.
        val text = "बुक कर लो।  मेन फ्राइडे"
        val words = timedWords(text,
            arrayOf(" ब", "ु", "क", " कर", " ", "ल", "ो", "।", " ", " ", "म", "े", "न", " ", "फ", "्र", "ाइ", "ड", "े"),
            floatArrayOf(8.64f, 8.64f, 8.88f, 9.04f, 9.12f, 9.12f, 9.20f, 9.52f, 9.52f, 9.68f,
                9.68f, 9.68f, 9.84f, 10f, 10f, 10f, 10.08f, 10.24f, 10.24f), 0.0, 10.5)
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(DiarizationSpan(5.59, 9.20, 1), DiarizationSpan(9.46, 14.39, 2)))
        }
        val turn = Utterance("u", "speaker_0", "Speaker 1", text, 8.4, 10.5)
        val parts = timeline.align(turn, words)
        assertEquals(listOf("बुक कर लो।", "मेन फ्राइडे"), parts.map { it.text })
        assertEquals(listOf("speaker_0", "speaker_1"), parts.map { it.speakerId })
        // The vowel mark at 9.20 is spoken. The delayed danda at 9.52 is only text.
        assertEquals(9.36, words[2].endSec, 1e-6)
        assertEquals(9.52, parts.first().endSec, 1e-6)
        assertEquals(parts.first().endSec, parts.last().startSec, 0.0)
    }

    @Test fun punctuationKeepsItsSpellingWithoutExtendingAShortReply() {
        val words = timedWords("go?  Yes!”  भेजो.",
            arrayOf("go", "?", " Yes", "!", "”", " भेज", "ो."),
            floatArrayOf(0.1f, 0.42f, 0.6f, 0.89f, 0.96f, 1.0f, 1.2f), 0.0, 2.0)
        assertEquals(listOf("go?", "Yes!”", "भेजो."), words.map { it.text })
        assertEquals(0.26, words[0].endSec, 1e-6)
        assertEquals(0.76, words[1].endSec, 1e-6)
        assertEquals(1.36, words[2].endSec, 1e-6)
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(DiarizationSpan(0.0, 0.5, 3), DiarizationSpan(0.5, 0.70, 5),
                DiarizationSpan(0.70, 1.4, 3)))
        }
        val turn = Utterance("u", "speaker_0", "Speaker 1", "go?  Yes!”  भेजो.", 0.0, 1.5)
        assertEquals(listOf("speaker_0", "speaker_1", "speaker_0"), timeline.align(turn, words).map { it.speakerId })
    }

    @Test fun simultaneousAndLateEmissionsStayOrderedWithinUnpaddedAudio() {
        val words = timedWords(
            "अ ब c d", arrayOf(" अ", " ब", " c", " d"),
            floatArrayOf(.08f, .08f, .56f, .8f), 12.32, 12.77
        )
        assertEquals(4, words.size)
        assertTrue(words.all { it.startSec >= 12.32 && it.endSec <= 12.77 && it.endSec > it.startSec })
        assertTrue(words.zipWithNext().all { (a,b) -> a.endSec <= b.startSec })
    }

    @Test fun invalidNativeTimingNeverReturnsAPartialTranscript() {
        for (times in listOf(floatArrayOf(), floatArrayOf(.1f), floatArrayOf(.1f, Float.NaN),
            floatArrayOf(.2f, .1f), floatArrayOf(-.1f, .2f))) {
            assertTrue(timedWords("a b", arrayOf(" a"," b"), times, 2.0, 3.0).isEmpty())
        }
        assertTrue(timedWords("a b", arrayOf(" a"," z"), floatArrayOf(.1f,.2f), 2.0, 3.0).isEmpty())
    }
}
