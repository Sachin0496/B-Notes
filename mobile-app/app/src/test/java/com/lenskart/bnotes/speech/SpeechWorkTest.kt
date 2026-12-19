package com.lenskart.bnotes.speech

import com.lenskart.bnotes.audio.WavCodec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechWorkTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun overlapAsrWithoutReusingOrDroppingAnyAudio() {
        val records = mutableListOf<Int>()
        val threads = mutableSetOf<Long>()
        val receive = mutableListOf<Int>()
        class Fake : StreamingSpeakers {
            override fun push(samples: FloatArray): List<DiarizationSpan> {
                threads.add(Thread.currentThread().id)
                records.add(samples.first().toInt())
                return listOf(DiarizationSpan(0.0, 0.1, records.last()))
            }
            override fun finish() = listOf(DiarizationSpan(0.1, 0.2, 999))
            override fun reset() { records.clear() }
            override fun close() { threads.add(Thread.currentThread().id) }
        }
        val caller = Thread.currentThread().id
        SpeakerWorker({ threads.add(Thread.currentThread().id); Fake() }) { spans ->
            assertEquals(caller, Thread.currentThread().id)
            receive.addAll(spans.map { it.rawSpeakerId })
        }.use { worker ->
            worker.ready()
            val samples = floatArrayOf(0f)
            repeat(120) { i ->
                samples[0] = i.toFloat()
                worker.offer(samples)
                assertTrue(worker.pendingCount <= 12)
            }
            worker.finish()
            assertEquals((0 until 120).toList() + 999, receive)
            worker.reset()
            worker.offer(floatArrayOf(30f))
            worker.finish()
            assertEquals(listOf(30), records)
        }
        assertEquals(1, threads.size)
        assertFalse(caller in threads)
    }

    @Test fun failedDeviceDoesNotHangClose() {
        val failure = runCatching {
            SpeakerWorker({ throw IllegalStateException("GPU unavailable") }) { }.use { it.ready() }
        }.exceptionOrNull()
        assertEquals("GPU unavailable", failure?.message)
    }

    @Test fun recordedInputIsBoundedAndKeepsTheLastPartialFrame() {
        val file = folder.newFile()
        val n = 160_000 + 2_003
        WavCodec.writeWav16Mono(file, FloatArray(n) { if (it == n - 1) .5f else 0f })
        var frames = 0
        var last = 0f
        var total = 0
        forEachSpeechFrame(file) { frame ->
            assertTrue(frame.size in 1..1600)
            frames++
            total += frame.size
            last = frame.last()
        }
        assertEquals(n, total)
        assertEquals(102, frames)
        assertEquals(.5f, last, .001f)
        WavCodec.writeWav16Mono(file, FloatArray(8000), 8000)
        assertThrows(IllegalArgumentException::class.java) { forEachSpeechFrame(file) {} }
    }
}
