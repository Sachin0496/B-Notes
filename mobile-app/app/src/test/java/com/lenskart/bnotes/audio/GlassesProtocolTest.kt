package com.lenskart.bnotes.audio

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException

class GlassesProtocolTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private val tag = 7
    private val info = """{"api":"blens/1","name":"B Lens","model":"Mac emulator","fw":"1.0.0","rate":16000,"codecs":["mulaw","pcm16"],"src":"sample"}"""

    private fun frame(channel: Int, body: ByteArray) = GlassesProtocol.message(channel, body)
    private fun event(json: String) = frame(GlassesProtocol.CH_EVENT, json.toByteArray())
    private fun audio(first: Long, samples: IntArray, t: Int = tag) =
        frame(GlassesProtocol.CH_AUDIO, BLens.audioPacket(BLens.CODEC_PCM16, t, first, samples))
    private fun greeting(infoJson: String = info) =
        GlassesProtocol.GLASSES_LINE + frame(GlassesProtocol.CH_INFO, infoJson.toByteArray())
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private class Run(val result: String?, val chunks: List<FloatArray>, val sent: ByteArray, val started: Boolean)

    private fun run(bytes: ByteArray, oneByteReads: Boolean = false): Run {
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, if (oneByteReads) minOf(len, 1) else len)
        }
        val out = ByteArrayOutputStream()
        val chunks = mutableListOf<FloatArray>()
        var started = false
        val result = GlassesProtocol.receive(input, out, token, tag, onStarted = { started = true }) { chunks.add(it) }
        return Run(result, chunks, out.toByteArray(), started)
    }

    private fun runFailing(bytes: ByteArray, chunks: MutableList<FloatArray> = mutableListOf()): IOException =
        assertThrows(IOException::class.java) {
            GlassesProtocol.receive(ByteArrayInputStream(bytes), ByteArrayOutputStream(), token, tag) { chunks.add(it) }
        }

    @Test fun fragmentedStreamSendsStartAndEndsCleanlyOnStoppedEnd() {
        val samples = IntArray(2000) { if (it % 2 == 0) -32768 else 32767 }
        val stream = greeting() +
            event("""{"e":"started","tag":7,"codec":"pcm16","spp":1600,"src":"sample"}""") +
            audio(0, samples.copyOfRange(0, 1600)) + audio(1600, samples.copyOfRange(1600, 2000)) +
            event("""{"e":"stopped","tag":7,"samples":2000,"why":"end"}""")
        val run = run(stream, oneByteReads = true)
        assertNull(run.result)
        assertTrue(run.started)
        assertEquals(listOf(1600, 400), run.chunks.map { it.size })
        assertEquals(-1f, run.chunks[0][0], 0f)
        assertEquals(32767f / 32768, run.chunks[1][399], 0f)
        assertArrayEquals("BLENS/1 READY $token\n".toByteArray() +
            frame(GlassesProtocol.CH_CONTROL, byteArrayOf(1, 7, 2, 0)), run.sent)
    }

    @Test fun macStopEndsNormallyButMicFailureAndErrorsReportReasons() {
        assertNull(run(greeting() + event("""{"e":"stopped","tag":7,"samples":0,"why":"mac"}""")).result)
        assertNotNull(run(greeting() + event("""{"e":"stopped","tag":7,"samples":0,"why":"mic"}""")).result)
        assertEquals("Microphone access is off for B-Notes Glasses.",
            run(greeting() + event("""{"e":"error","tag":7,"msg":"Microphone access is off for B-Notes Glasses."}""")).result)
        assertNotNull(run(greeting() + event("""{"e":"busy"}""")).result)
    }

    @Test fun ignoresOtherTagsUnknownChannelsAndBadEventJson() {
        val stream = greeting() +
            audio(0, IntArray(1600) { 100 }, t = 9) +
            event("""{"e":"stopped","tag":9,"why":"end"}""") +
            frame(0x5A, byteArrayOf(1, 2, 3)) +
            event("not json") +
            audio(0, IntArray(1600) { 100 }) +
            event("""{"e":"stopped","tag":7,"samples":1600,"why":"end"}""")
        val run = run(stream)
        assertNull(run.result)
        assertEquals(listOf(1600), run.chunks.map { it.size })
    }

    @Test fun refusesOtherApiVersionsWithoutStarting() {
        val run = run(greeting(info.replace("blens/1", "blens/2")))
        assertNotNull(run.result)
        assertFalse(run.started)
        assertArrayEquals("BLENS/1 READY $token\n".toByteArray(), run.sent)
    }

    @Test fun rejectsMalformedHandshakeAndFrames() {
        val cases = listOf(
            "BNOTES/1 S16LE 16000 1\n".toByteArray(),                                   // old protocol
            GlassesProtocol.GLASSES_LINE + frame(GlassesProtocol.CH_EVENT, "{}".toByteArray()), // no INFO first
            greeting() + byteArrayOf(0, 0),                                             // zero length
            greeting() + frame(GlassesProtocol.CH_AUDIO, byteArrayOf(2, 7, 0, 0, 0, 0, 1)), // odd PCM16
            greeting() + frame(GlassesProtocol.CH_AUDIO, byteArrayOf(5, 7, 0, 0, 0, 0, 1)), // unknown codec
        )
        for (bytes in cases) {
            val chunks = mutableListOf<FloatArray>()
            assertFalse(runFailing(bytes, chunks) is EOFException)
            assertTrue(chunks.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) {
            GlassesProtocol.message(GlassesProtocol.CH_AUDIO, ByteArray(65535))
        }
        assertEquals(65535 + 2, GlassesProtocol.message(GlassesProtocol.CH_AUDIO, ByteArray(65534)).size)
    }

    @Test fun cableDisconnectPreservesOnlyCompleteAudio() {
        val whole = audio(0, intArrayOf(1, 2, 3))
        val cut = audio(3, intArrayOf(4, 5, 6))
        for (tail in listOf(ByteArray(0), cut.copyOf(1), cut.copyOf(cut.size - 1))) {
            val chunks = mutableListOf<FloatArray>()
            assertTrue(runFailing(greeting() + whole + tail, chunks) is EOFException)
            assertEquals(listOf(3), chunks.map { it.size })
        }
    }

    @Test fun longGapEndsWithReasonInsteadOfSilence() {
        val run = run(greeting() + audio(0, IntArray(1600)) + audio(1600L + 21 * 16000, IntArray(1600)))
        assertNotNull(run.result)
        assertEquals(listOf(1600), run.chunks.map { it.size })
    }

    @Test fun streamMessagesMatchProtocolVectors() {
        val file = listOf(File("../protocol/vectors.json"), File("protocol/vectors.json")).first { it.isFile }
        val vectors = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonArray("streamMessages")
            .associate { it.asJsonObject["name"].asString to hex(it.asJsonObject["hex"].asString) }
        assertArrayEquals(vectors.getValue("control start over USB"),
            frame(GlassesProtocol.CH_CONTROL, BLens.startCommand(7, BLens.CODEC_PCM16)))
        val started = vectors.getValue("event started over USB")
        val read = GlassesProtocol.readMessage(java.io.DataInputStream(started.inputStream()))!!
        assertEquals(GlassesProtocol.CH_EVENT, read.channel)
        val event = BLens.parseEvent(read.body)!!
        assertEquals(listOf("started", 7, 1600, "mic"), listOf(event.type, event.tag, event.spp, event.src))
        assertArrayEquals(started, frame(read.channel, read.body))
    }
}
