package com.lenskart.bnotes.speech

import android.os.SystemClock
import com.lenskart.bnotes.model.Utterance
import java.io.File
import java.util.Locale

/**
 * Debug-only, no UI, no service, no microphone. The harness stages a known test WAV.
 * Do not print transcript text by default. Timing includes PCM conversion and flush.
 */
object SpeechBenchmark {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            run(args)
        } catch (error: Throwable) {
            error.printStackTrace(System.out)
            kotlin.system.exitProcess(1)
        }
    }

    private fun run(args: Array<String>) {
        val (mode, profile, threads, repetitions, showText) = args.toList()
        require(mode in listOf("live", "file") && profile in listOf("gpu", "cpu", "auto", "mixed"))
        val input = File("in.wav").absoluteFile
        val file = if (repetitions == "1") input else {
            // Repeat a small, public synthetic fixture on the device, without duplicating it in memory.
            val destination = File("repeated.wav").absoluteFile
            com.lenskart.bnotes.audio.WavRecorder(destination, 16000).use { writer ->
                repeat(repetitions.toInt()) { forEachSpeechFrame(input) { writer.writeChunk(it) } }
            }
            destination
        }
        val engine = SherpaSpeechEngine(File("models").absoluteFile, threads.toInt(), profile != "cpu", profile == "mixed")
        val turns = mutableListOf<Utterance>()
        val latency = ArrayList<Long>()
        val finalDelay = ArrayList<Long>()
        var samples = 0L
        var firstPartial = -1L
        var firstPartialAudio = -1L
        var partials = 0
        var timedWords = 0
        var maxBacklog = 0L
        val launched = now()
        check(engine.initialize(recorded = mode == "file")) { "Missing model files or initialization failed." }
        val started = now()
        println("INIT backend=${engine.speakerBackend} threads=$threads ms=${started - launched}")
        val collect: (Utterance) -> Unit = {
            turns.add(it)
            timedWords += engine.wordsFor(it).size
            if (mode == "live") finalDelay.add(now() - started - (it.endSec * 1000).toLong())
        }
        val stopped: Long
        val drained: Long
        engine.use {
            forEachSpeechFrame(file) { frame ->
                samples += frame.size
                val target = started + samples / 16
                if (mode == "live") {
                    val wait = target - now()
                    if (wait > 0) SystemClock.sleep(wait)
                }
                val before = now()
                engine.processChunk(frame, { text ->
                    if (text.isNotEmpty()) {
                        partials++
                        if (firstPartial < 0) {
                            firstPartial = now() - started
                            firstPartialAudio = samples / 16
                        }
                    }
                }, collect)
                val after = now()
                latency.add(after - before)
                if (mode == "live") maxBacklog = maxOf(maxBacklog, after - target)
            }
            stopped = now()
            engine.flushPending(collect)
            drained = now()
        }
        val refined = engine.diarizeMeeting(file, turns)
        val done = now()
        val elapsed = done - started
        val speakers = refined.map { it.speakerId }.distinct().size
        val peak = File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmHWM:") }?.filter { it.isDigit() }
        }
        val factor = String.format(Locale.US, "%.3f", elapsed * 16.0 / samples)
        println("RESULT profile=$profile backend=${engine.speakerBackend} mode=$mode threads=$threads audioMs=${samples / 16}" +
            " elapsedMs=$elapsed rtf=$factor loadMs=${started - launched} stopMs=${done - stopped}" +
            " flushMs=${drained - stopped} firstPartialMs=$firstPartial firstPartialAudioMs=$firstPartialAudio" +
            " partials=$partials frameP95Ms=${p95(latency)} maxLagMs=$maxBacklog" +
            " finalLagP95Ms=${p95(finalDelay)} peakRssKiB=$peak speakers=$speakers turns=${refined.size} timedWords=$timedWords")
        if (showText == "yes") refined.forEach {
            println("TURN ${it.startSec} ${it.endSec} ${it.speakerId} ${it.text}")
        }
        check(refined.isNotEmpty() && partials > 0) { "No transcript or no live partials." }
        check(refined.all { it.startSec >= 0 && it.endSec <= samples / 16000.0 + 0.001 && it.startSec < it.endSec })
        check(profile !in listOf("gpu", "mixed") || engine.speakerBackend.startsWith("nemotron-gpu")) { "GPU requested but unavailable." }
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun p95(values: List<Long>) = if (values.isEmpty()) -1L else values.sorted()[(values.size * 95 - 1) / 100]
}
