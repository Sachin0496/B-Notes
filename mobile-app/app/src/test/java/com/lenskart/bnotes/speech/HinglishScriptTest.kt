package com.lenskart.bnotes.speech

import org.junit.Assert.*
import org.junit.Test

class HinglishScriptTest {
    private fun aligned(text: String, from: Int = 0): List<TimedWord> =
        text.split(' ').mapIndexed { i, word ->
            val start = (from + i) * 0.32
            TimedWord(word, start, start + 0.16)
        }

    private fun select(text: String, english: String = "", from: Int = 0): RecognizedText =
        selectHinglishText(RecognizedText(text, aligned(text)),
            if (english.isBlank()) emptyList() else aligned(english, from))

    @Test fun everydayCodeSwitchWorksEvenWhenBothPassesUseTheWrongScript() {
        val text = "मेरे पास यह लैपटॉप है एंड इट्स ए मैकबुक।"
        for (alt in listOf("", "एंड इट्स ए मैकबुक", "and it's a macbook")) {
            val selected = select(text, alt, 5)
            assertEquals("मेरे पास यह laptop है and it's a MacBook.", selected.text)
            assertEquals(aligned(text).map { it.startSec to it.endSec }, selected.words.map { it.startSec to it.endSec })
            assertEquals(selected.text, selected.words.joinToString(" ") { it.text })
        }
    }

    @Test fun handlesDifferentSubjectsProductsAndAnEmbeddedBrand() {
        assertEquals("यह मेरा नया phone है and it's an iPhone",
            select("यह मेरा नया फोन है एंड इट्स अन आईफोन", "it's an Ifon", 6).text)
        assertEquals("क्या आपके पास charger और tablet हैं?",
            select("क्या आपके पास चार्जर और टैबलेट हैं?").text)
        assertEquals("MacBook का charger कल office में रह गया।",
            select("मैकबुक का चार्जर कल ऑफिस में रह गया।").text)
    }

    @Test fun restoresShortSwitchesBetweenHindiWordsRatherThanOnlyWholeClauses() {
        assertEquals("मैंने coffee order की थी लेकिन payment नहीं हुई।",
            select("मैंने कॉफी ऑर्डर की थी लेकिन पेमेंट नहीं हुई।").text)
        assertEquals("पहले online shopping करने का time नहीं था।",
            select("पहले ऑनलाइन शॉपिंग करने का टाइम नहीं था।").text)
        assertEquals("मेरी train नहीं छूटी।", select("मेरी ट्रेन नहीं छूटी।", "Mary train late").text)
    }

    @Test fun functionWordsRequireEnglishContext() {
        for (text in listOf("वन में एक शेर था।", "उसका नाम ए कुमार है।", "मेरे पास बस दो हैं।",
            "वो ही है।", "मैं कल घर पर था।", "मेरे सर में दर्द है।", "रवि ने मना किया था।",
            "कल सुबह साढ़े आठ बजे मिलना।", "राहुल इसे मत भेजना।", "मई में हम दिल्ली जाएंगे।")) {
            assertEquals(text, select(text).text)
        }
        assertEquals("मेरा charger कहाँ है can you find it please?",
            select("मेरा चार्जर कहाँ है कैन यू फाइंड इट प्लीज?").text)
    }

    @Test fun keepsExactDigitsNamesNegationsQuotesAndFusedWords() {
        val label = "“लैपटॉप” का दाम ₹५५,००० है। मीरा बोलीं नहीं, 50,000 तक।"
        assertEquals("“laptop” का दाम ₹५५,००० है। मीरा बोलीं नहीं, 50,000 तक।", select(label).text)
        assertEquals("laptop मेरे पास है", select("laptop मेरे पास है").text)
        assertEquals("मेरा laptop 2026 में भी चलेगा।", select("मेरा laptop 2026 में भी चलेगा।").text)
        assertEquals("वह पासवर्ड123 नहीं था।", select("वह पासवर्ड123 नहीं था।").text)
    }

    @Test fun recognizerConfusionCannotOverrideClearNativeSpelling() {
        assertEquals("मैं कल meeting room book कर दूँगा।",
            select("मैं कल मीटिंग रूम बुक कर दूँगा।", "meting room book car doga", 2).text)
        assertEquals("उन्होंने report नहीं भेजी।",
            select("उन्होंने रिपोर्ट नहीं भेजी।", "Ripport new day", 1).text)
    }

    @Test fun noTimingsStillKeepsTheTranscriptWithoutInventingWordTimes() {
        val original = RecognizedText("मेरे पास एक लैपटॉप है।", emptyList())
        val selected = selectHinglishText(original, aligned("my guess about the laptop"))
        assertEquals("मेरे पास एक laptop है।", selected.text)
        assertTrue(selected.words.isEmpty())
    }

    @Test fun speakerSplitSurvivesScriptChangesAndKeepsTheSameWordBoundaries() {
        val selected = select("मेरे पास लैपटॉप है यह मेरा फोन है")
        val timeline = SpeakerTimeline().apply {
            addAll(listOf(DiarizationSpan(0.0, 1.2, 2), DiarizationSpan(1.2, 2.6, 5)))
        }
        val parts = timeline.preview(selected.text, selected.words, 0.0, 2.6)
        assertEquals(listOf("मेरे पास laptop है", "यह मेरा phone है"), parts.map { it.text })
        assertEquals(2, parts.map { it.speakerId }.distinct().size)
    }

    @Test fun alternateCannotDropOrInsertNegationEvenInAnOtherwiseConvincingClause() {
        assertEquals("मेरी train लेट है, please don't wait for me",
            select("मेरी ट्रेन लेट है, प्लीज डोंट वेट फॉर मी", "plint wait for me", 4).text)
        assertEquals("please send the report",
            select("प्लीज सेंड द रिपोर्ट", "please don't send the report").text)
        assertEquals("please don't send the report",
            select("प्लीज डोंट सेंड द रिपोर्ट", "please send the report").text)
    }

    @Test fun contextDoesNotSpillOverPunctuationAndLongPauses() {
        assertEquals("वो आई। laptop मेरा है।", select("वो आई। लैपटॉप मेरा है।").text)
        assertEquals("मैं अभी आई हूँ।", select("मैं अभी आई हूँ।").text)
        assertEquals("वो काफी देर से घर के पास है।", select("वो काफी देर से घर के पास है।").text)
        val words = listOf(TimedWord("कैन", .2, .4), TimedWord("यू", 2.3, 2.5), TimedWord("सिंह", 2.6, 2.9))
        val original = RecognizedText("कैन यू सिंह", words)
        assertEquals(original, selectHinglishText(original, emptyList()))
    }

    @Test fun latinAlternativesCannotTurnHindiPossessivesAndQuantitiesIntoNames() {
        assertEquals("मेरी train आ गई", select("मेरी ट्रेन आ गई", "Mary train a guy").text)
        assertEquals("उसकी flight है", select("उसकी फ्लाइट है", "Usky flight hey").text)
        assertEquals("मेरे पास तीन card हैं", select("मेरे पास तीन कार्ड हैं", "mere pass teen card hand").text)
        assertEquals("कल team की meeting है", select("कल टीम की मीटिंग है", "call team key meeting hey").text)
        assertEquals("आज morning flight आई थी", select("आज मॉर्निंग फ्लाइट आई थी").text)
    }

    @Test fun preservesQuotedTermsWithAnAlignedSecondPass() {
        assertEquals("मेरा “laptop” ठीक है।", select("मेरा “लैपटॉप” ठीक है।", "laptop", 1).text)
        assertEquals("“meeting” है, “report” भेजना।",
            select("“मीटिंग” है, “रिपोर्ट” भेजना।", "meeting hey report", 0).text)
    }

    @Test fun doesNotRequireVocabularyEntriesForNewAlignedEnglishWords() {
        val selected = select("यह पॉडकास्ट और टेलिस्कोप दोनों हैं", "podcast or telescope", 1)
        assertEquals("यह podcast और telescope दोनों हैं", selected.text)
        assertEquals("नया nebula 17 चल रहा है", select("नया nebula 17 चल रहा है").text)
    }

    @Test fun missingTimingsAndNuktaVariantsRemainReadable() {
        val untimed = RecognizedText("मेरा  फ़ोन,  ऑफ़िस में है।", emptyList())
        assertEquals("मेरा  phone,  office में है।", selectHinglishText(untimed, emptyList()).text)
        assertEquals("यह काफी है।", select("यह काफी है।").text)
        assertEquals("यह काफ़ी है।", select("यह काफ़ी है।").text)
    }

    @Test fun unconfirmedNegationCannotLeaveAnAffirmativeSentenceFragment() {
        val original = "प्लीज सेंड मी द फाइनल रिपोर्ट"
        val prefix = "please send me the final report"
        assertEquals(prefix, select(original, "$prefix I will not approve it").text)
        assertEquals("$prefix I will call you.", select(original,
            "$prefix I will call you. We should not approve it").text)
    }
}
