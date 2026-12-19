// Adapted from litert-community/Nemotron-3-Diarization-LiteRT (OpenMDW-1.1). See LICENSE and NOTICE.
package com.lenskart.bnotes.speech.nemotron

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Log-mel front end of Nemotron-3-Diarization on a continuous 16 kHz stream, a 1:1 port of the transformers feature
 * extractor as mirrored in scripts/extract_frontend.py (`mel_mirror`) and scripts/host_loop.py.
 *
 * preemphasis y[n] = x[n] - 0.97 x[n-1] (y[0] = x[0]) -> frame i = y[160i-256, 160i+256), samples outside the stream
 * are zero -> hann(400, periodic=False) centered in the 512-sample frame (offset 56) -> fp32 real FFT (512)
 * -> |X|^2 as the processor rounds it (sqrt(re^2 + im^2), then squared) -> slaney mel filters [128, 257]
 * -> log(x + 2^-24). No normalization.
 *
 * The FFT is pocketfft's real FFTPACK plan in the processor's op order (torch.stft runs pocketfft): factors
 * [2, 4, 4, 4, 4], radf4 x 4 then radf2, twiddles cos / sin(2 pi k / 512) rounded to fp32, and the complex twiddle
 * products with one rounding (c * e + d * f as a fused multiply-add, as torch's build computes them). Bit-equal to
 * torch.fft.rfft on the Mac; any other fp32 FFT is within rounding of it but moves quiet mel bins (energy near
 * the 2^-24 guard) by up to ~3e-4 in the log domain.
 *
 * The processor computes the first streaming chunk with centered windows and the later ones uncentered, from audio
 * that starts 256 samples before their first frame; both give exactly the frames of the continuous stream (a chunk's
 * pre-emphasis restart lands on a zero-weight window sample), so every frame is computed once and cached. A frame is
 * final once the last sample under its non-zero window (160i + 198) has arrived, or when the stream is closed.
 */
internal class MelFrontend(private val melFilters: FloatArray, hann: FloatArray) {

  private val window = FloatArray(N_FFT)
  private val twiddles = arrayOfNulls<FloatArray>(FACTORS.size)
  private val filterStart = IntArray(N_MELS)
  private val filterEnd = IntArray(N_MELS)

  // A single 104-frame chunk, including the initial left zero padding and right context.
  private val y = FloatArray(FRAMES * HOP + WIN_LENGTH)
  private var samples = N_FFT / 2
  private var lastX = 0f
  private var retained = 0
  private val features = FloatArray(FRAMES * N_MELS)

  // The first chunk has a centered Hann window. Subsequent chunks start 256 samples
  // before the first frame and wait for the full uncentered processor window.
  val remaining: Int
    get() = (if (retained == 0) (FRAMES - 1) * HOP + WIN_LENGTH / 2 + N_FFT / 2 else y.size) - samples

  val finalFrames: Int
    get() = if (retained == 0) (samples - N_FFT / 2) / HOP else (samples - N_FFT) / HOP + 1

  // scratch
  private val buf = FloatArray(N_FFT)
  private val tmp = FloatArray(N_FFT)
  private val power = FloatArray(N_BINS)

  init {
    require(melFilters.size == N_MELS * N_BINS) { "mel filters: ${melFilters.size} floats" }
    require(hann.size == WIN_LENGTH) { "hann window: ${hann.size} floats" }
    val offset = (N_FFT - WIN_LENGTH) / 2
    hann.copyInto(window, offset)
    // rfftp::comp_twiddle: factor k (all but the last) gets (ip - 1) * (ido - 1) values
    var l1 = 1
    for ((k, ip) in FACTORS.withIndex()) {
      val ido = N_FFT / (l1 * ip)
      if (k < FACTORS.size - 1) {
        val tw = FloatArray((ip - 1) * (ido - 1))
        for (j in 1 until ip) for (i in 1..(ido - 1) / 2) {
          val a = 2.0 * PI * (j * l1 * i) / N_FFT
          tw[(j - 1) * (ido - 1) + 2 * i - 2] = cos(a).toFloat()
          tw[(j - 1) * (ido - 1) + 2 * i - 1] = sin(a).toFloat()
        }
        twiddles[k] = tw
      }
      l1 *= ip
    }
    // the non-zero span of every filter (summing only it is the same fp32 sum: the skipped terms are +0)
    for (m in 0 until N_MELS) {
      var a = 0
      while (a < N_BINS && melFilters[m * N_BINS + a] == 0f) a++
      var b = N_BINS
      while (b > a && melFilters[m * N_BINS + b - 1] == 0f) b--
      filterStart[m] = a
      filterEnd[m] = b
    }
  }

  fun reset() {
    y.fill(0f)
    samples = N_FFT / 2
    lastX = 0f
    retained = 0
  }

  fun append(x: FloatArray, offset: Int, count: Int) {
    for (j in offset until offset + count) {
      val xi = x[j]
      y[samples++] = xi - PREEMPHASIS * lastX
      lastX = xi
    }
  }

  /** The look-ahead becomes the next chunk's prefix. It never needs a second FFT. */
  fun advance(step: Int) {
    val shift = step * HOP
    y.copyInto(y, 0, shift, samples)
    samples -= shift
    features.copyInto(features, 0, step * N_MELS, features.size)
    retained = FRAMES - step
  }

  fun frames(count: Int): FloatArray {
    check(count in 0..FRAMES)
    for (i in retained until count) compute(i, features, i * N_MELS)
    features.fill(0f, count * N_MELS)
    return features
  }

  private fun compute(i: Int, out: FloatArray, dst: Int) {
    val start = HOP * i
    for (o in 0 until N_FFT) {
      val n = start + o
      buf[o] = (if (n < samples) y[n] else 0f) * window[o]
    }
    val hc = rfft(buf, tmp) // halfcomplex: r0, r1, i1, ..., r255, i255, r256
    power[0] = square(hc[0], 0f)
    for (k in 1 until N_FFT / 2) power[k] = square(hc[2 * k - 1], hc[2 * k])
    power[N_FFT / 2] = square(hc[N_FFT - 1], 0f)
    for (m in 0 until N_MELS) {
      var acc = 0f
      val row = m * N_BINS
      for (k in filterStart[m] until filterEnd[m]) acc += melFilters[row + k] * power[k]
      out[dst + m] = ln(acc + LOG_GUARD)
    }
  }

  /** |X|^2 as torch rounds it: sqrt(re^2 + im^2), then squared. */
  private fun square(re: Float, im: Float): Float {
    val mag = sqrt(re * re + im * im)
    return mag * mag
  }

  /** rfftp::exec (r2hc): the factors in reverse, ping-ponging between [c] and [ch]; returns the result array. */
  private fun rfft(c: FloatArray, ch: FloatArray): FloatArray {
    var p1 = c
    var p2 = ch
    var l1 = N_FFT
    for (k in FACTORS.indices.reversed()) {
      val ip = FACTORS[k]
      val ido = N_FFT / l1
      l1 /= ip
      if (ip == 4) radf4(ido, l1, p1, p2, twiddles[k]) else radf2(ido, l1, p1, p2, twiddles[k])
      val t = p1
      p1 = p2
      p2 = t
    }
    return p1
  }

  private fun radf2(ido: Int, l1: Int, input: FloatArray, ch: FloatArray, wa: FloatArray?) {
    fun cc(a: Int, b: Int, c: Int) = input[a + ido * (b + l1 * c)]
    fun at(a: Int, b: Int, c: Int) = a + ido * (b + 2 * c)
    for (k in 0 until l1) {
      ch[at(0, 0, k)] = cc(0, k, 0) + cc(0, k, 1)
      ch[at(ido - 1, 1, k)] = cc(0, k, 0) - cc(0, k, 1)
    }
    if (ido % 2 == 0) {
      for (k in 0 until l1) {
        ch[at(0, 1, k)] = -cc(ido - 1, k, 1)
        ch[at(ido - 1, 0, k)] = cc(ido - 1, k, 0)
      }
    }
    if (ido <= 2) return
    val w = wa!!
    for (k in 0 until l1) {
      var i = 2
      while (i < ido) {
        val ic = ido - i
        val wr = w[i - 2]
        val wi = w[i - 1]
        val tr2 = fma(wr, cc(i - 1, k, 1), wi * cc(i, k, 1))
        val ti2 = fma(wr, cc(i, k, 1), -(wi * cc(i - 1, k, 1)))
        ch[at(i - 1, 0, k)] = cc(i - 1, k, 0) + tr2
        ch[at(ic - 1, 1, k)] = cc(i - 1, k, 0) - tr2
        ch[at(i, 0, k)] = ti2 + cc(i, k, 0)
        ch[at(ic, 1, k)] = ti2 - cc(i, k, 0)
        i += 2
      }
    }
  }

  private fun radf4(ido: Int, l1: Int, input: FloatArray, ch: FloatArray, wa: FloatArray?) {
    fun cc(a: Int, b: Int, c: Int) = input[a + ido * (b + l1 * c)]
    fun at(a: Int, b: Int, c: Int) = a + ido * (b + 4 * c)
    for (k in 0 until l1) {
      val tr1 = cc(0, k, 3) + cc(0, k, 1)
      ch[at(0, 2, k)] = cc(0, k, 3) - cc(0, k, 1)
      val tr2 = cc(0, k, 0) + cc(0, k, 2)
      ch[at(ido - 1, 1, k)] = cc(0, k, 0) - cc(0, k, 2)
      ch[at(0, 0, k)] = tr2 + tr1
      ch[at(ido - 1, 3, k)] = tr2 - tr1
    }
    if (ido % 2 == 0) {
      for (k in 0 until l1) {
        val ti1 = -HSQT2 * (cc(ido - 1, k, 1) + cc(ido - 1, k, 3))
        val tr1 = HSQT2 * (cc(ido - 1, k, 1) - cc(ido - 1, k, 3))
        ch[at(ido - 1, 0, k)] = cc(ido - 1, k, 0) + tr1
        ch[at(ido - 1, 2, k)] = cc(ido - 1, k, 0) - tr1
        ch[at(0, 3, k)] = ti1 + cc(ido - 1, k, 2)
        ch[at(0, 1, k)] = ti1 - cc(ido - 1, k, 2)
      }
    }
    if (ido <= 2) return
    val w = wa!!
    val s = ido - 1
    for (k in 0 until l1) {
      var i = 2
      while (i < ido) {
        val ic = ido - i
        // MULPM: (a + ib) = conj(c + id) * (e + if) = (c e + d f) + i (c f - d e)
        val cr2 = fma(w[i - 2], cc(i - 1, k, 1), w[i - 1] * cc(i, k, 1))
        val ci2 = fma(w[i - 2], cc(i, k, 1), -(w[i - 1] * cc(i - 1, k, 1)))
        val cr3 = fma(w[s + i - 2], cc(i - 1, k, 2), w[s + i - 1] * cc(i, k, 2))
        val ci3 = fma(w[s + i - 2], cc(i, k, 2), -(w[s + i - 1] * cc(i - 1, k, 2)))
        val cr4 = fma(w[2 * s + i - 2], cc(i - 1, k, 3), w[2 * s + i - 1] * cc(i, k, 3))
        val ci4 = fma(w[2 * s + i - 2], cc(i, k, 3), -(w[2 * s + i - 1] * cc(i - 1, k, 3)))
        val tr1 = cr4 + cr2
        val tr4 = cr4 - cr2
        val ti1 = ci2 + ci4
        val ti4 = ci2 - ci4
        val tr2 = cc(i - 1, k, 0) + cr3
        val tr3 = cc(i - 1, k, 0) - cr3
        val ti2 = cc(i, k, 0) + ci3
        val ti3 = cc(i, k, 0) - ci3
        ch[at(i - 1, 0, k)] = tr2 + tr1
        ch[at(ic - 1, 3, k)] = tr2 - tr1
        ch[at(i, 0, k)] = ti1 + ti2
        ch[at(ic, 3, k)] = ti1 - ti2
        ch[at(i - 1, 2, k)] = tr3 + ti4
        ch[at(ic - 1, 1, k)] = tr3 - ti4
        ch[at(i, 2, k)] = tr4 + ti3
        ch[at(ic, 1, k)] = tr4 - ti3
        i += 2
      }
    }
  }

  companion object {
    const val FRAMES = 104
    const val STEP = 72
    const val N_FFT = 512
    const val HOP = 160
    const val WIN_LENGTH = 400
    const val N_MELS = 128
    const val N_BINS = N_FFT / 2 + 1
    const val PREEMPHASIS = 0.97f
    val LOG_GUARD = Math.scalb(1f, -24)
    private val FACTORS = intArrayOf(2, 4, 4, 4, 4) // rfftp::factorize(512)
    private const val HSQT2 = 0.70710677f

    /**
     * a * b + c with one rounding: the product is exact in double and the double sum rounds once more only when
     * it is not representable, which leaves the float result correct except at exact float midpoints.
     */
    private fun fma(a: Float, b: Float, c: Float): Float = (a.toDouble() * b + c).toFloat()

  }
}
