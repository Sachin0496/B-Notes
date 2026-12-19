package com.lenskart.bnotes

import com.lenskart.bnotes.telemetry.*
import com.lenskart.bnotes.guard.*
import com.lenskart.bnotes.model.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class RuntimeControlsTest {
    @Test fun routeHonoursLocalBudgetAndRegressionGate() {
        val fast = DeviceBudget(4096, false, 75, false, false)
        assertTrue(fast.route(true, 150).useModel)
        assertFalse(fast.copy(lowMemory = true).route(true, 150).useModel)
        assertFalse(fast.copy(batteryPercent = 8).route(true, 150).useModel)
        assertFalse(fast.copy(hot = true).route(true, 150).useModel)
        assertFalse(fast.copy(qualityHold = true).route(true, 150).useModel)
        assertFalse(fast.route(true, 10000).useModel)
        assertFalse(fast.route(false, 100).useModel)
    }

    @Test fun expensesAreExplicitAndScaleInRupees() {
        val estimate = ImpactScenario(100_000_000, 5.0, 2.0, 42.0, 2.0)
        assertEquals(420_000_000.0, estimate.grossMonthly, .001)
        assertEquals(400_000_000.0, estimate.netMonthly, .001)
        assertEquals(0.0, estimate.copy(adoptionPercent = 0.0).grossMonthly, .001)
        assertTrue(estimate.copy(cloudHourly = 0.0).netMonthly < 0)
    }

    @Test fun purgeIsScopedToOneRecordingAndLogsReload() {
        val dir = Files.createTempDirectory("traces").toFile()
        val t = TelemetryTracker(dir)
        t.recordAsrLatency("mtg-1", 25)
        t.recordAsrLatency("mtg-2", 81)
        t.flagFailure("mtg-1", "case1", "")
        t.purge("mtg-1")
        assertEquals(81L, t.snapshot().asrP50Ms)
        assertEquals(0, t.snapshot().regressionCount)
        assertFalse(t.tracesFile.readText().contains("mtg-1"))
        assertEquals(1, TelemetryTracker(dir).snapshot().totalEvents)
        dir.deleteRecursively()
    }

    @Test fun approvalIsBoundToOnePendingOperation() {
        val writes = ReviewedWrites(ActionLedger())
        var count = 0
        writes.request("mtg-1","toggle_action","Task","Check off task") { count++ }
        assertEquals(1, count)
        val packet = writes.request("mtg-1","export_markdown","Notes","Save locally") { count++ }!!
        assertFalse(writes.resolve(packet.copy(meetingId = "mtg-2"), true))
        assertTrue(writes.resolve(packet, true))
        assertFalse(writes.resolve(packet, true))
        assertEquals(2, count)
        val another = writes.request("mtg-1","delete_meeting","Notes","Delete") { count++ }!!
        assertTrue(writes.resolve(another, false))
        assertFalse(writes.resolve(another, true))
        assertEquals(2, count)
    }

    @Test fun onlyExpiredMeetingAudioIsRemoved() {
        val dir = Files.createTempDirectory("audio").toFile()
        listOf("mtg-1.wav", "mtg-1.json", "misc.wav", "mtg-2.wav").forEach {
            dir.resolve(it).apply { writeText("fixture"); setLastModified(1_000_000_000L) }
        }
        dir.resolve("mtg-2.wav").setLastModified(1_200_000_000L)
        assertEquals(0, expireAudio(dir, 0, 1_200_000_000L))
        assertEquals(1, expireAudio(dir, 1, 1_200_000_000L))
        assertTrue(dir.resolve("mtg-2.wav").exists() && dir.resolve("misc.wav").exists())
        assertTrue(dir.resolve("mtg-1.json").exists())
        dir.deleteRecursively()
    }
}
