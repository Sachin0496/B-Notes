// Adapted from litert-community/Nemotron-3-Diarization-LiteRT (OpenMDW-1.1). See LICENSE and NOTICE.
package com.lenskart.bnotes.speech.nemotron

import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.CompiledModel.GpuOptions.Precision
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** Both graph inputs and outputs are float32. The encoder's FP16 suffix denotes weight storage. */
internal class LiteRtEngine(directory: File, mixedPrecision: Boolean, fileMode: Boolean) : Engine {
  // Track individual native objects so a partially compiled model also releases its GPU memory.
  private val handles = mutableListOf<AutoCloseable>()
  private fun <T : AutoCloseable> own(handle: T): T = handle.also { handles.add(it) }

  private inner class Graph(
    env: Environment,
    file: File,
    inputs: List<String>,
    output: String,
    precision: Precision = Precision.FP32,
  ) {
    private val options = CompiledModel.Options(Accelerator.GPU).apply {
      gpuOptions = CompiledModel.GpuOptions(precision = precision)
    }
    private val model = own(CompiledModel.create(file.absolutePath, options, env))
    val ins: Map<String, TensorBuffer> = inputs.associateWith { own(model.createInputBuffer(it)) }
    private val result = own(model.createOutputBuffer(output))
    private val outs = mapOf(output to result)

    fun run(): FloatArray {
      model.run(ins, outs)
      return result.readFloat() // Synchronizes the GPU before the caller advances the cache.
    }
  }

  private val frontend: Graph
  private val encoder: Graph

  init {
    try {
      val env = own(Environment.create())
      check(Accelerator.GPU in env.getAvailableAccelerators()) { "LiteRT GPU is unavailable" }
      frontend = Graph(env, File(directory, FRONTEND), listOf("mel"), "chunk_embeds")
      encoder = Graph(
        env, File(directory, if (fileMode) FILE_ENCODER else ENCODER), listOf("packed_embeds", "attn_bias", "rope_cos", "rope_sin"), "logits",
        if (mixedPrecision) Precision.FP16_WITH_FP32_ACCUM else Precision.FP32,
      )
      // Rotary position inputs are identical across all steps, including after reset().
      val (cos, sin) = ropeTables(if (fileMode) FILE_ROWS else ROWS)
      encoder.ins.getValue("rope_cos").writeFloat(cos)
      encoder.ins.getValue("rope_sin").writeFloat(sin)
    } catch (failure: Throwable) {
      runCatching { close() }.exceptionOrNull()?.let(failure::addSuppressed)
      throw failure
    }
  }

  override fun frontend(mel: FloatArray): FloatArray {
    frontend.ins.getValue("mel").writeFloat(mel)
    return frontend.run()
  }

  override fun encoder(packed: FloatArray, bias: FloatArray): FloatArray {
    encoder.ins.getValue("packed_embeds").writeFloat(packed)
    encoder.ins.getValue("attn_bias").writeFloat(bias)
    return encoder.run()
  }

  override fun close() {
    var failure: Throwable? = null
    for (handle in handles.asReversed()) {
      try {
        handle.close()
      } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
      }
    }
    handles.clear()
    failure?.let { throw it }
  }

  companion object {
    const val FRONTEND = "nemotron3_diar_frontend.tflite"
    const val ENCODER = "nemotron3_diar_encoder_low_latency_fp16.tflite"
    const val FILE_ENCODER = "nemotron3_diar_encoder_offline_fp16.tflite"
    const val FILE_ROWS = 684 // 264 cache + 40 FIFO + 340 current + 40 look-ahead
    const val ROWS = 541 // 264 cache + 264 FIFO + 9 current + 4 look-ahead
    private const val HEAD_DIM = 64

    private fun ropeTables(t: Int): Pair<FloatArray, FloatArray> {
      val half = HEAD_DIM / 2
      val invFreq = FloatArray(half) { 1f / 10000f.pow((2 * it).toFloat() / HEAD_DIM) }
      val c = FloatArray(t * HEAD_DIM)
      val s = FloatArray(t * HEAD_DIM)
      for (p in 0 until t) for (j in 0 until half) {
        val f = p.toFloat() * invFreq[j]
        val cf = cos(f)
        val sf = sin(f)
        c[p * HEAD_DIM + j] = cf
        c[p * HEAD_DIM + half + j] = cf
        s[p * HEAD_DIM + j] = sf
        s[p * HEAD_DIM + half + j] = sf
      }
      return c to s
    }
  }
}
