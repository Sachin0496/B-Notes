// Adapted from litert-community/Nemotron-3-Diarization-LiteRT (OpenMDW-1.1). See LICENSE and NOTICE.
package com.lenskart.bnotes.speech.nemotron

import com.lenskart.bnotes.speech.DiarizationSpan
import com.lenskart.bnotes.speech.StreamingSpeakers
import com.lenskart.bnotes.speech.nemotron.MelFrontend.Companion.FRAMES
import com.lenskart.bnotes.speech.nemotron.MelFrontend.Companion.STEP
import com.lenskart.bnotes.speech.nemotron.SpeakerCache.Companion.NUM_SPEAKERS
import com.lenskart.bnotes.speech.nemotron.SpeakerCache.Companion.SUBSAMPLING
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Graph boundary for replaying the host loop independently of the Android GPU runtime. */
internal interface Engine : AutoCloseable {
  fun frontend(mel: FloatArray): FloatArray
  fun encoder(packed: FloatArray, bias: FloatArray): FloatArray
}

/**
 * One stream of mono, 16 kHz float PCM on a single worker thread, including construction and close.
 * Use the same push loop for recordings. Each result covers new 10 ms frames only, ordered by
 * absolute start time. A continuous speaker may have adjacent fragments in successive results.
 */
class NemotronDiarizer internal constructor(
  modelsDir: File,
  private val fileMode: Boolean,
  createEngine: (File) -> Engine,
) : StreamingSpeakers {
  internal constructor(modelsDir: File, createEngine: (File) -> Engine) : this(modelsDir, false, createEngine)

  constructor(modelsDir: File) : this(modelsDir, mixedPrecision = false)

  /** Optional faster encoder with FP16 operations and FP32 accumulation. The frontend stays FP32. */
  constructor(modelsDir: File, mixedPrecision: Boolean) : this(modelsDir, mixedPrecision, fileMode = false)

  /** File mode scores up to 27.2 seconds per encoder call and keeps at most 40 rows of future context. */
  constructor(modelsDir: File, mixedPrecision: Boolean = false, fileMode: Boolean) :
    this(modelsDir, fileMode, { LiteRtEngine(it, mixedPrecision, fileMode) })

  private val directory = File(modelsDir, DIRECTORY).also {
    require(available(modelsDir, fileMode)) { "Incomplete Nemotron speaker model in $it" }
  }
  private val mel = MelFrontend(table(FILTERS), table(HANN))
  private val cache = SpeakerCache(table(SILENCE), fileMode)
  private val rows = if (fileMode) LiteRtEngine.FILE_ROWS else LiteRtEngine.ROWS
  private val packed = FloatArray(rows * HIDDEN)
  private val bias = FloatArray(rows)
  private val file = if (fileMode) FileChunks() else null
  private val engine = createEngine(directory)
  private var emittedFrames = 0L
  private var finished = false
  private var closed = false

  /** End of the last finalized model frame, including non-speech. Excludes unscored look-ahead. */
  val processedSeconds: Double get() = emittedFrames / 100.0

  override fun push(samples: FloatArray): List<DiarizationSpan> {
    check(!closed && !finished) { "Diarizer is closed or finished" }
    if (samples.size < mel.remaining) {
      mel.append(samples, 0, samples.size)
      return emptyList()
    }
    val result = mutableListOf<DiarizationSpan>()
    var offset = 0
    while (offset < samples.size) {
      val count = minOf(samples.size - offset, mel.remaining)
      mel.append(samples, offset, count)
      offset += count
      if (mel.remaining == 0) {
        val embeds = engine.frontend(mel.frames(FRAMES))
        if (file != null) {
          file.append(embeds, result)
          mel.advance(FRAMES)
        } else {
          encode(embeds, FRAMES / SUBSAMPLING, STEP, result, more = true)
          mel.advance(STEP)
        }
      }
    }
    return result
  }

  /** Flush the remaining frames once, limiting look-ahead to real audio. */
  override fun finish(): List<DiarizationSpan> {
    check(!closed) { "Diarizer is closed" }
    if (finished) return emptyList()
    finished = true
    val frames = mel.finalFrames
    val result = mutableListOf<DiarizationSpan>()
    if (file != null) {
      file.finish(frames, result)
    } else if (frames > 0) {
      val count = (frames + SUBSAMPLING - 1) / SUBSAMPLING
      encode(engine.frontend(mel.frames(frames)), count, frames, result, more = false)
    }
    return result
  }

  /** Start a new independent recording without recompiling either graph. */
  override fun reset() {
    check(!closed) { "Diarizer is closed" }
    mel.reset()
    cache.reset()
    file?.reset()
    emittedFrames = 0L
    finished = false
  }

  /**
   * The file graph consumes 340 rows plus up to 40 look-ahead rows. Graph A produces
   * 13 rows at a time. Keep the extra rows and use them exactly once in the next step.
   */
  private inner class FileChunks {
    private val pending = FloatArray((FILE_WINDOW + FRAMES / SUBSAMPLING + 1) * HIDDEN)
    private var size = 0

    fun reset() { size = 0 }

    fun append(embeds: FloatArray, out: MutableList<DiarizationSpan>) {
      add(embeds, FRAMES / SUBSAMPLING)
      if (size >= FILE_WINDOW) {
        encode(pending, FILE_WINDOW, FILE_STEP * SUBSAMPLING, out, more = true)
        advance()
      }
    }

    fun finish(tail: Int, out: MutableList<DiarizationSpan>) {
      var valid = size * SUBSAMPLING + tail
      if (valid == 0) return
      // The upstream processor appends one zero mel frame after the last full hop.
      // When that starts a new 104-frame block it requires an all-zero frontend call.
      add(engine.frontend(mel.frames(tail)), minOf(tail / SUBSAMPLING + 1, FRAMES / SUBSAMPLING))
      if (tail == FRAMES) add(engine.frontend(mel.frames(0)), 1)
      while (valid > 0) {
        val count = minOf(size, FILE_WINDOW)
        val emit = minOf(valid, FILE_STEP * SUBSAMPLING)
        // Mask the last key only if its entire eight-frame row is padding. That row
        // still participates in the head convolution, unlike the unused graph tail.
        val masked = count * SUBSAMPLING - valid == SUBSAMPLING
        encode(pending, count, emit, out, more = valid > emit, maskLast = masked)
        valid -= emit
        if (valid > 0) advance()
      }
    }

    private fun add(embeds: FloatArray, count: Int) {
      embeds.copyInto(pending, size * HIDDEN, 0, count * HIDDEN)
      size += count
    }

    private fun advance() {
      pending.copyInto(pending, 0, FILE_STEP * HIDDEN, size * HIDDEN)
      size -= FILE_STEP
    }
  }

  private fun encode(
    embeds: FloatArray,
    count: Int,
    emit: Int,
    result: MutableList<DiarizationSpan>,
    more: Boolean,
    maskLast: Boolean = false,
  ) {
    val cached = cache.rows
    val length = cached + count
    embeds.copyInto(packed, cached * HIDDEN, 0, count * HIDDEN)
    packed.fill(0f, length * HIDDEN)
    bias.fill(0f, 0, length)
    bias.fill(if (fileMode) -32768f else -30000f, length)
    if (maskLast) bias[length - 1] = -16384f
    val logits = engine.encoder(packed, bias)
    val first = cached * SUBSAMPLING
    // Scan each speaker independently. Simultaneous voices produce overlapping intervals.
    val spans = mutableListOf<DiarizationSpan>()
    for (speaker in 0 until NUM_SPEAKERS) {
      var start = -1
      for (i in 0..emit) {
        val active = if (i < emit) {
          val score = logits[(first + i) * NUM_SPEAKERS + speaker]
          check(score.isFinite()) { "Non-finite Nemotron speaker score" }
          SpeakerCache.sigmoid(score) > 0.5f
        } else false
        if (active && start < 0) start = i
        if (!active && start >= 0) {
          spans += DiarizationSpan((emittedFrames + start) / 100.0, (emittedFrames + i) / 100.0, speaker)
          start = -1
        }
      }
    }
    spans.sortWith(compareBy({ it.startSec }, { it.rawSpeakerId }))
    result.addAll(spans)
    if (more) cache.update(packed, logits, emit / SUBSAMPLING)
    emittedFrames += emit
  }

  override fun close() {
    if (closed) return
    closed = true
    engine.close()
  }

  private fun table(name: String): FloatArray {
    val data = ByteBuffer.wrap(File(directory, name).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(data.remaining()).also { data.get(it) }
  }

  companion object {
    private const val DIRECTORY = "diarization-nemotron"
    private const val HIDDEN = 512
    private const val FILE_STEP = 340
    private const val FILE_WINDOW = FILE_STEP + 40
    private const val FILTERS = "frontend_mel128_257.bin"
    private const val HANN = "hann400.bin"
    private const val SILENCE = "silence_embeds.bin"
    private val files = mapOf(
      LiteRtEngine.FRONTEND to 2_098_556L,
      FILTERS to 128L * 257 * 4,
      HANN to 400L * 4,
      SILENCE to HIDDEN * 4L,
    )

    /** Cheap local readiness check. The host-side fetch script verifies SHA-256 before deployment. */
    fun isAvailable(modelsDir: File): Boolean = available(modelsDir, fileMode = false)
    fun isFileModeAvailable(modelsDir: File): Boolean = available(modelsDir, fileMode = true)

    private fun available(modelsDir: File, fileMode: Boolean): Boolean {
      val directory = File(modelsDir, DIRECTORY)
      fun matches(name: String, bytes: Long): Boolean {
        val file = File(directory, name)
        return file.isFile && file.canRead() && file.length() == bytes
      }
      if (!files.all { (name, bytes) -> matches(name, bytes) }) return false
      return if (fileMode) matches(LiteRtEngine.FILE_ENCODER, 198_694_768L)
      else matches(LiteRtEngine.ENCODER, 198_693_728L)
    }
  }
}
