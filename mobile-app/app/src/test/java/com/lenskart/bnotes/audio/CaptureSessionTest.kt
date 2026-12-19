package com.lenskart.bnotes.audio

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CaptureSessionTest {
    @Test fun whenSourceEndsQueuedAudioDrainsBeforeNotes() = runBlocking {
        val capture = CaptureSession()
        val events = mutableListOf<String>()
        val source = object : AudioSource {
            override val sampleRate = 16000
            override fun start(onChunk: (FloatArray) -> Unit) {
                onChunk(floatArrayOf(1f))
                onChunk(floatArrayOf(2f))
                capture.finish("Cable unplugged")
                capture.finish(null)
            }
            override fun stop() { events.add("stop") }
        }
        val result = capture.run(source, {}, {}) { events.add(it.single().toString()) }
        assertEquals("Cable unplugged", result)
        assertEquals(listOf("1.0", "2.0"), events.filterNot { it == "stop" })
        assertEquals(1, events.count { it == "stop" })
    }

    @Test fun cancellingDuringModelLoadNeverOpensMic() = runBlocking {
        val capture = CaptureSession()
        capture.finish(null)
        val source = object : AudioSource {
            override val sampleRate = 16000
            override fun start(onChunk: (FloatArray) -> Unit) { fail("Opened after cancel") }
            override fun stop() {}
        }
        assertNull(capture.run(source, {}, {}) { fail("Unexpected audio") })
    }

    @Test fun phoneCanStartAndBufferWordsWhileSpeechModelsOpen() = runBlocking {
        val capture = CaptureSession()
        val events = mutableListOf<String>()
        lateinit var send: (FloatArray) -> Unit
        val source = object : AudioSource {
            override val sampleRate = 16000
            override fun start(onChunk: (FloatArray) -> Unit) {
                events += "mic"
                send = onChunk
                send(floatArrayOf(1f))
            }
            override fun stop() { events += "stop" }
        }
        val result = capture.run(source, {}, {}, prepareDecoder = {
            events += "loading"
            send(floatArrayOf(2f))
            send(floatArrayOf(3f))
            events += "ready"
        }) { frame ->
            events += frame.single().toInt().toString()
            if (frame.single() == 1f) capture.finish()
        }
        assertNull(result)
        assertEquals(listOf("mic", "loading", "ready", "1", "2", "3"), events.filter { it != "stop" })
        assertEquals(1, events.count { it == "stop" })
    }
}
