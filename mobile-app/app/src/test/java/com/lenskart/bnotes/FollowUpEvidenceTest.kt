package com.lenskart.bnotes

import com.lenskart.bnotes.llm.LiteRtMeetingSummarizer
import com.lenskart.bnotes.llm.OnDeviceLlmBackend
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.Utterance
import org.junit.Assert.*
import org.junit.Test

class FollowUpEvidenceTest {
    private fun extract(quote: String, task: String, owner: String, due: String = "Friday"): ActionItem {
        val transcript = listOf(
            Utterance("u1", "s1", "Anil", "Priya will send the budget on Friday.", 0.0, 3.0),
            Utterance("u2", "s2", "Priya", quote, 4.0, 8.0)
        )
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String) =
                """{"summary":"Review pending.","actionItems":[{"task":"$task","owner":"$owner","dueDate":"$due","evidenceUtteranceId":"u2"}]}"""
        }
        return LiteRtMeetingSummarizer(customBackend = backend)
            .summarize("meeting", "Review", transcript).actionItems.single { it.evidenceUtteranceId == "u2" && it.task.contains(task.substringAfterLast(" "), ignoreCase = true) }
    }

    @Test fun speakerReportingAnOpenTaskIsNotItsOwner() {
        val item = extract("Someone should check the inventory.", "Check inventory", "Priya")
        assertEquals(ActionItem.OPEN_OWNER, item.owner)
        assertTrue(item.isOpen)
        assertEquals(ActionItem.NO_DATE, item.dueDate)
    }

    @Test fun anUnrelatedDeadlineDoesNotTransfer() {
        val item = extract("I will check the inventory.", "Check inventory", "Priya")
        assertEquals("Priya", item.owner)
        assertEquals(ActionItem.NO_DATE, item.dueDate)
    }

    @Test fun mixedLanguageOpenFollowUpRetainsOnlyItsDeadline() {
        val item = extract("कोई कल तक inventory check कर लो।", "Check inventory", "Anil", "कल तक")
        assertTrue(item.isOpen)
        assertEquals("कल तक", item.dueDate)
    }

    @Test fun mentionedRecipientDoesNotBecomeOwner() {
        val item = extract("We need to send the invoice to Priya.", "Send invoice", "Priya")
        assertTrue(item.isOpen)
    }

    @Test fun aMissedOpenTaskSurvivesAnOtherwiseGoodSummary() {
        val backend = object : OnDeviceLlmBackend {
            override fun generate(prompt: String) =
                """{"summary":"The team approved a pilot.","decisions":[],"actionItems":[]}"""
        }
        val notes = LiteRtMeetingSummarizer(customBackend = backend).summarize("a", "Pilot", listOf(
            Utterance("u1", "s1", "Speaker 1", "We decided to start the pilot.", 0.0, 2.0),
            Utterance("u2", "s2", "Speaker 2", "कोई कल तक inventory check कर लो।", 2.5, 5.0)
        ))
        assertEquals("The team approved a pilot.", notes.summary)
        assertEquals(1, notes.decisions.size)
        val item = notes.actionItems.single()
        assertEquals("कल तक", item.dueDate)
        assertTrue(item.isOpen)
        assertEquals("u2", item.evidenceUtteranceId)
    }

    @Test fun mixedScriptCommitmentIsLinkedToTheSpeaker() {
        val item = extract("Main Friday tak Android build share कर दूंगा", "Share Android build", "Priya")
        assertEquals("Priya", item.owner)
        assertEquals("Friday tak", item.dueDate)
    }

    @Test fun openRequestInSecondSentenceCannotBorrowFirstSentenceOwnerOrDate() {
        val item = extract("I will call Friday. Someone should book the room.", "Book the room", "Priya")
        assertTrue(item.isOpen)
        assertEquals(ActionItem.NO_DATE, item.dueDate)
    }
}
