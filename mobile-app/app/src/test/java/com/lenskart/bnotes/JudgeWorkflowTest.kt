package com.lenskart.bnotes

import com.lenskart.bnotes.llm.*
import com.lenskart.bnotes.model.*
import com.lenskart.bnotes.verifier.NotesVerifier
import org.junit.Assert.*
import org.junit.Test

class JudgeWorkflowTest {
    private fun notes(vararg lines: String, json: String? = null): MeetingNotes {
        val turns = lines.mapIndexed { index, line ->
            Utterance("u$index", "s", "Sana", line, index * 4.0, index * 4.0 + 3)
        }
        return LiteRtMeetingSummarizer(customBackend = json?.let { result ->
            object : OnDeviceLlmBackend { override fun generate(prompt: String) = result }
        }).summarize("mtg-test", "Review", turns)
    }

    @Test fun aRevisionAffectsOnlyTheLastCommitmentAndDoesNotLeaveAnOldDateInTheTask() {
        val result = notes("Priya will send the budget by Wednesday.",
            "Rahul will deliver the design by Friday.", "Actually, make that Monday.")
        val active = result.actionItems.filter { it.status == EdgeStatus.ACTIVE }
        assertEquals(2, active.size)
        assertEquals("Wednesday", active.single { it.owner == "Priya" }.dueDate)
        val task = active.single { it.owner == "Rahul" }
        assertEquals("Monday", task.dueDate)
        assertFalse(task.task.contains("Friday"))
        assertEquals("u2", task.evidenceUtteranceId)
        assertEquals(1, result.actionItems.count { it.status == EdgeStatus.SUPERSEDED })
    }

    @Test fun neverInventEvidenceEvenIfTheModelGuessedARealTurnId() {
        val result = notes("The showroom lights look fine today.",
            json = """{"summary":"The board approved 900 new stores.","decisions":[{"text":"Purchase a factory","evidenceUtteranceId":"u0"}],"actionItems":[{"task":"Order 80 lenses","owner":"Sana"}]}""")
        assertTrue(result.decisions.isEmpty())
        assertTrue(result.actionItems.isEmpty())
        assertFalse(result.summary.contains("900"))
        assertTrue(result.verifierNotes.isNotEmpty())
    }

    @Test fun aRejectedProposalMustNotBecomeADecision() {
        val result = notes("We decided against shipping the pilot.",
            json = """{"summary":"We approved shipping the pilot.","decisions":[{"text":"We approved shipping the pilot"}]}""")
        assertTrue(result.decisions.isEmpty())
        assertFalse(result.summary.contains("approved"))
    }

    @Test fun noOwnerFromAQuestionOrNegatedCommitment() {
        val result = notes("Priya will not send the budget by Friday.", "Can Rahul deliver the design?")
        assertTrue(result.actionItems.none { it.status == EdgeStatus.ACTIVE })
    }

    @Test fun ownerlessHinglishKeepsDeadline() {
        val result = notes("Koi kal tak client ko final proposal bhej dena.")
        val task = result.actionItems.single()
        assertTrue(task.isOpen)
        assertEquals("kal tak", task.dueDate)
    }
    @Test fun sameTurnUnpunctuatedCorrectionRetainsSpokenNameAndNewDate() {
        val notes = notes("Pria will deliver the design by Friday actually make that Monday")
        val active = notes.actionItems.single { it.status == EdgeStatus.ACTIVE }
        assertEquals("Pria", active.owner)
        assertEquals("Monday", active.dueDate)
        assertEquals("Friday", notes.actionItems.single { it.status == EdgeStatus.SUPERSEDED }.dueDate)
    }
}
