package com.lenskart.bnotes.speech

import com.lenskart.bnotes.speech.SpeechLanguage.ENGLISH
import com.lenskart.bnotes.speech.SpeechLanguage.HINDI
import com.lenskart.bnotes.speech.SpeechLanguage.HINGLISH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptFilterTest {
    @Test fun retainsOriginalSpellingMarksNumbersAndPunctuation() {
        val mixed = "मैं क़ीमत ₹१,२३० बताऊँगी।  René का B-Notes v2.1 है।"
        for (mode in listOf(HINDI, HINGLISH)) {
            assertEquals(mixed, mode.displayText(" $mixed "))
            assertEquals("क्‍षेत्र", mode.displayText("क्‍षेत्र"))
        }
        val english = "Rene\u0301’s 3:45 check-in, OK?"
        assertEquals(english, ENGLISH.displayText(english))
        assertEquals("2026", ENGLISH.displayText("2026"))
        assertEquals("Order ३ pens", ENGLISH.displayText("Order ३ pens"))
        assertEquals("Kal tak bhej dena.", HINGLISH.displayText("Kal tak bhej dena."))
    }

    @Test fun unrelatedPiecesCannotEraseAnOtherwiseGoodPartialOrFuseNumbers() {
        assertEquals("मैं Friday तक भेजूँगी।", HINGLISH.displayText("中 मैं Friday 회 तक भेजूँगी।"))
        assertEquals("Send it, please.", ENGLISH.displayText("Send 中 it𠀀, please."))
        assertEquals("दो 10 20 बजे", HINGLISH.displayText("दो 10中20 बजे"))
        assertEquals("Ready now", ENGLISH.displayText("Ready نِ now"))
        assertEquals("हाँ", HINGLISH.displayText("中。 हाँ"))
        assertEquals("Hello", HINGLISH.displayText("<hi-IN><unk> Hello<blk>"))
        assertFalse(ENGLISH.accepts("Send 中 it"))
    }

    @Test fun rejectsNoiseAndUnrelatedOutputWithIncidentalDigitsOrAnEnglishAcronym() {
        for (text in listOf("", "…! ₹", "्ि", "中", "회의 123", "これは会議です API", "𠀀 42",
            "[noise]", "[BLANK_AUDIO]", "<unk> (music)", "<hi-IN><blk>", "♪ �")) {
            assertEquals(text, "", HINGLISH.displayText(text))
        }
        assertEquals("Please play music.", ENGLISH.displayText("[noise] Please play music."))
        assertEquals("", ENGLISH.displayText("We should नहीं ship."))
        assertFalse(ENGLISH.accepts("हिन्दी"))
    }

    @Test fun aSplitDecoderTagCannotReceiveTheFirstWordTimestamp() {
        val words = timedWords("हाँ", arrayOf("<hi", "-IN>", "म", "中", "▁हाँ"),
            floatArrayOf(.1f, .2f, .3f, .4f, .5f), 1.0, 2.0, HINGLISH)
        assertTrue(words.isEmpty()) // The extra supported letter must still invalidate the match.
        val filtered = timedWords("हाँ", arrayOf("<hi", "-IN>", "中", "▁हाँ"),
            floatArrayOf(.1f, .2f, .3f, .5f), 1.0, 2.0, HINGLISH)
        assertEquals(1.5, filtered.single().startSec, 1e-6)
    }

    @Test fun removedPiecesNeverMoveRetainedWordsOntoAnotherSpeakersClock() {
        val tokens = arrayOf("▁中", "▁भेज", "ो", " ▁회", "▁Friday", "中", "!", "▁please")
        val times = floatArrayOf(.1f, .4f, .5f, .9f, 1.2f, 1.7f, 1.8f, 2f)
        val words = timedWords("भेजो Friday! please", tokens, times, 5.0, 8.0, HINGLISH)
        assertEquals(listOf("भेजो", "Friday!", "please"), words.map { it.text })
        assertEquals(5.4, words[0].startSec, 1e-6)
        assertEquals(5.66, words[0].endSec, 1e-6)
        assertEquals(6.2, words[1].startSec, 1e-6)
        assertEquals(6.36, words[1].endSec, 1e-6)
        assertEquals(7.0, words[2].startSec, 1e-6)
        assertTrue(timedWords("भेजो Monday! please", tokens, times, 5.0, 8.0, HINGLISH).isEmpty())
        times[3] = Float.NaN
        assertTrue(timedWords("भेजो Friday! please", tokens, times, 5.0, 8.0, HINGLISH).isEmpty())
    }
}
