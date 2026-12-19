package com.lenskart.bnotes.speech

import com.lenskart.bnotes.graph.*
import com.lenskart.bnotes.guard.*
import com.lenskart.bnotes.llm.LiteRtMeetingSummarizer
import com.lenskart.bnotes.model.*
import com.lenskart.bnotes.quality.*
import java.io.File

/** Runs under an isolated adb temporary directory on Android. Never reads app data. */
object DeviceLifecycleCheck {
    @JvmStatic fun main(args: Array<String>) {
        try {
            val root = File("lifecycle-test").absoluteFile
            check(requireNotNull(root.parentFile).name.startsWith("bnotes-check.") && root.mkdir())
            val archive = MeetingArchive(File(root, "archive"))
            val db = File(root, "bnotes.db")
            val quality = QualityStore(root)
            fun meeting(id: String, line: String, time: Long): MeetingNotes {
                val turn = Utterance("turn-$id", "speaker_1", "Speaker 1", line, 0.0, 4.0)
                return LiteRtMeetingSummarizer().summarize("mtg-$id", id, listOf(turn)).copy(createdAtMs = time)
            }
            val first = meeting("first", "Priya will send the report by Friday.", 100)
            val second = meeting("second", "Move Priya's deadline to Monday.", 200)
            val ledger = ActionLedger(SqliteLedgerStore(db))
            val writes = ReviewedWrites(ledger)
            for (item in listOf(first, second)) {
                writes.request(item.meetingId, "save_meeting_note", "Local save", "Save") {
                    archive.save(item)
                    MeetingContextGraph(SqliteGraphStore(db)).use { it.recordMeeting(item) }
                }
            }
            check(archive.all().size == 2)
            check(archive.commitments().pending.single().dueDate.contains("Monday"))
            check(archive.load(first.meetingId)!!.actionItems.single().dueDate.contains("Friday"))
            println("DEVICE PASS SQLite + archive + linked deadlines after reopen")
            val output = File(root, "approved.md")
            fun propose() = writes.request(first.meetingId, "export_markdown", "Export", "Local file") {
                output.writeText(ledger.formatMarkdown(first))
            }!!
            val rejected = propose()
            check(!output.exists() && writes.resolve(rejected, false) && !output.exists())
            check(!writes.resolve(rejected, true))
            val approved = propose()
            check(writes.resolve(approved, true) && output.readText().contains("Friday"))
            check(!writes.resolve(approved, true))
            println("DEVICE PASS export reject, approve and replay prevention")
            val corrected = first.correctedAction(first.actionItems.single().id, "Meera", "Tuesday")
            archive.save(corrected)
            MeetingContextGraph(SqliteGraphStore(db)).use { graph ->
                graph.recordMeeting(corrected)
                check(graph.snapshot(first.meetingId).nodes.any { it.label == "Meera" })
                graph.deleteMeeting(first.meetingId)
                check(graph.snapshot(first.meetingId).nodes.isEmpty() && graph.events(first.meetingId).isEmpty())
            }
            val ref = Reference(tasks = "send the report | Priya | Friday")
            check(quality.score(first, ref, live = false).metrics.exact)
            check(runCatching { quality.score(first, ref, live = true) }.isFailure)
            check(quality.read().scores.single().live == false)
            quality.deleteMeeting(first.meetingId)
            check(quality.read().scores.isEmpty())
            check(archive.delete(first.meetingId))
            ledger.purge(first.meetingId)
            check(archive.load(first.meetingId) == null && ledger.history(first.meetingId).isEmpty())
            check(archive.load(second.meetingId) != null && ledger.history(second.meetingId).isNotEmpty())
            ledger.close()
            println("DEVICE PASS correction, graph refresh, score separation and scoped deletion")
        } catch (error: Throwable) {
            error.printStackTrace(System.out)
            kotlin.system.exitProcess(1)
        }
    }
}
