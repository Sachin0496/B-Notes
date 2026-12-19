package com.lenskart.bnotes.llm

import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.MeetingNotes

/** Conservative, independent check of the model's prose against the actual words.
 * A rejected sentence is never used as evidence for a task. */
internal class SummaryEvidence(notes: MeetingNotes) {
    private val words = Regex("""[\p{L}\p{M}\p{N}]+""")
    private val ignored = setOf("the", "for", "are", "was", "had", "has", "our", "team", "and",
        "they", "will", "that", "this", "with", "from", "have", "were", "would", "meeting",
        "approved", "approval", "decided", "agreed", "discussed", "confirmed", "finalized")
    private fun tokens(text: String) = words.findAll(text.lowercase()).map { it.value }
        .filter { (it.length > 2 || it.any(Char::isDigit)) && it !in ignored }.toSet()
    private val facts = notes.utterances.flatMap { tokens(it.text) + tokens(it.speakerLabel) }.toSet()
    private val rejected = (notes.droppedIdeas + notes.decisions.filter { it.status != EdgeStatus.ACTIVE })
        .map { tokens(it.text) }
    private val uncertain = Regex("""(?i)\b(?:drop(?:ped)?|reject(?:ed)?|against|not|cancel(?:led)?|defer(?:red)?)\b|नहीं|रद्द""")
    private val affirmative = Regex("""(?i)\b(?:approved|decided|agreed|confirmed|will|finalized|accepted)\b""")
    private val dates = setOf("monday","tuesday","wednesday","thursday","friday","saturday","sunday",
        "today","tomorrow","कल","आज","सोमवार","मंगलवार","बुधवार","गुरुवार","शुक्रवार","शनिवार","रविवार")

    fun supports(sentence: String): Boolean {
        val claim = tokens(sentence)
        if (claim.isEmpty() || claim.none { it in facts }) return false
        if (claim.any { (it.any(Char::isDigit) || it in dates) && it !in facts }) return false
        if (affirmative.containsMatchIn(sentence) && !uncertain.containsMatchIn(sentence) &&
            rejected.any { it.intersect(claim).size * 2 >= claim.size }) return false
        return claim.count { it in facts } * 2 >= claim.size
    }
}
