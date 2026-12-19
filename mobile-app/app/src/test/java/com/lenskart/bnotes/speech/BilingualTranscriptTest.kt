package com.lenskart.bnotes.speech

import org.junit.Assert.*
import org.junit.Test

class BilingualTranscriptTest {
    private fun words(text: String, vararg start: Double): List<TimedWord> =
        text.split(' ').also { require(it.size == start.size) }.mapIndexed { i, value ->
            TimedWord(value, start[i], minOf(start[i] + .16, start.getOrNull(i + 1) ?: Double.MAX_VALUE))
        }

    @Test fun keepsUninterruptedHindiAndReplacesOnlyTheAlignedEnglishClause() {
        val primary = words("पूरा करना है, प्लीज सेंड मी द फाइनल रिपोर्ट बाय फ्राइडे",
            1.6, 2.0, 2.24, 2.56, 2.96, 3.36, 3.52, 3.68, 4.0, 4.48, 4.80)
        val second = words("Please send me the final report by Friday",
            2.56, 2.96, 3.36, 3.52, 3.68, 4.0, 4.56, 4.80)
        val merged = mergeHinglish(primary, second)
        assertEquals("पूरा करना है, Please send me the final report by Friday", merged.joinToString(" ") { it.text })
        assertEquals(primary.map { it.startSec to it.endSec }, merged.map { it.startSec to it.endSec })
    }

    @Test fun restoresEnglishAfterHindiWithoutAcceptingAnEnglishGuessForAHindiVerb() {
        val auto = words("बिल्ड शेयर कर दूंगा। समवन शुड चेक द बैटरी", 2.24, 2.48, 2.72, 2.88, 3.68, 4.08, 4.24, 4.48, 4.56)
        val alt = words("build share doga someone should check the battery", 2.24, 2.48, 2.88, 3.76, 4.08, 4.24, 4.48, 4.56)
        assertEquals("build share कर दूंगा। someone should check the battery",
            mergeHinglish(auto, alt).joinToString(" ") { it.text })
    }

    @Test fun retainsHindiConnectivesAndNamesBetweenIndependentEnglishWords() {
        val auto = words("आज क्लाइंट के साथ बजट और प्रोजेक्ट टाइमलाइन डिस्कस करनी है",
            .56, .80, 1.28, 1.44, 1.76, 2.16, 2.32, 2.88, 3.36, 3.76, 4.08)
        val alt = words("A client start budget or project timeline discuss", .56, .88, 1.36, 1.76, 2.24, 2.32, 2.88, 3.36)
        assertEquals("आज client के साथ budget और project timeline discuss करनी है",
            mergeHinglish(auto, alt).joinToString(" ") { it.text })
    }

    @Test fun doesNotTurnOrdinaryHindiIntoEnglishOrOverwriteNamesNumbersOrExistingLatin() {
        val auto = words("मैं कल तक नहीं भेज रहा Sachin 15 दिल्ली भेजो।", .32, .48, .64, .80, 1.12, 1.28, 1.60, 1.84, 2.08, 2.48)
        val alt = words("May call tuck new page row Section 50 daily page", .32, .48, .64, .80, 1.12, 1.28, 1.60, 1.84, 2.08, 2.48)
        assertEquals(auto, mergeHinglish(auto, alt))
        assertEquals(auto, mergeHinglish(auto, emptyList()))
        assertEquals(emptyList<TimedWord>(), mergeHinglish(emptyList(), alt))
    }

    @Test fun ignoresMisalignedOrUnconvincingWordsAndPreservesOriginalPunctuation() {
        val auto = words("द फाइनल रिपोर्ट।", 11.0, 11.24, 11.6)
        assertEquals(auto, mergeHinglish(auto, words("the final report", 0.0, .24, .60)))
        assertEquals(auto, mergeHinglish(auto, words("something else entirely", 11.0, 11.24, 11.6)))
        assertEquals("the final report.", mergeHinglish(auto, words("the final report", 11.0, 11.24, 11.6))
            .joinToString(" ") { it.text })
    }

    @Test fun recognizerCanKeepWritingEnglishWhenAutoStopsMidSentence() {
        val auto = words("चलो वी डिसाइडिड टू लॉन्च द ऑफलाइन पिल्ट नेक्स्ट वीक इवन",
            3.60, 4.24, 4.32, 4.64, 4.8, 5.04, 5.12, 5.68, 6.16, 6.48, 7.04)
        val en = words("We decided to launch the offline pilot next week. I will send the final budget by Friday",
            4.24, 4.32, 4.64, 4.8, 5.04, 5.12, 5.68, 6.16, 6.4, 7.04, 7.20, 7.36, 7.68, 7.92, 8.08, 8.48, 8.72)
        val result = mergeHinglish(auto, en)
        assertEquals("चलो We decided to launch the offline pilot next week. I will send the final budget by Friday",
            result.joinToString(" ") { it.text })
        assertTrue(result.zipWithNext().all { (a, b) -> a.endSec <= b.startSec })
        assertEquals(en.last().endSec, result.last().endSec, 0.0)
    }

    @Test fun ignoresAnUnrelatedExtraPhraseFromTheOtherDecoder() {
        val auto = words("कल तक नहीं", .32, .64, .96)
        val alt = words("call the man I will pay by Friday", .32, .64, .96, 1.28, 1.44, 1.6, 1.92, 2.24)
        assertEquals(auto, mergeHinglish(auto, alt))
    }

    @Test fun leadInIsRemovedOnceWithoutMovingTheRecordingClock() {
        val audio = AsrAudioWindow(initialPadding = 5120)
        audio.append(FloatArray(10000) { it.toFloat() })
        audio.decoded()
        assertEquals(3840, audio.decodedSize)
        assertEquals(5120, audio.leadingSamples)
        audio.commit()
        assertEquals(0, audio.leadingSamples)
        assertEquals(3840L, audio.startSample)
        assertEquals(3840f, audio.samples.first(), 0f)
        audio.append(FloatArray(5000))
        audio.decoded()
        assertEquals(8960, audio.decodedSize)
        audio.commit()
        assertEquals(12800L, audio.startSample)
        audio.reset()
        assertEquals(5120, audio.leadingSamples)
        assertEquals(0L, audio.startSample)
    }

    @Test fun lateActivationReplaysAtMostFourStepsAndDoesNotShiftTheWords() {
        val pcm = AsrAudioWindow(initialPadding = 5120)
        repeat(5) { pcm.append(FloatArray(8960)); pcm.decoded() }
        assertEquals(3840, pcm.englishOffset)
        val words = recognizedText(SpeechLanguage.HINGLISH, "Hello", arrayOf(" Hello"), floatArrayOf(.4f),
            2.0, 5.0, pcm.englishOffset, floatArrayOf(-.28f)).words
        assertEquals(2.64, words.single().startSec, 1e-5)
        assertEquals(-.28f, words.single().logProbability!!, 1e-5f)
        pcm.reset()
        assertEquals(-5120, pcm.englishOffset)
        val start = recognizedText(SpeechLanguage.HINGLISH, "आज अभी", arrayOf(" आज", " अभी"),
            floatArrayOf(.16f, .72f), 0.0, .8, pcm.englishOffset)
        assertEquals(0.0, start.words.first().startSec, 0.0)
        assertEquals(.40, start.words.last().startSec, 1e-5)
    }

    @Test fun keepsEnglishThatBeganWhileAutoHadStoppedEmittingWords() {
        val original = words("बात की थी सेंड मी द फाइनल रिपोर्ट", 1.44, 1.68, 1.92, 3.04, 3.2, 3.44, 3.6, 3.84)
        val second = words("Please send me the final report", 2.48, 3.04, 3.2, 3.36, 3.6, 3.84)
        val merged = mergeHinglish(original, second)
        assertEquals("बात की थी Please send me the final report", merged.joinToString(" ") { it.text })
        assertEquals(2.48, merged[3].startSec, 0.0)
    }

    @Test fun unconvincingSpellingCannotRewriteAnIsolatedLoanword() {
        val auto = words("कल रिपोर्ट भेज देना", .32, .64, .96, 1.2)
        val en = listOf(TimedWord("Ripport", .64, .8, -1.4f))
        assertEquals(auto, mergeHinglish(auto, en))
    }

    @Test fun waitForOngoingEnglishUnlessTurnIsFull() {
        assertFalse(endSpeechTurn(true, true, 100000))
        assertFalse(endSpeechTurn(false, false, 100000))
        assertTrue(endSpeechTurn(true, false, 100000))
        assertTrue(endSpeechTurn(false, true, AsrAudioWindow.MAX_TURN_SAMPLES))
    }

    @Test fun offsetCannotHideMalformedModelTimestamps() {
        for ((times, offset) in listOf(floatArrayOf(.24f, .08f) to -5120, floatArrayOf(-.1f, .2f) to 8960)) {
            val text = recognizedText(SpeechLanguage.HINGLISH, "one two", arrayOf(" one", " two"),
                times, 0.0, 1.0, offset)
            assertEquals("one two", text.text)
            assertTrue(text.words.isEmpty())
        }
    }

    @Test fun leadingEnglishGuessNeverInsertsANegation() {
        val auto = words("वो सेंड मी द फाइनल रिपोर्ट", 1.92, 3.04, 3.2, 3.44, 3.6, 3.84)
        val en = words("not send me the final report", 2.48, 3.04, 3.2, 3.36, 3.6, 3.84)
        assertEquals("वो send me the final report", mergeHinglish(auto, en).joinToString(" ") { it.text })
    }

    @Test fun longerContinuationKeepsAllPreviouslyValidatedWords() {
        val auto = words("प्लीज सेंड मी द फाइनल रिपोर्ट", .0, .32, .64, .96, 1.28, 1.6)
        val en = words("Please send me the final report and the update from the last meeting so we can decide on a time",
            .0, .32, .64, .96, 1.28, 1.6, 1.92, 2.24, 2.56, 3.04, 3.36, 3.68, 4.0, 4.48, 4.80, 5.12, 5.44, 5.92, 6.24, 6.56)
        val first = mergeHinglish(auto, en.take(14))
        val second = mergeHinglish(auto, en)
        assertEquals(en.take(14).map { it.text }, first.map { it.text })
        assertEquals(first, second.take(first.size))
        assertEquals(en.map { it.text }, second.map { it.text })
    }

    @Test fun shortEnglishQuestionAndNameSurviveAChangeOfScript() {
        val auto = words("हेलो हाउ आर यू", .40, .72, 1.04, 1.36)
        val en = words("Hello how are you?", .40, .72, 1.04, 1.36)
        assertEquals("Hello how are you?", mergeHinglish(auto, en).joinToString(" ") { it.text })
        val name = words("आई एम सचिन", .32, .64, .96)
        val spelled = words("I am Sachin", .32, .64, .96)
        assertEquals("I am Sachin", mergeHinglish(name, spelled).joinToString(" ") { it.text })
    }

    @Test fun clauseAfterCommaDoesNotOverwritePrecedingName() {
        val original = words("सचिन, वी नीड टू कैंसिल द बुकिंग", .40, .96, 1.04, 1.36, 1.68, 1.92, 2.08)
        val other = words("sin, we need to cancel the booking", .40, .96, 1.04, 1.36, 1.68, 1.92, 2.08)
        assertEquals("सचिन, we need to cancel the booking", mergeHinglish(original, other).joinToString(" ") { it.text })
    }
}
