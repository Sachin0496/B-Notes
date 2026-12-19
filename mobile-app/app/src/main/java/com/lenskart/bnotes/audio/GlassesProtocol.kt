package com.lenskart.bnotes.audio

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * blens/1 over a byte stream (the USB cable via `adb forward`), see protocol/BLENS-API.md,
 * "USB stream mapping". One recording per connection.
 *
 * Framing is `[u16 BE length][channel][body]`, length counting channel + body. Rules on the phone:
 * - A zero length is malformed (IOException). A u16 length cannot exceed [MAX_MESSAGE].
 * - Unknown channels, and INFO/CONTROL after the handshake, are skipped whole so framing stays
 *   aligned (forward compatible). Malformed EVENTS JSON is ignored; a malformed AUDIO packet is an IOException.
 * - EOF before a `stopped` event is never treated as success: complete audio already received is
 *   kept (flushed) and an [EOFException] propagates.
 */
object GlassesProtocol {
    const val CH_INFO = 0x49
    const val CH_CONTROL = 0x43
    const val CH_EVENT = 0x45
    const val CH_AUDIO = 0x41
    const val MAX_MESSAGE = 65535
    const val CHUNK_SAMPLES = 1600

    val GLASSES_LINE: ByteArray = "BLENS/1 GLASSES\n".toByteArray(Charsets.US_ASCII)

    fun readyLine(token: String): ByteArray = "BLENS/1 READY $token\n".toByteArray(Charsets.US_ASCII)

    /** Frames one message. */
    fun message(channel: Int, body: ByteArray): ByteArray {
        val length = body.size + 1
        require(length <= MAX_MESSAGE) { "stream message too long" }
        val out = ByteArray(2 + length)
        out[0] = (length shr 8).toByte()
        out[1] = length.toByte()
        out[2] = channel.toByte()
        body.copyInto(out, 3)
        return out
    }

    class Message(val channel: Int, val body: ByteArray)

    /** Reads one message. Returns null on a clean EOF between messages; EOFException if cut mid-message. */
    fun readMessage(data: DataInputStream): Message? {
        val hi = data.read()
        if (hi < 0) return null
        val lo = data.read()
        if (lo < 0) throw EOFException("truncated length")
        val length = (hi shl 8) or lo
        if (length < 1) throw IOException("Empty glasses message")
        val channel = data.readUnsignedByte()
        val body = ByteArray(length - 1)
        data.readFully(body)
        return Message(channel, body)
    }

    /**
     * Runs one recording: greets with the token, checks the glasses line and INFO, sends START with
     * PCM16 and the given [tag], then turns AUDIO into 1600-sample chunks until a `stopped` event.
     *
     * Returns null when the glasses ended the recording normally (`stopped` with why end/mac/phone),
     * or a user-facing reason when the recording must end with an error (mic failure, `error`,
     * `busy`, wrong API, audio gap too long). Throws IOException when the stream breaks or is malformed.
     * [onStarted] runs once START has been written, after which the caller may send STOP.
     */
    fun receive(
        input: InputStream,
        output: OutputStream,
        token: String,
        tag: Int,
        onStarted: () -> Unit = {},
        onChunk: (FloatArray) -> Unit
    ): String? {
        require(tag in 1..255) { "tag must be 1..255" }
        output.write(readyLine(token))
        output.flush()
        val data = DataInputStream(input.buffered())
        val greeting = ByteArray(GLASSES_LINE.size)
        data.readFully(greeting)
        if (!greeting.contentEquals(GLASSES_LINE)) throw IOException("Unsupported glasses protocol")
        val first = readMessage(data) ?: throw EOFException("Glasses closed before INFO")
        if (first.channel != CH_INFO) throw IOException("Glasses did not send INFO")
        val info = BLens.parseInfo(first.body)
            ?: return "B Lens on the Mac speaks a different version. Update both apps."
        if (info.codecs.isNotEmpty() && "pcm16" !in info.codecs) return "B Lens on the Mac cannot send PCM16 audio."
        output.write(message(CH_CONTROL, BLens.startCommand(tag, BLens.CODEC_PCM16)))
        output.flush()
        onStarted()

        val audio = AudioReassembler(tag, BLens.CODEC_PCM16, CHUNK_SAMPLES, emit = onChunk)
        try {
            while (true) {
                val next = readMessage(data) ?: throw EOFException("Glasses closed the stream")
                when (next.channel) {
                    CH_AUDIO -> {
                        val packet = BLens.parseAudioPacket(next.body)
                        if (packet.tag == tag && packet.firstIndex - audio.expectedIndex > audio.maxGapSamples) {
                            return "Glasses audio paused for too long. Notes use the audio received so far."
                        }
                        audio.accept(packet)
                    }
                    CH_EVENT -> {
                        val event = BLens.parseEvent(next.body) ?: continue
                        if (event.tag != null && event.tag != tag) continue
                        when (event.type) {
                            "stopped" -> return when (event.why) {
                                "mic" -> "The Mac microphone stopped. Check microphone access on the Mac."
                                else -> null // end, mac, phone: write notes from what arrived
                            }
                            "error" -> return event.msg?.takeIf { it.isNotBlank() } ?: "B Lens reported an error."
                            "busy" -> return "B Lens is busy with another phone."
                        }
                    }
                    else -> Unit // INFO again, CONTROL echoes and unknown channels are skipped
                }
            }
        } finally {
            audio.flush()
        }
    }
}
