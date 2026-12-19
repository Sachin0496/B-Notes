package com.lenskart.bnotes.audio

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

class BLensProtocolTest {

    private val vectors: JsonObject by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "protocol/vectors.json").isFile) dir = dir.parentFile
        requireNotNull(dir) { "protocol/vectors.json not found above ${System.getProperty("user.dir")}" }
        JsonParser.parseString(File(dir, "protocol/vectors.json").readText()).asJsonObject
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun constantsMatchVectors() {
        assertEquals(vectors.get("api").asString, BLens.API)
        assertEquals(vectors.get("sampleRate").asInt, BLens.SAMPLE_RATE)
        val u = vectors.getAsJsonObject("uuids")
        assertEquals(u.get("service").asString.lowercase(), BLens.SERVICE_UUID.toString())
        assertEquals(u.get("info").asString.lowercase(), BLens.INFO_UUID.toString())
        assertEquals(u.get("control").asString.lowercase(), BLens.CONTROL_UUID.toString())
        assertEquals(u.get("events").asString.lowercase(), BLens.EVENTS_UUID.toString())
        assertEquals(u.get("audio").asString.lowercase(), BLens.AUDIO_UUID.toString())
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", BLens.CCCD_UUID.toString())
    }

    @Test
    fun mulawEncodeVectors() {
        val list = vectors.getAsJsonArray("mulawEncode")
        assertTrue(list.size() > 10)
        for (v in list) {
            val o = v.asJsonObject
            assertEquals("pcm ${o.get("pcm").asInt}", o.get("code").asInt, BLens.mulawEncode(o.get("pcm").asInt))
        }
    }

    @Test
    fun mulawDecodeFullTable() {
        val table = vectors.getAsJsonArray("mulawDecodeTable")
        assertEquals(256, table.size())
        for (c in 0 until 256) assertEquals("code $c", table[c].asInt, BLens.mulawDecode(c))
        // Round trip: decoding then encoding is stable for every code except the two zero codes.
        for (c in 0 until 256) {
            val back = BLens.mulawEncode(BLens.mulawDecode(c))
            assertEquals(BLens.mulawDecode(c), BLens.mulawDecode(back))
        }
    }

    @Test
    fun packetVectorsParseAndEncode() {
        for (v in vectors.getAsJsonArray("packets")) {
            val o = v.asJsonObject
            val name = o.get("name").asString
            val codec = o.get("codec").asInt
            val tag = o.get("tag").asInt
            val first = o.get("firstIndex").asLong
            val pcm = o.getAsJsonArray("pcm").map { it.asInt }.toIntArray()
            val bytes = unhex(o.get("hex").asString)

            assertEquals(name, o.get("hex").asString, hex(BLens.audioPacket(codec, tag, first, pcm)))
            val p = BLens.parseAudioPacket(bytes)
            assertEquals(name, codec, p.codec)
            assertEquals(name, tag, p.tag)
            assertEquals(name, first, p.firstIndex)
            val expected = if (codec == BLens.CODEC_MULAW) {
                pcm.map { BLens.mulawDecode(BLens.mulawEncode(it)).toShort() }.toShortArray()
            } else {
                pcm.map { it.toShort() }.toShortArray()
            }
            assertArrayEquals(name, expected, p.samples)

            // length parameter honoured: trailing garbage ignored
            val padded = bytes + byteArrayOf(9, 9, 9, 9)
            assertEquals(name, p.samples.size, BLens.parseAudioPacket(padded, bytes.size).samples.size)
        }
    }

    @Test
    fun malformedPacketsThrow() {
        val bad = listOf(
            ByteArray(0),
            byteArrayOf(1, 7, 0, 0, 0, 0),           // header only
            byteArrayOf(2, 7, 0, 0, 0, 0, 1),        // odd pcm16
            byteArrayOf(9, 7, 0, 0, 0, 0, 1, 2)      // unknown codec
        )
        for (b in bad) {
            try {
                BLens.parseAudioPacket(b)
                fail("expected IOException for ${hex(b)}")
            } catch (_: IOException) {
            }
        }
    }

    @Test
    fun commandVectors() {
        val byName = vectors.getAsJsonArray("commands").associate {
            it.asJsonObject.get("name").asString to it.asJsonObject.get("hex").asString
        }
        assertEquals(byName.getValue("start mulaw"), hex(BLens.startCommand(7, BLens.CODEC_MULAW)))
        assertEquals(byName.getValue("start pcm16 resume"), hex(BLens.startCommand(9, BLens.CODEC_PCM16, resume = true)))
        assertEquals(byName.getValue("stop"), hex(BLens.stopCommand(7)))
        assertEquals(byName.getValue("ping"), hex(BLens.pingCommand(3)))
        assertEquals("0303", hex(BLens.pingCommand(259)))
        assertEquals("01ff0100", hex(BLens.startCommand(255, BLens.CODEC_MULAW)))
    }

    @Test
    fun eventsAndInfoParse() {
        val started = BLens.parseEvent("""{"e":"started","tag":7,"codec":"mulaw","spp":320,"src":"mic","resumed":false}""".toByteArray())
        assertEquals(BLensEvent("started", 7, null, null, null, false, 320, "mic"), started)
        val stopped = BLens.parseEvent("""{"e":"stopped","tag":7,"samples":960000,"why":"phone"}""".toByteArray())!!
        assertEquals("stopped", stopped.type)
        assertEquals("phone", stopped.why)
        assertEquals(960000L, stopped.samples)
        val err = BLens.parseEvent("""{"e":"error","tag":7,"msg":"Microphone access is off for B-Notes Glasses."}""".toByteArray())!!
        assertEquals("Microphone access is off for B-Notes Glasses.", err.msg)
        assertEquals("busy", BLens.parseEvent("""{"e":"busy"}""".toByteArray())!!.type)
        assertNull(BLens.parseEvent("not json".toByteArray()))
        assertNull(BLens.parseEvent("""{"tag":1}""".toByteArray()))
        assertNull(BLens.parseEvent("[1,2]".toByteArray()))

        // USB stream vector: body after [u16 len][channel] is a valid event.
        val usb = vectors.getAsJsonArray("streamMessages").first { it.asJsonObject.get("name").asString.startsWith("event") }
        val msg = unhex(usb.asJsonObject.get("hex").asString)
        val ev = BLens.parseEvent(msg.copyOfRange(3, msg.size))!!
        assertEquals("started", ev.type)
        assertEquals(1600, ev.spp)

        val infoJson = """{"api":"blens/1","name":"B Lens","model":"Mac emulator","fw":"1.0.0","rate":16000,"codecs":["mulaw","pcm16"],"src":"mic"}"""
        val info = BLens.parseInfo(infoJson.toByteArray())
        assertEquals(BLensInfo("blens/1", "B Lens", "Mac emulator", "mic", listOf("mulaw", "pcm16")), info)
        assertNull(BLens.parseInfo("""{"api":"blens/2","name":"B Lens"}""".toByteArray()))
        assertNull(BLens.parseInfo("{".toByteArray()))
        val withLen = (infoJson + "garbage").toByteArray()
        assertNotNull(BLens.parseInfo(withLen, infoJson.toByteArray().size))
    }

    private fun pcmPacket(tag: Int, first: Long, n: Int, value: Int = 1000, codec: Int = BLens.CODEC_PCM16) =
        BLens.parseAudioPacket(BLens.audioPacket(codec, tag, first, IntArray(n) { value }))

    @Test
    fun reassemblerBatchesTo1600() {
        val out = mutableListOf<FloatArray>()
        val r = AudioReassembler(tag = 5, codec = BLens.CODEC_PCM16, emit = { out += it })
        var idx = 0L
        repeat(10) { assertTrue(r.accept(pcmPacket(5, idx, 320))); idx += 320 } // 3200 samples
        assertEquals(2, out.size)
        assertTrue(out.all { it.size == 1600 })
        assertEquals(1000 / 32768f, out[0][0], 0f)
        assertEquals(3200L, r.expectedIndex)
        assertTrue(r.accept(pcmPacket(5, idx, 160)))
        assertEquals(2, out.size)
        r.flush()
        assertEquals(3, out.size)
        assertEquals(160, out[2].size)
        r.flush()
        assertEquals(3, out.size) // nothing more
    }

    @Test
    fun reassemblerFillsForwardGapWithZeros() {
        val out = mutableListOf<Float>()
        val r = AudioReassembler(tag = 5, codec = BLens.CODEC_PCM16, emit = { out += it.toList() })
        assertTrue(r.accept(pcmPacket(5, 0, 320)))
        assertTrue(r.accept(pcmPacket(5, 3520, 320))) // gap of 3200
        r.flush()
        assertEquals(3840, out.size)
        assertEquals(3200L, r.silenceInsertedSamples)
        assertTrue(out.subList(320, 3520).all { it == 0f })
        assertTrue(out.subList(3520, 3840).all { it != 0f })
        assertEquals(3840L, r.expectedIndex)
    }

    @Test
    fun reassemblerTrimsDuplicatesAndOverlapAfterResume() {
        val out = mutableListOf<Float>()
        val r = AudioReassembler(tag = 9, codec = BLens.CODEC_MULAW, emit = { out += it.toList() })
        assertTrue(r.accept(pcmPacket(9, 0, 320, 1000, BLens.CODEC_MULAW)))
        assertTrue(r.accept(pcmPacket(9, 320, 320, 1000, BLens.CODEC_MULAW)))
        assertFalse(r.accept(pcmPacket(9, 0, 320, -1000, BLens.CODEC_MULAW)))   // full duplicate
        assertFalse(r.accept(pcmPacket(9, 320, 320, -1000, BLens.CODEC_MULAW))) // full duplicate
        assertTrue(r.accept(pcmPacket(9, 480, 320, -1000, BLens.CODEC_MULAW)))  // overlaps 160
        r.flush()
        assertEquals(800, out.size)
        assertEquals(800L, r.expectedIndex)
        assertEquals(0L, r.silenceInsertedSamples)
        assertTrue(out.subList(0, 640).all { it > 0f })
        assertTrue(out.subList(640, 800).all { it < 0f })
        assertEquals(BLens.mulawDecode(BLens.mulawEncode(1000)) / 32768f, out[0], 0f)
    }

    @Test
    fun reassemblerDropsWrongTagOrCodec() {
        val out = mutableListOf<FloatArray>()
        val r = AudioReassembler(tag = 9, codec = BLens.CODEC_MULAW, emit = { out += it })
        assertFalse(r.accept(pcmPacket(8, 0, 320, 1000, BLens.CODEC_MULAW)))
        assertFalse(r.accept(pcmPacket(9, 0, 320, 1000, BLens.CODEC_PCM16)))
        r.flush()
        assertTrue(out.isEmpty())
        assertEquals(0L, r.expectedIndex)
    }

    @Test
    fun reassemblerThrowsOnGapOver20s() {
        val r = AudioReassembler(tag = 1, codec = BLens.CODEC_PCM16, emit = { })
        assertTrue(r.accept(pcmPacket(1, 0, 160)))
        assertTrue(r.accept(pcmPacket(1, 160 + 20L * 16000, 160))) // exactly 20 s gap is allowed
        try {
            r.accept(pcmPacket(1, r.expectedIndex + 20L * 16000 + 1, 160))
            fail("expected IOException")
        } catch (_: IOException) {
        }
    }

    @Test
    fun reassemblerFlushEmitsPartialOnly() {
        val out = mutableListOf<FloatArray>()
        val r = AudioReassembler(tag = 1, codec = BLens.CODEC_PCM16, emit = { out += it })
        r.flush()
        assertTrue(out.isEmpty())
        r.accept(pcmPacket(1, 0, 1700))
        assertEquals(1, out.size)
        r.flush()
        assertEquals(2, out.size)
        assertEquals(100, out[1].size)
    }
}
