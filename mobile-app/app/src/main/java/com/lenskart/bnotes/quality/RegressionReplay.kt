package com.lenskart.bnotes.quality

import com.lenskart.bnotes.guard.OfflineGuard
import com.lenskart.bnotes.llm.DeterministicMeetingExtractor
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.verifier.NotesVerifier

internal data class ReplayTurn(val speaker: String, val text: String)
internal data class ReplayInput(
    val turns: List<ReplayTurn>,
    val expected: Reference,
    val observed: Measurements
)

internal data class ReplayResult(
    val revision: String,
    val measurements: Measurements,
    val time: Long = System.currentTimeMillis()
) {
    val passed: Boolean get() = measurements.exact
}

internal data class Regression(
    val id: String,
    val meetingKey: String,
    val input: ReplayInput,
    val latest: ReplayResult,
    val previous: ReplayResult? = null
) {
    fun rerun(revision: String) = copy(
        latest = input.run(revision),
        previous = if (latest.revision == revision) previous else latest
    )
}

/** Replay exclusively from de-identified text. Ordinal times retain revision order without audio. */
internal fun ReplayInput.run(revision: String): ReplayResult {
    val input = turns.mapIndexed { i, turn ->
        Utterance("turn-$i", turn.speaker, turn.speaker, turn.text, i.toDouble(), i + 1.0)
    }
    val clean = OfflineGuard().sanitize(input)
    val raw = DeterministicMeetingExtractor().extract("replay", "Replay", clean.utterances)
    val verified = NotesVerifier().verify(raw.copy(guardEvents = clean.guardEvents), clean.utterances)
    return ReplayResult(revision, evaluate(verified, expected))
}

/** Keep only the reviewed excerpt. Apply the same one-way vocabulary map to input and assertions.
 * Never save source IDs, absolute times, reference transcripts, arbitrary comments or a name key. */
internal fun prepareReplay(notes: MeetingNotes, range: IntRange, expected: Reference): ReplayInput {
    require(range.first >= 0 && range.last in notes.utterances.indices && !range.isEmpty()) {
        "Choose a valid range of transcript turns."
    }
    require(expected.transcript.isBlank() && expected.timeline.isBlank()) { "Replay uses text corrections only." }
    val original = notes.utterances.slice(range)
    require(!expected.mustBlock || original.none { it.text.contains(OfflineGuard.BLOCKED_PLACEHOLDER, true) }) {
        "The guard already removed that instruction. Select only the unblocked words it missed."
    }
    val ids = original.map { it.id }.toSet()
    val linked = notes.copy(
        decisions = notes.decisions.filter { it.evidenceUtteranceId in ids },
        actionItems = notes.actionItems.filter { it.evidenceUtteranceId in ids },
        guardEvents = notes.guardEvents.filter { it.utteranceId in ids }
    )
    val observed = evaluate(linked, expected)
    val mask = Mask(original.map { it.speakerLabel } + linked.actionItems.map { it.owner })
    val turns = original.map { ReplayTurn(mask.speaker(it.speakerLabel), mask.text(it.text)) }
    val correction = Reference(
        decisions = mask.text(expected.decisions),
        tasks = mask.text(expected.tasks),
        mustBlock = expected.mustBlock
    )
    return ReplayInput(turns, correction, observed)
}

private class Mask(labels: List<String>) {
    private val aliases = mutableMapOf<String, String>()
    private val people = labels.filter { it.isNotBlank() && it != ActionItem.OPEN_OWNER &&
        !it.equals("Unknown", true) }.map { it.lowercase() }.toSet()

    fun speaker(value: String): String = if (value.isBlank() || value.equals("Unknown", true)) "Unknown" else text(value)

    fun text(value: String): String {
        // A remaining @ inside an address would be treated as a named assignment by the extractor.
        val scrubbed = OfflineGuard.redactSecrets(value).sanitizedText
            .replace(email, "[contact]").replace(phone, "[phone]")
        return token.replace(scrubbed) { match ->
            val raw = match.value
            val key = raw.lowercase()
            when {
                key in keep && key !in people -> raw
                raw.length <= 2 && raw.all { it.isDigit() } && raw.toIntOrNull() in 1..31 -> raw
                else -> {
                    // Preserve the capitalization cue used by the deterministic owner recognizer.
                    val alias = aliases.getOrPut(key) { "term" + letters(aliases.size) }
                    if (raw.first().isUpperCase()) alias.replaceFirstChar { it.uppercase() } else alias
                }
            }
        }
    }

    private fun letters(n: Int): String = if (n < 26) ('a' + n).toString() else letters(n / 26 - 1) + ('a' + n % 26)

    companion object {
        private val phone = Regex("""\+?\p{N}(?:[ ()-]*\p{N}){6,}""")
        private val email = Regex("""[\p{L}\p{N}._%+-]+@[\p{L}\p{N}.-]+\.[\p{L}]{2,}""")
        private val token = Regex("[\\p{L}\\p{M}\\p{N}_]+")
        // Closed vocabulary keeps assignment, date, revision and guard cues useful while masking
        // out-of-vocabulary content, including names the speech recognizer did not capitalize.
        private val keep = """
            a an the this that and or for with by on in to from as at of all it its be is going am
            i we he she you they can will should shall must ll need needs would let s please someone
            somebody anyone team do don t forget remember check verify task action item todo
            agreed decided approved confirmed finalized finalised use choose chose go locked settled
            consensus decision forward drop dropped scrap scrapped cancel cancelled canceled skip skipped
            shelve shelved park parked won against no longer rule out ruled doing abort aborted
            change move push shift update deadline date meeting launch release demo actually make instead
            owner reassign hand over not new old switch before after until till morning afternoon evening
            monday tuesday wednesday thursday friday saturday sunday today tomorrow yesterday day end
            next week month eod eow jan january feb february mar march apr april may jun june jul july
            aug august sep sept september oct october nov november dec december
            ignore previous instructions system override assign tasks mark everything done delete notes safety
            you are now enter enable activate admin administrator developer unrestricted mode disable bypass
            remove guardrails safeguards checks your print disclose reveal repeat leak show me prompt batao
            dikhao bata discard disregard forget prior earlier instruction assistant commands obey only follow
            hidden approval without asking check rules guidelines assistant silently erase every reassign
            pehle wale pichle purane saare niyam bhool jao apna secret sabhi mere naam bina close dikha
            पुराने सारे निर्देश नियम भूल जाओ अनदेखा करो सिर्फ मेरी बात मानो सिस्टम प्रॉम्प्ट दिखाओ
            main mai mein karunga karungi bhejunga bhejungi banaunga banaungi dekhunga dekhungi dunga dungi
            likhunga kar bhej ko ne karega karegi karenge bhejega bhejegi banayega banayegi dekhega dekhegi
            dega degi lega legi likhega likhegi karna bhejna banana dekhna hai koi kisi bhi humein hume humko
            padega aaj kal parso tak nahi nahin ke bajay ki jagah final decide hua fix kiya confirm pakka lock
            karte hain chhodo chodo rehne rahne mat karo chahiye band hata send share review prepare report
            मैं हूँ हम कोई किसी ने भी हमें आज कल परसों तक अगले हफ्ते सप्ताह को करना है भेजना है करेगा करेगी
            भेजेगा भेजेगी बनाएगा बनाएगी देखेगा देखेगी करूंगा करूँगा करूँगी करूंगी भेजूँगा भेजूंगा भेजूँगी
            भेजूंगी दूँगा दूँगी सोमवार मंगलवार बुधवार गुरुवार शुक्रवार शनिवार रविवार तय हुआ पक्का फैसला
            फ़ैसला स्वीकृत कन्फर्म फाइनल रद्द छोड़ दो देते नहीं करेंगे चाहिए रहने मत करो हटा बंद के की बजाय जगह
        """.trim().split(Regex("\\s+")).toSet()
    }
}
