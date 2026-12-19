// Adapted from litert-community/Nemotron-3-Diarization-LiteRT (OpenMDW-1.1). See LICENSE and NOTICE.
package com.lenskart.bnotes.speech.nemotron

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln

/**
 * Streaming state of Nemotron-3-Diarization (batch 1): the Arrival-Order Speaker Cache and the FIFO of the most
 * recent encoder frames, a port of transformers' `Nemotron3DiarizationSpeakerCache` (update, _pool_probs,
 * _get_frame_scores, _boost_scores, _compress).
 *
 * The fp32 arithmetic follows torch's CPU order where it decides exact ties: sigmoid = 1 / (1 + exp(-x)),
 * avg_pool = sequential sum of 8 then / 8, the sum over 8 speakers = four pair accumulators (s, s + 4) combined
 * left to right. torch.topk breaks exact ties in an unspecified order; here the lower index wins. Differences left
 * (torch's vectorized exp / log round a few % of values 1 ulp apart) can flip a selection only at a 1-ulp tie.
 */
internal class SpeakerCache(private val silence: FloatArray, fileMode: Boolean) {
  private val fifoLength = if (fileMode) 40 else 264
  private val updatePeriod = if (fileMode) 300 else 222
  private val hidden = silence.size
  private val budget = CACHE_LENGTH / NUM_SPEAKERS - NUM_SILENCE
  private val minPositiveScores = floor(budget * MIN_POSITIVE_SCORES_RATE).toInt()
  private val numStrong = floor(budget * STRONG_BOOST_RATE).toInt()
  private val numWeak = floor(budget * WEAK_BOOST_RATE).toInt()

  // Graph B's input is also our persistent state: [cache | FIFO | new rows | padding].
  // Most steps only advance the FIFO end. Compression needs scratch space because
  // selections are speaker-ordered and a frame may be selected more than once.
  private var cacheSize = 0
  private var fifoSize = 0
  private val selected = FloatArray(CACHE_LENGTH * hidden)
  private val savedProbs = FloatArray(CACHE_LENGTH * NUM_SPEAKERS)

  val rows: Int get() = cacheSize + fifoSize

  fun reset() {
    cacheSize = 0
    fifoSize = 0
  }

  fun update(packed: FloatArray, logits: FloatArray, chunkRows: Int) {
    fifoSize += chunkRows
    if (fifoSize <= fifoLength) return
    val popped = minOf(fifoSize, maxOf(updatePeriod, fifoSize - fifoLength))
    fifoSize -= popped
    val candidates = cacheSize + popped
    if (candidates <= CACHE_LENGTH) {
      cacheSize = candidates
      return
    }

    // Before the first compression, the cache is in time order and gets fresh estimates.
    // After it, only newly popped FIFO rows are pooled. Stored scores follow their rows.
    val p = FloatArray(candidates * NUM_SPEAKERS)
    val first = if (cacheSize == CACHE_LENGTH) CACHE_LENGTH else 0
    if (first > 0) savedProbs.copyInto(p)
    for (r in first until candidates) {
      for (s in 0 until NUM_SPEAKERS) {
        var acc = 0f
        for (j in 0 until SUBSAMPLING) acc += sigmoid(logits[((r * SUBSAMPLING) + j) * NUM_SPEAKERS + s])
        p[r * NUM_SPEAKERS + s] = acc / SUBSAMPLING
      }
    }
    val indices = compress(p, candidates)
    savedProbs.fill(0f)
    for ((r, f) in indices.withIndex()) {
      if (f == candidates) {
        silence.copyInto(selected, r * hidden)
      } else {
        packed.copyInto(selected, r * hidden, f * hidden, (f + 1) * hidden)
        p.copyInto(savedProbs, r * NUM_SPEAKERS, f * NUM_SPEAKERS, (f + 1) * NUM_SPEAKERS)
      }
    }
    selected.copyInto(packed)
    packed.copyInto(packed, CACHE_LENGTH * hidden, candidates * hidden, (candidates + fifoSize) * hidden)
    cacheSize = CACHE_LENGTH
  }

  /** Frame scores [frames, 8]: log-likelihood ratio of "only this speaker", -inf for non-speech / weak frames. */
  private fun frameScores(p: FloatArray, frames: Int): FloatArray {
    val scores = FloatArray(frames * NUM_SPEAKERS)
    val lp = FloatArray(NUM_SPEAKERS)
    val lc = FloatArray(NUM_SPEAKERS)
    for (f in 0 until frames) {
      for (s in 0 until NUM_SPEAKERS) {
        val v = p[f * NUM_SPEAKERS + s]
        lp[s] = ln(maxOf(v, THRESHOLD))
        lc[s] = ln(maxOf(1f - v, THRESHOLD))
      }
      // torch's sum over the 8 speakers: pair accumulators (s, s + 4), combined left to right
      val sum = (((lc[0] + lc[4]) + (lc[1] + lc[5])) + (lc[2] + lc[6])) + (lc[3] + lc[7])
      for (s in 0 until NUM_SPEAKERS) {
        val speech = p[f * NUM_SPEAKERS + s] > 0.5f
        scores[f * NUM_SPEAKERS + s] = if (speech) ((lp[s] - lc[s]) + sum) - LOG_HALF else NEG_INF
      }
    }
    for (s in 0 until NUM_SPEAKERS) {
      var positive = 0
      for (f in 0 until frames) if (scores[f * NUM_SPEAKERS + s] > 0f) positive++
      if (positive < minPositiveScores) continue
      for (f in 0 until frames) {
        val i = f * NUM_SPEAKERS + s
        // not positive but speech -> dropped (non-speech is -inf already)
        if (!(scores[i] > 0f) && p[i] > 0.5f) scores[i] = NEG_INF
      }
    }
    return scores
  }

  /** Adds [boost] to the [k] best frames of every speaker. */
  private fun boost(scores: FloatArray, frames: Int, k: Int, boost: Float) {
    val col = FloatArray(frames)
    for (s in 0 until NUM_SPEAKERS) {
      for (f in 0 until frames) col[f] = scores[f * NUM_SPEAKERS + s]
      val order = topK(col, frames, minOf(k, frames))
      for (j in 0 until minOf(k, frames)) {
        val i = order[j] * NUM_SPEAKERS + s
        scores[i] = scores[i] + boost
      }
    }
  }

  /** Keeps [CACHE_LENGTH] frames grouped by speaker; returns the candidate index per slot ([m] = silence). */
  private fun compress(p: FloatArray, m: Int): IntArray {
    val scores = frameScores(p, m)
    // frames beyond the cache capacity are the ones popped from the FIFO
    for (f in CACHE_LENGTH until m) for (s in 0 until NUM_SPEAKERS) {
      val i = f * NUM_SPEAKERS + s
      scores[i] = scores[i] + LATEST_BOOST
    }
    boost(scores, m, numStrong, STRONG_BOOST)
    boost(scores, m, numWeak, WEAK_BOOST)
    // speaker-major flat scores, NUM_SILENCE (+inf) silence slots after every speaker's frames
    val scored = m + NUM_SILENCE
    val flat = FloatArray(NUM_SPEAKERS * scored)
    for (s in 0 until NUM_SPEAKERS) {
      for (f in 0 until m) flat[s * scored + f] = scores[f * NUM_SPEAKERS + s]
      for (f in m until scored) flat[s * scored + f] = Float.POSITIVE_INFINITY
    }
    val order = topK(flat, flat.size, CACHE_LENGTH)
    val sentinel = flat.size
    val picked = IntArray(CACHE_LENGTH) { if (flat[order[it]] == NEG_INF) sentinel else order[it] }
    picked.sort()
    return IntArray(CACHE_LENGTH) { if (picked[it] == sentinel) m else minOf(picked[it] % scored, m) }
  }

  companion object {
    const val NUM_SPEAKERS = 8
    const val SUBSAMPLING = 8
    const val CACHE_LENGTH = 264
    const val NUM_SILENCE = 1
    const val THRESHOLD = 0.25f
    const val MIN_POSITIVE_SCORES_RATE = 0.5
    const val STRONG_BOOST_RATE = 0.75
    const val WEAK_BOOST_RATE = 1.5
    const val LATEST_BOOST = 0.05f
    val LOG_HALF = ln(0.5).toFloat()
    val STRONG_BOOST = (-2.0 * ln(0.5)).toFloat()
    val WEAK_BOOST = (-ln(0.5)).toFloat()
    const val NEG_INF = Float.NEGATIVE_INFINITY

    fun sigmoid(x: Float): Float = 1f / (1f + exp(-x))

    /** Indices of the [k] largest of values[0, n), best first; equal values keep the lower index first. */
    fun topK(values: FloatArray, n: Int, k: Int): IntArray {
      val idx = (0 until n).sortedWith { a, b ->
        val c = values[b].compareTo(values[a])
        if (c != 0) c else a.compareTo(b)
      }
      return IntArray(k) { idx[it] }
    }

  }
}
