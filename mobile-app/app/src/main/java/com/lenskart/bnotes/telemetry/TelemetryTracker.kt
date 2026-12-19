package com.lenskart.bnotes.telemetry

import com.lenskart.bnotes.guard.OfflineGuard
import com.lenskart.bnotes.model.TelemetrySnapshot
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.math.ceil

/**
 * Local-only observability & regression capture tracker.
 *
 * Writes scrubbed JSONL spans to `logsDir/traces.jsonl` and deduplicated failure
 * captures to `logsDir/captured_regressions.jsonl`. Zero network calls.
 *
 * Note: [CLOUD_SAVED_INR_PER_HOUR_ASSUMPTION] (`₹42/hr`) is an estimated
 * cloud-transcription + LLM API cost-avoidance assumption for offline usage.
 */
class TelemetryTracker(private val logsDir: File) {

    val tracesFile: File = File(logsDir, "traces.jsonl")
    val regressionsFile: File = File(logsDir, "captured_regressions.jsonl")

    private val lock = Any()
    private val asrLatenciesMs = mutableListOf<Long>()
    private val regressionKeys = linkedSetOf<String>()

    private var totalEvents: Int = 0
    private var latestSummarizeMs: Long = 0L
    private var latestDiarizeMs: Long = 0L
    private var latestRealtimeFactor: Float = 0f
    private var cautiousModeFlag: Boolean = false

    init {
        logsDir.mkdirs()
        loadExistingState()
    }

    var cautiousMode: Boolean
        get() = synchronized(lock) { cautiousModeFlag }
        set(value) {
            synchronized(lock) { cautiousModeFlag = value }
        }

    fun recordAsrLatency(
        meetingId: String,
        latencyMs: Long,
        audioDurationMs: Long = 0L,
        detail: String = ""
    ) {
        val safeLatency = latencyMs.coerceAtLeast(0L)
        synchronized(lock) {
            asrLatenciesMs.add(safeLatency)
        }
        val meta = buildMap<String, Any?> {
            if (audioDurationMs > 0L) put("audio_duration_ms", audioDurationMs)
            if (detail.isNotBlank()) put("detail", detail)
        }
        recordSpan("asr_latency", meetingId, safeLatency, meta)
    }

    fun recordSummarize(
        meetingId: String,
        durationMs: Long,
        audioDurationSec: Double,
        modelUsed: String,
        chunksProcessed: Int = 1
    ) {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        val rtf = if (audioDurationSec > 0.0) {
            (safeDurationMs / (audioDurationSec * 1000.0)).toFloat()
        } else {
            0f
        }
        synchronized(lock) {
            latestSummarizeMs = safeDurationMs
            latestRealtimeFactor = rtf
        }
        recordSpan(
            eventType = "summarize",
            meetingId = meetingId,
            durationMs = safeDurationMs,
            metadata = mapOf(
                "audio_duration_sec" to audioDurationSec,
                "realtime_factor" to rtf,
                "model_used" to modelUsed,
                "chunks_processed" to chunksProcessed
            )
        )
    }

    fun recordDiarize(
        meetingId: String,
        durationMs: Long,
        speakerCount: Int = 0
    ) {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        synchronized(lock) {
            latestDiarizeMs = safeDurationMs
        }
        recordSpan(
            eventType = "diarize",
            meetingId = meetingId,
            durationMs = safeDurationMs,
            metadata = mapOf("speaker_count" to speakerCount)
        )
    }

    fun recordSpan(
        eventType: String,
        meetingId: String,
        durationMs: Long,
        metadata: Map<String, Any?> = emptyMap()
    ) {
        val json = JSONObject().apply {
            put("timestamp_ms", System.currentTimeMillis())
            put("event_type", scrub(eventType))
            put("meeting_id", scrub(meetingId))
            put("duration_ms", durationMs.coerceAtLeast(0L))
            val metaJson = JSONObject()
            for ((key, value) in metadata) {
                val safeValue = when (value) {
                    is String -> scrub(value)
                    null -> JSONObject.NULL
                    else -> value
                }
                metaJson.put(key, safeValue)
            }
            put("metadata", metaJson)
        }

        synchronized(lock) {
            appendJsonLine(tracesFile, json)
            totalEvents++
        }
    }

    /**
     * Captures a scrubbed failure regression line (deduplicated by meetingId + reason + snippet)
     * and enables [cautiousMode] so subsequent mutating/export actions require HITL approval.
     *
     * @return `true` if a new regression record was appended, `false` if deduplicated.
     */
    fun flagFailure(meetingId: String, reason: String, snippet: String): Boolean {
        val scrubbedReason = scrub(reason.trim())
        val scrubbedSnippet = scrub(snippet.trim().take(500))
        val dedupeKey = sha256("${meetingId.trim()}|${scrubbedReason.lowercase()}|${scrubbedSnippet.lowercase()}")

        synchronized(lock) {
            cautiousModeFlag = true
            if (!regressionKeys.add(dedupeKey)) {
                return false
            }

            val json = JSONObject().apply {
                put("timestamp_ms", System.currentTimeMillis())
                put("dedupe_key", dedupeKey)
                put("meeting_id", scrub(meetingId))
                put("reason", scrubbedReason)
                put("snippet", scrubbedSnippet)
                put("cautious_mode_enabled", true)
            }
            appendJsonLine(regressionsFile, json)
            return true
        }
    }

    /** Remove both diagnostics streams for this meeting, preserving all other records. */
    fun purge(meetingId: String) = synchronized(lock) {
        for (file in listOf(regressionsFile, tracesFile)) {
            if (!file.exists()) continue
            val replacement = File(logsDir, file.name + ".tmp")
            replacement.bufferedWriter().use { writer ->
                file.forEachLine { line ->
                    val owner = runCatching { JSONObject(line).getString("meeting_id") }.getOrNull()
                    if (owner != null && owner != meetingId) writer.appendLine(line)
                }
            }
            java.nio.file.Files.move(replacement.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        asrLatenciesMs.clear()
        regressionKeys.clear()
        totalEvents = 0
        loadExistingState()
    }

    fun resetCautiousMode() {
        synchronized(lock) {
            cautiousModeFlag = false
        }
    }

    fun snapshot(): TelemetrySnapshot = synchronized(lock) {
        val sorted = asrLatenciesMs.sorted()
        val p50 = percentile(sorted, 50.0)
        val p95 = percentile(sorted, 95.0)
        val runtime = Runtime.getRuntime()
        val heapUsedMb = ((runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)).coerceAtLeast(0L)

        TelemetrySnapshot(
            totalEvents = totalEvents,
            asrP50Ms = p50,
            asrP95Ms = p95,
            summarizeMs = latestSummarizeMs,
            diarizeMs = latestDiarizeMs,
            realtimeFactor = latestRealtimeFactor,
            heapUsedMb = heapUsedMb,
            cautiousMode = cautiousModeFlag,
            regressionCount = regressionKeys.size,
            estimatedCloudSavedInrPerHour = CLOUD_SAVED_INR_PER_HOUR_ASSUMPTION
        )
    }

    private fun loadExistingState() {
        synchronized(lock) {
            if (regressionsFile.exists()) {
                regressionsFile.forEachLine { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        try {
                            val obj = JSONObject(trimmed)
                            val key = obj.optString("dedupe_key", "")
                            if (key.isNotEmpty()) {
                                regressionKeys.add(key)
                            }
                        } catch (_: Exception) {
                            // Ignore malformed trailing line from abrupt process kill.
                        }
                    }
                }
            }
            if (tracesFile.exists()) {
                tracesFile.forEachLine { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        totalEvents++
                        try {
                            val obj = JSONObject(trimmed)
                            if (obj.optString("event_type") == "asr_latency") {
                                asrLatenciesMs.add(obj.optLong("duration_ms", 0L))
                            }
                        } catch (_: Exception) {
                            // Ignore malformed trailing line.
                        }
                    }
                }
            }
        }
    }

    private fun appendJsonLine(file: File, json: JSONObject) {
        file.parentFile?.let { parent ->
            if (!parent.exists()) {
                parent.mkdirs()
            }
        }
        file.appendText(json.toString() + "\n")
    }

    private fun scrub(text: String): String = OfflineGuard.redactSecrets(text).sanitizedText

    private fun percentile(sorted: List<Long>, pct: Double): Long {
        if (sorted.isEmpty()) return 0L
        val rank = ceil((pct / 100.0) * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Estimated cloud ASR + LLM API cost avoided per hour of offline processing (assumption). */
        const val CLOUD_SAVED_INR_PER_HOUR_ASSUMPTION = 42.0f
    }
}
