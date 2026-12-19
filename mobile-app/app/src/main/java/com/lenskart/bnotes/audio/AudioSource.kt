package com.lenskart.bnotes.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Abstraction for live microphone or simulated smart-glasses WAV audio feeds.
 */
interface AudioSource {
    val sampleRate: Int
    fun start(onChunk: (FloatArray) -> Unit)
    fun stop()
}

/**
 * Pure Kotlin PCM16 mono RIFF/WAVE codec supporting header encoding, full read/write,
 * and O(segment) random-access segment slicing for clickable meeting clip replay.
 */
object WavCodec {

    const val HEADER_SIZE_BYTES = 44
    private const val BYTES_PER_SAMPLE_PCM16 = 2

    private data class WavDataInfo(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val dataOffset: Long,
        val dataLength: Long
    )

    fun encodeWavHeader(pcmDataBytes: Int, sampleRate: Int = 16000): ByteArray {
        val safeDataBytes = pcmDataBytes.coerceAtLeast(0)
        val byteRate = sampleRate * BYTES_PER_SAMPLE_PCM16
        val totalChunkSize = 36 + safeDataBytes

        val buffer = ByteBuffer.allocate(HEADER_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put('R'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(totalChunkSize)
        buffer.put('W'.code.toByte())
        buffer.put('A'.code.toByte())
        buffer.put('V'.code.toByte())
        buffer.put('E'.code.toByte())
        buffer.put('f'.code.toByte())
        buffer.put('m'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put(' '.code.toByte())
        buffer.putInt(16) // PCM fmt chunk size
        buffer.putShort(1) // AudioFormat = 1 (PCM)
        buffer.putShort(1) // NumChannels = 1 (mono)
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(BYTES_PER_SAMPLE_PCM16.toShort()) // BlockAlign
        buffer.putShort(16) // BitsPerSample
        buffer.put('d'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.putInt(safeDataBytes)
        return buffer.array()
    }

    fun floatToPcm16Bytes(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * BYTES_PER_SAMPLE_PCM16)
        for (i in samples.indices) {
            val clamped = if (samples[i].isFinite()) samples[i].coerceIn(-1.0f, 1.0f) else 0f
            val pcm = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767)
            val byteIndex = i * 2
            out[byteIndex] = (pcm and 0xFF).toByte()
            out[byteIndex + 1] = ((pcm shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun pcm16BytesToFloat(bytes: ByteArray, length: Int = bytes.size, channels: Int = 1): FloatArray {
        val safeChannels = channels.coerceAtLeast(1)
        val frameBytes = safeChannels * BYTES_PER_SAMPLE_PCM16
        val safeLength = length.coerceIn(0, bytes.size)
        val frameCount = safeLength / frameBytes
        val out = FloatArray(frameCount)

        for (frame in 0 until frameCount) {
            val frameStart = frame * frameBytes
            var sum = 0f
            for (ch in 0 until safeChannels) {
                val idx = frameStart + ch * 2
                val lo = bytes[idx].toInt() and 0xFF
                val hi = bytes[idx + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                sum += sample / 32768f
            }
            out[frame] = (sum / safeChannels).coerceIn(-1.0f, 1.0f)
        }
        return out
    }

    fun writeWav16Mono(file: File, samples: FloatArray, sampleRate: Int = 16000) {
        file.parentFile?.mkdirs()
        val pcmBytes = floatToPcm16Bytes(samples)
        val header = encodeWavHeader(pcmBytes.size, sampleRate)
        BufferedOutputStream(FileOutputStream(file)).use { out ->
            out.write(header)
            out.write(pcmBytes)
            out.flush()
        }
    }

    fun readWav16Mono(file: File): Pair<Int, FloatArray> {
        require(file.isFile) { "WAV file does not exist: ${file.absolutePath}" }
        RandomAccessFile(file, "r").use { raf ->
            val info = parseWavHeader(raf)
            if (info.dataLength <= 0L) {
                return info.sampleRate to FloatArray(0)
            }
            require(info.dataLength <= Int.MAX_VALUE) { "WAV data chunk too large for in-memory read" }
            val bytes = ByteArray(info.dataLength.toInt())
            raf.seek(info.dataOffset)
            raf.readFully(bytes)
            return info.sampleRate to pcm16BytesToFloat(bytes, bytes.size, info.channels)
        }
    }

    fun readWavSegment(file: File, startSec: Double, endSec: Double): Pair<Int, FloatArray> {
        require(file.isFile) { "WAV file does not exist: ${file.absolutePath}" }
        RandomAccessFile(file, "r").use { raf ->
            val info = parseWavHeader(raf)
            val bytesPerFrame = info.channels * BYTES_PER_SAMPLE_PCM16
            val totalFrames = info.dataLength / bytesPerFrame
            if (totalFrames <= 0L || endSec <= startSec) {
                return info.sampleRate to FloatArray(0)
            }

            val startFrame = (startSec.coerceAtLeast(0.0) * info.sampleRate).toLong().coerceIn(0L, totalFrames)
            val endFrame = (endSec.coerceAtLeast(0.0) * info.sampleRate).toLong().coerceIn(startFrame, totalFrames)
            val frameCount = endFrame - startFrame
            if (frameCount <= 0L) {
                return info.sampleRate to FloatArray(0)
            }

            val byteCount = frameCount * bytesPerFrame
            require(byteCount <= Int.MAX_VALUE) { "Requested WAV segment too large" }
            val bytes = ByteArray(byteCount.toInt())
            raf.seek(info.dataOffset + startFrame * bytesPerFrame)
            raf.readFully(bytes)
            return info.sampleRate to pcm16BytesToFloat(bytes, bytes.size, info.channels)
        }
    }

    internal fun readSampleRate(file: File): Int {
        RandomAccessFile(file, "r").use { raf ->
            return parseWavHeader(raf).sampleRate
        }
    }

    private fun parseWavHeader(raf: RandomAccessFile): WavDataInfo {
        if (raf.length() < 12L) {
            throw IllegalArgumentException("Invalid WAV file: shorter than 12 bytes")
        }
        val riffHeader = ByteArray(12)
        raf.seek(0L)
        raf.readFully(riffHeader)

        val riffTag = String(riffHeader, 0, 4, Charsets.US_ASCII)
        val waveTag = String(riffHeader, 8, 4, Charsets.US_ASCII)
        if (riffTag != "RIFF" || waveTag != "WAVE") {
            throw IllegalArgumentException("Invalid WAV file: missing RIFF/WAVE header")
        }

        var pos = 12L
        val fileLen = raf.length()
        var foundFmt = false
        var sampleRate = 16000
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1L
        var dataLength = 0L

        val chunkHeader = ByteArray(8)
        while (pos + 8L <= fileLen) {
            raf.seek(pos)
            raf.readFully(chunkHeader)
            val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
                .toLong() and 0xFFFFFFFFL
            val chunkDataPos = pos + 8L

            if (chunkId == "fmt ") {
                if (chunkSize < 16L || chunkDataPos + 16L > fileLen) {
                    throw IllegalArgumentException("Invalid WAV file: truncated fmt chunk")
                }
                val fmtBytes = ByteArray(16)
                raf.seek(chunkDataPos)
                raf.readFully(fmtBytes)
                val fmtBuf = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                val audioFormat = fmtBuf.getShort(0).toInt() and 0xFFFF
                channels = fmtBuf.getShort(2).toInt() and 0xFFFF
                sampleRate = fmtBuf.getInt(4)
                bitsPerSample = fmtBuf.getShort(14).toInt() and 0xFFFF
                if (audioFormat != 1) {
                    throw IllegalArgumentException("Unsupported WAV format: $audioFormat (only PCM=1 supported)")
                }
                if (bitsPerSample != 16) {
                    throw IllegalArgumentException("Unsupported WAV bit depth: $bitsPerSample (only 16-bit supported)")
                }
                if (channels < 1 || sampleRate <= 0) {
                    throw IllegalArgumentException("Invalid WAV channels ($channels) or sampleRate ($sampleRate)")
                }
                foundFmt = true
            } else if (chunkId == "data") {
                dataOffset = chunkDataPos
                dataLength = chunkSize.coerceAtMost((fileLen - chunkDataPos).coerceAtLeast(0L))
                if (foundFmt) break
            }

            // RIFF chunks are word-aligned (pad byte when odd size)
            val paddedSize = chunkSize + (chunkSize and 1L)
            pos = chunkDataPos + paddedSize
        }

        if (!foundFmt || dataOffset < 0L) {
            throw IllegalArgumentException("Invalid WAV file: missing fmt or data chunk")
        }

        return WavDataInfo(
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            dataOffset = dataOffset,
            dataLength = dataLength
        )
    }
}

/**
 * Constant-RAM streaming PCM16 mono WAV recorder. Writes chunks directly to disk
 * and patches the 44-byte RIFF/WAVE header cleanly on [close]. Safe for 60+ minute meetings.
 */
class WavRecorder(
    val outputFile: File,
    val sampleRate: Int = 16000
) : Closeable {

    private var outStream: BufferedOutputStream?
    private var pcmBytesWritten: Long = 0L
    private var closed: Boolean = false

    init {
        outputFile.parentFile?.mkdirs()
        outStream = BufferedOutputStream(FileOutputStream(outputFile)).also { stream ->
            stream.write(WavCodec.encodeWavHeader(pcmDataBytes = 0, sampleRate = sampleRate))
        }
    }

    val durationSec: Double
        @Synchronized get() = pcmBytesWritten.toDouble() / (2.0 * sampleRate.toDouble())

    @Synchronized
    fun writeChunk(samples: FloatArray) {
        if (closed || samples.isEmpty()) return
        val stream = outStream ?: return
        val bytes = WavCodec.floatToPcm16Bytes(samples)
        stream.write(bytes)
        pcmBytesWritten += bytes.size.toLong()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            outStream?.flush()
            outStream?.close()
        } finally {
            outStream = null
        }

        val safeBytes = pcmBytesWritten.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.seek(0L)
            raf.write(WavCodec.encodeWavHeader(pcmDataBytes = safeBytes, sampleRate = sampleRate))
        }
    }
}

/** Android's initialized and recording states are independent. */
internal interface PhoneRecorder : Closeable {
    fun start(): Boolean
    fun read(buffer: ShortArray, offset: Int): Int
    val silenced: Boolean
}

// Only retry failures from opening or starting the hardware. A downstream
// exception must never reopen the microphone and deliver the same audio twice.
private inline fun <T> tryPhoneInput(source: Int, action: () -> T): T? = try {
    action()
} catch (e: IllegalStateException) {
    Log.w("PhoneMicSource", "Recorder failed for source $source", e)
    null
} catch (e: IllegalArgumentException) {
    Log.w("PhoneMicSource", "Unsupported recorder configuration for source $source", e)
    null
}

/** Keep capture independent of the decoder. Only the recording thread owns and releases each input. */
internal fun capturePhonePcm(
    sampleRate: Int,
    chunkSamples: Int,
    open: (Int) -> PhoneRecorder?,
    onChunk: (FloatArray) -> Unit,
    running: () -> Boolean = { !Thread.currentThread().isInterrupted },
    waitForAudio: () -> Unit = { Thread.sleep(20L) }
): String? {
    val buffer = ShortArray(chunkSamples)
    var failure = "Could not start the phone microphone. Close other recording apps and try again."
    for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
        if (!running()) return null
        try {
            val recorder = tryPhoneInput(source) { open(source) } ?: continue
            recorder.use {
                if (!running()) return null
                if (tryPhoneInput(source) { recorder.start() } != true) return@use
                var filled = 0
                var idleReads = 0
                var zeros = 0L
                var heardInput = false
                while (running()) {
                    val n = recorder.read(buffer, filled)
                    if (n == 0 && ++idleReads < 100) {
                        waitForAudio()
                        continue
                    }
                    if (n <= 0) {
                        if (filled > 0 && running()) onChunk(FloatArray(filled) { i -> buffer[i] / 32768f })
                        failure = "The phone microphone stopped delivering audio. Check microphone access and try again."
                        break
                    }
                    idleReads = 0
                    filled += n
                    if (filled < buffer.size) continue
                    filled = 0
                    if (buffer.all { sample -> sample == 0.toShort() }) {
                        zeros += buffer.size
                        if (zeros >= sampleRate / 2 && recorder.silenced) {
                            return "Android muted the microphone. Check Microphone access and close other recording apps."
                        }
                    } else {
                        zeros = 0
                        heardInput = true
                    }
                    if (!running()) return null
                    onChunk(FloatArray(buffer.size) { i -> buffer[i] / 32768f })
                    // A broken voice-recognition route can start successfully and
                    // return only digital zeros. Keep even the quietest nonzero PCM.
                    if (!heardInput && zeros >= 2L * sampleRate &&
                        source == MediaRecorder.AudioSource.VOICE_RECOGNITION) break
                }
            }
        } catch (_: SecurityException) {
            return "Microphone permission is off. Allow it in Settings → Apps → B-Notes → Permissions."
        }
    }
    return failure.takeIf { running() }
}

/** 16 kHz mono PCM16 capture for the same streaming path as the glasses. */
class PhoneMicSource(
    override val sampleRate: Int = 16000,
    val chunkSamples: Int = 1600,
    context: Context? = null,
    private val onError: (String) -> Unit = {}
) : AudioSource {
    private val audioManager = context?.getSystemService(AudioManager::class.java)
    @Volatile private var workerThread: Thread? = null

    @Synchronized
    override fun start(onChunk: (FloatArray) -> Unit) {
        if (workerThread?.isAlive == true) return
        val worker = Thread({
            val reason = try {
                capturePhonePcm(sampleRate, chunkSamples, ::openRecorder, onChunk)
            } catch (_: InterruptedException) {
                return@Thread
            } catch (e: Exception) {
                Log.e("PhoneMicSource", "Microphone capture failed", e)
                "Phone microphone stopped unexpectedly. Check microphone access and try again."
            }
            if (reason != null && !Thread.currentThread().isInterrupted) onError(reason)
        }, "BNotes-PhoneMic")
        worker.isDaemon = true
        workerThread = worker
        worker.start()
    }

    override fun stop() {
        val worker = workerThread ?: return
        worker.interrupt()
        if (worker !== Thread.currentThread()) {
            try {
                worker.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecorder(source: Int): PhoneRecorder? {
        val minimum = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = AudioRecord(
            source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum, chunkSamples * 2 * 4)
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        return object : PhoneRecorder {
            override fun start(): Boolean {
                // Prefer the handset even when an accessory is connected. This
                // preference is scoped to this AudioRecord, never global routing.
                audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    ?.let { record.setPreferredDevice(it) }
                record.startRecording()
                return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }

            // Poll so a driver returning no data cannot block Stop or a retry.
            override fun read(buffer: ShortArray, offset: Int): Int =
                record.read(buffer, offset, buffer.size - offset, AudioRecord.READ_NON_BLOCKING)

            override val silenced: Boolean
                get() = audioManager?.isMicrophoneMute == true ||
                    (Build.VERSION.SDK_INT >= 29 && record.activeRecordingConfiguration?.isClientSilenced == true)

            override fun close() {
                try {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                } finally {
                    record.release()
                }
            }
        }
    }
}

/**
 * Replays a 16-bit mono PCM WAV file in fixed chunks to simulate smart-glasses audio input.
 */
class SimulatedGlassesWavSource(
    val wavFile: File,
    val realtime: Boolean = true,
    val chunkSamples: Int = 1600
) : AudioSource {

    companion object {
        private const val TAG = "SimGlassesWavSource"
    }

    override val sampleRate: Int = try {
        if (wavFile.isFile) WavCodec.readSampleRate(wavFile) else 16000
    } catch (_: Exception) {
        16000
    }

    @Volatile
    private var running = false
    private var workerThread: Thread? = null

    override fun start(onChunk: (FloatArray) -> Unit) {
        if (running) return
        if (!wavFile.isFile) {
            Log.e(TAG, "Simulated glasses WAV file not found: ${wavFile.absolutePath}")
            return
        }
        running = true
        workerThread = Thread({
            try {
                val (fileRate, samples) = WavCodec.readWav16Mono(wavFile)
                val effectiveRate = fileRate.coerceAtLeast(1)
                var offset = 0
                var nextEmitNs = System.nanoTime()

                while (running && offset < samples.size) {
                    val end = (offset + chunkSamples).coerceAtMost(samples.size)
                    val chunk = samples.copyOfRange(offset, end)
                    onChunk(chunk)
                    offset = end

                    if (realtime && running && offset < samples.size) {
                        val chunkDurationNs = (chunk.size.toLong() * 1_000_000_000L) / effectiveRate.toLong()
                        nextEmitNs += chunkDurationNs
                        val sleepNs = nextEmitNs - System.nanoTime()
                        if (sleepNs > 1_000_000L) {
                            Thread.sleep(sleepNs / 1_000_000L)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                Log.e(TAG, "Error streaming simulated glasses WAV", t)
            } finally {
                running = false
            }
        }, "BNotes-SimGlasses").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        running = false
        workerThread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        workerThread = null
    }
}

/**
 * Plays `[startSec, endSec]` segments directly from any saved meeting WAV using Android [AudioTrack].
 */
class AudioClipPlayer {

    companion object {
        private const val TAG = "AudioClipPlayer"
        private const val WRITE_CHUNK_SAMPLES = 1600
    }

    @Volatile
    private var playing = false
    private var playbackThread: Thread? = null
    private var activeTrack: AudioTrack? = null

    fun playSegment(
        wavFile: File,
        startSec: Double,
        endSec: Double,
        onComplete: (() -> Unit)? = null
    ) {
        stop()
        if (!wavFile.isFile || endSec <= startSec) {
            onComplete?.invoke()
            return
        }

        playing = true
        playbackThread = Thread({
            var track: AudioTrack? = null
            try {
                val (sampleRate, segment) = WavCodec.readWavSegment(wavFile, startSec, endSec)
                if (!playing || segment.isEmpty()) return@Thread

                val minBufBytes = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = maxOf(
                    if (minBufBytes > 0) minBufBytes else WRITE_CHUNK_SAMPLES * 2,
                    WRITE_CHUNK_SAMPLES * 2 * 2
                )

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                activeTrack = track
                track.play()

                val pcmBytes = WavCodec.floatToPcm16Bytes(segment)
                val chunkBytes = WRITE_CHUNK_SAMPLES * 2
                var offset = 0
                while (playing && offset < pcmBytes.size) {
                    val toWrite = minOf(chunkBytes, pcmBytes.size - offset)
                    val written = track.write(pcmBytes, offset, toWrite)
                    if (written < 0) {
                        Log.w(TAG, "AudioTrack.write returned error code $written")
                        break
                    }
                    offset += written
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                Log.e(TAG, "Error playing WAV clip segment [$startSec, $endSec]", t)
            } finally {
                if (track != null) {
                    try {
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.stop()
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        track.release()
                    } catch (_: Exception) {
                    }
                }
                if (activeTrack === track) {
                    activeTrack = null
                }
                playing = false
                onComplete?.invoke()
            }
        }, "BNotes-ClipPlayer").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        playing = false
        activeTrack?.let { track ->
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            } catch (_: Exception) {
            }
        }
        playbackThread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        playbackThread = null
        activeTrack = null
    }
}
