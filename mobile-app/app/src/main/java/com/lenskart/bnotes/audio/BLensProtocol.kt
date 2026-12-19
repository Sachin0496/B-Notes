package com.lenskart.bnotes.audio

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.util.UUID

/**
 * B Lens glasses API `blens/1` (see protocol/BLENS-API.md; scripts/blens.py is normative).
 * Transport independent: the same bodies travel over Bluetooth LE characteristics and the USB stream.
 */
object BLens {
    const val API = "blens/1"
    const val SAMPLE_RATE = 16000
    const val ADVERTISED_NAME = "B Lens"

    private const val UUID_SUFFIX = "-B1E5-4A7C-9D2F-3C8E5A1B7D90"
    val SERVICE_UUID: UUID = UUID.fromString("6E4B0001$UUID_SUFFIX")
    val INFO_UUID: UUID = UUID.fromString("6E4B0002$UUID_SUFFIX")
    val CONTROL_UUID: UUID = UUID.fromString("6E4B0003$UUID_SUFFIX")
    val EVENTS_UUID: UUID = UUID.fromString("6E4B0004$UUID_SUFFIX")
    val AUDIO_UUID: UUID = UUID.fromString("6E4B0005$UUID_SUFFIX")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val CODEC_MULAW = 1
    const val CODEC_PCM16 = 2
    const val AUDIO_HEADER = 6

    const val OP_START = 0x01
    const val OP_STOP = 0x02
    const val OP_PING = 0x03
    const val FLAG_RESUME = 0x01

    private const val BIAS = 0x84
    private const val CLIP = 32635

    private val DECODE_TABLE = IntArray(256) { decodeUncached(it) }

    fun codecName(codec: Int): String = when (codec) {
        CODEC_MULAW -> "mulaw"
        CODEC_PCM16 -> "pcm16"
        else -> "codec$codec"
    }

    fun startCommand(tag: Int, codec: Int, resume: Boolean = false): ByteArray =
        byteArrayOf(OP_START.toByte(), tag.toByte(), codec.toByte(), (if (resume) FLAG_RESUME else 0).toByte())

    fun stopCommand(tag: Int): ByteArray = byteArrayOf(OP_STOP.toByte(), tag.toByte())

    fun pingCommand(n: Int): ByteArray = byteArrayOf(OP_PING.toByte(), (n and 0xFF).toByte())

    /** ITU-T G.711 µ-law without the zero trap. Input is clamped to int16; returns 0..255. */
    fun mulawEncode(sample: Int): Int {
        val s = sample.coerceIn(-32768, 32767)
        val sign = if (s < 0) 0x80 else 0
        val magnitude = minOf(if (sign != 0) -s else s, CLIP) + BIAS
        val top = (magnitude shr 7) and 0xFF
        val bitLength = 32 - Integer.numberOfLeadingZeros(top)
        val exponent = maxOf(bitLength - 1, 0)
        val mantissa = (magnitude shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv() and 0xFF
    }

    /** Returns the int16 value for a µ-law code (0..255; higher bits are ignored). */
    fun mulawDecode(code: Int): Int = DECODE_TABLE[code and 0xFF]

    private fun decodeUncached(raw: Int): Int {
        val code = raw.inv() and 0xFF
        val exponent = (code shr 4) and 0x07
        val magnitude = ((((code and 0x0F) shl 3) + BIAS) shl exponent) - BIAS
        return if (code and 0x80 != 0) -magnitude else magnitude
    }

    @Throws(IOException::class)
    fun parseAudioPacket(bytes: ByteArray, length: Int = bytes.size): AudioPacket {
        val len = length.coerceIn(0, bytes.size)
        if (len <= AUDIO_HEADER) throw IOException("audio packet too short ($len bytes)")
        val codec = bytes[0].toInt() and 0xFF
        val tag = bytes[1].toInt() and 0xFF
        val firstIndex = (bytes[2].toLong() and 0xFF) or
            ((bytes[3].toLong() and 0xFF) shl 8) or
            ((bytes[4].toLong() and 0xFF) shl 16) or
            ((bytes[5].toLong() and 0xFF) shl 24)
        val payload = len - AUDIO_HEADER
        val samples = when (codec) {
            CODEC_MULAW -> ShortArray(payload) { mulawDecode(bytes[AUDIO_HEADER + it].toInt()).toShort() }
            CODEC_PCM16 -> {
                if (payload % 2 != 0) throw IOException("odd PCM16 payload")
                ShortArray(payload / 2) {
                    val lo = bytes[AUDIO_HEADER + it * 2].toInt() and 0xFF
                    val hi = bytes[AUDIO_HEADER + it * 2 + 1].toInt()
                    ((hi shl 8) or lo).toShort()
                }
            }
            else -> throw IOException("unknown codec $codec")
        }
        return AudioPacket(codec, tag, firstIndex, samples)
    }

    /** Builds an AUDIO packet (used by tests and loopback tools). */
    fun audioPacket(codec: Int, tag: Int, firstIndex: Long, samples: IntArray): ByteArray {
        val bytesPer = if (codec == CODEC_PCM16) 2 else 1
        val out = ByteArray(AUDIO_HEADER + samples.size * bytesPer)
        out[0] = codec.toByte()
        out[1] = tag.toByte()
        for (i in 0 until 4) out[2 + i] = ((firstIndex shr (8 * i)) and 0xFF).toByte()
        for (i in samples.indices) {
            val s = samples[i].coerceIn(-32768, 32767)
            if (codec == CODEC_PCM16) {
                out[AUDIO_HEADER + i * 2] = (s and 0xFF).toByte()
                out[AUDIO_HEADER + i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            } else {
                out[AUDIO_HEADER + i] = mulawEncode(s).toByte()
            }
        }
        return out
    }

    private fun parseObject(bytes: ByteArray, length: Int): JsonObject? = try {
        val text = String(bytes, 0, length.coerceIn(0, bytes.size), Charsets.UTF_8)
        val el = JsonParser.parseString(text)
        if (el != null && el.isJsonObject) el.asJsonObject else null
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.str(key: String): String? {
        val el: JsonElement = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    private fun JsonObject.long(key: String): Long? {
        val el: JsonElement = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) {
            try { el.asNumber.toDouble().toLong() } catch (_: Exception) { null }
        } else null
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val el: JsonElement = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) el.asBoolean else null
    }

    /** Parses an EVENTS message. Returns null if it is not a JSON object with a string `e`. */
    fun parseEvent(bytes: ByteArray, length: Int = bytes.size): BLensEvent? {
        val o = parseObject(bytes, length) ?: return null
        val type = o.str("e") ?: return null
        return BLensEvent(
            type = type,
            tag = o.long("tag")?.toInt(),
            why = o.str("why"),
            msg = o.str("msg"),
            samples = o.long("samples"),
            resumed = o.bool("resumed"),
            spp = o.long("spp")?.toInt(),
            src = o.str("src")
        )
    }

    /** Parses INFO. Returns null if invalid JSON or `api` is not `blens/1`. */
    fun parseInfo(bytes: ByteArray, length: Int = bytes.size): BLensInfo? {
        val o = parseObject(bytes, length) ?: return null
        if (o.str("api") != API) return null
        val codecs = try {
            val arr = o.get("codecs")
            if (arr != null && arr.isJsonArray) {
                arr.asJsonArray.mapNotNull { if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else null }
            } else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return BLensInfo(
            api = API,
            name = o.str("name") ?: ADVERTISED_NAME,
            model = o.str("model"),
            src = o.str("src"),
            codecs = codecs
        )
    }
}

class AudioPacket(val codec: Int, val tag: Int, val firstIndex: Long, val samples: ShortArray)

data class BLensEvent(
    val type: String,
    val tag: Int?,
    val why: String?,
    val msg: String?,
    val samples: Long?,
    val resumed: Boolean?,
    val spp: Int?,
    val src: String?
)

data class BLensInfo(
    val api: String,
    val name: String,
    val model: String?,
    val src: String?,
    val codecs: List<String>
)

/** Reassembles audio packets of one recording into gap-filled float chunks per BLENS-API.md rules 1–4. */
class AudioReassembler(
    val tag: Int,
    val codec: Int,
    val chunkSamples: Int = 1600,
    val maxGapSamples: Long = 20L * 16000,
    val emit: (FloatArray) -> Unit
) {
    init {
        require(chunkSamples > 0) { "chunkSamples must be positive" }
    }

    var expectedIndex: Long = 0L
        private set
    var silenceInsertedSamples: Long = 0L
        private set

    private val buffer = FloatArray(chunkSamples)
    private var filled = 0

    /** False = dropped (wrong tag/codec or entirely duplicate). Throws IOException if the gap is too long. */
    @Synchronized
    @Throws(IOException::class)
    fun accept(packet: AudioPacket): Boolean {
        if (packet.tag != tag || packet.codec != codec) return false
        val samples = packet.samples
        if (samples.isEmpty()) return false
        val end = packet.firstIndex + samples.size
        if (end <= expectedIndex) return false
        var from = 0
        if (packet.firstIndex < expectedIndex) {
            from = (expectedIndex - packet.firstIndex).toInt()
        } else if (packet.firstIndex > expectedIndex) {
            val gap = packet.firstIndex - expectedIndex
            if (gap > maxGapSamples) {
                throw IOException("B Lens audio gap of ${gap / BLens.SAMPLE_RATE} s is too long.")
            }
            appendZeros(gap)
            silenceInsertedSamples += gap
        }
        for (i in from until samples.size) {
            buffer[filled++] = samples[i] / 32768f
            if (filled == chunkSamples) emitFull()
        }
        expectedIndex = end
        return true
    }

    private fun appendZeros(count: Long) {
        var left = count
        while (left > 0) {
            val n = minOf(left, (chunkSamples - filled).toLong()).toInt()
            java.util.Arrays.fill(buffer, filled, filled + n, 0f)
            filled += n
            left -= n
            if (filled == chunkSamples) emitFull()
        }
    }

    private fun emitFull() {
        emit(buffer.copyOf())
        filled = 0
    }

    /** Emits the partial chunk, if any. */
    @Synchronized
    fun flush() {
        if (filled > 0) {
            emit(buffer.copyOf(filled))
            filled = 0
        }
    }
}
