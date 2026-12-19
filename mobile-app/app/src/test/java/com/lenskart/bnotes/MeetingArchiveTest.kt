package com.lenskart.bnotes

import com.lenskart.bnotes.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingArchiveTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun savedMeetingsReopenWithTranscriptAndUpdatedChecklist() {
        val archive = MeetingArchive(folder.root)
        val turn = Utterance("u1", "speaker_0", "Asha", "मैं Friday तक भेज दूँगी।", 2.0, 4.0)
        val action = ActionItem(task = "Send report", owner = "Asha", dueDate = "Friday")
        val meeting = MeetingNotes("mtg-1", "Team", 5.0, "Pilot approved.", emptyList(),
            emptyList(), listOf(action), listOf(turn), "qwen", 12L, createdAtMs = 1234)
        archive.save(meeting)
        archive.save(meeting.copy(meetingId = "mtg-2", createdAtMs = 3456))
        val edited = meeting.copy(actionItems = listOf(action.copy(isDone = true)))
        archive.save(edited)
        val reopened = MeetingArchive(folder.root)
        assertEquals(listOf("mtg-2", "mtg-1"), reopened.recent().map { it.meetingId })
        assertEquals(edited, reopened.load("mtg-1"))
    }

    @Test fun missingOrDamagedEntryDoesNotBreakTheLibrary() {
        val archive = MeetingArchive(folder.root)
        folder.newFile("mtg-1.json").writeText("{")
        assertTrue(archive.recent().isEmpty())
        assertNull(archive.load("mtg-404"))
        assertNull(archive.load("../private"))
    }

    @Test fun olderMissingOrCountOnlySummariesReopenAsSafeHighlights() {
        val archive = MeetingArchive(folder.root)
        val turn = Utterance("u", "speaker_0", "Asha",
            "My PIN is 1234. We decided to release the pilot on Friday.", 0.0, 5.0)
        val task = ActionItem(task = "Send report", owner = "Asha", isDone = true)
        for (summary in listOf("", "...", "Meeting involved Speaker 1 across 1 utterances.")) {
            val notes = MeetingNotes("mtg-3", "Meeting", 5.0, summary, emptyList(), emptyList(),
                listOf(task), listOf(turn), "deterministic-offline-extractor", 15L)
            archive.save(notes)
            val reopened = requireNotNull(archive.load("mtg-3"))
            assertTrue(reopened.summary, "pilot" in reopened.summary)
            assertFalse("1234" in reopened.summary)
            assertEquals(task, reopened.actionItems.single())
            assertEquals(reopened.summary, archive.recent().single().summary)
        }
    }
}
