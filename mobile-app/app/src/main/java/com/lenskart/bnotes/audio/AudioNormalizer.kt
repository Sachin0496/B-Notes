package com.lenskart.bnotes.audio

import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure Kotlin audio normalization and online speaker centroid clustering utilities.
 * Designed to be 100% JVM-testable with zero Android framework dependencies.
 */
object AudioNormalizer {

    const val DEFAULT_TARGET_RMS = 0.08f
    const val DEFAULT_MAX_GAIN = 8.0f
    const val DEFAULT_NOISE_FLOOR_RMS = 0.004f

    /**
     * Computes root-mean-square energy of a PCM float buffer using a Double accumulator
     * to preserve precision on long meeting segments.
     */
    fun rms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) {
            if (s.isFinite()) {
                val d = s.toDouble()
                sumSq += d * d
            }
        }
        val meanSq = sumSq / samples.size
        return if (meanSq <= 0.0 || !meanSq.isFinite()) 0f else sqrt(meanSq).toFloat()
    }

    /**
     * Adaptive Automatic Gain Control (AGC) tuned for smart-glasses meetings:
     * - Leaves silence / fan hum below [noiseFloorRms] completely unboosted.
     * - Boosts quiet distant speakers up toward [targetRms], capped at [maxGain].
     * - Applies a smooth `tanh` soft limiter so loud close speakers never hard-clip
     *   and every output sample stays strictly inside `(-1.0, 1.0)` (bounded to `[-1.0, 1.0]`).
     */
    fun normalizeAdaptiveAgc(
        samples: FloatArray,
        targetRms: Float = DEFAULT_TARGET_RMS,
        maxGain: Float = DEFAULT_MAX_GAIN,
        noiseFloorRms: Float = DEFAULT_NOISE_FLOOR_RMS
    ): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)

        val currentRms = rms(samples)
        if (!currentRms.isFinite() || currentRms < noiseFloorRms || targetRms <= 0f) {
            return samples.copyOf()
        }

        val safeMaxGain = maxGain.coerceAtLeast(1.0f)
        val gain = (targetRms / currentRms).coerceIn(1.0f, safeMaxGain)

        return FloatArray(samples.size) { i ->
            val raw = samples[i]
            if (!raw.isFinite()) {
                0f
            } else {
                val scaled = raw.toDouble() * gain.toDouble()
                tanh(scaled).toFloat().coerceIn(-1.0f, 1.0f)
            }
        }
    }
}

/**
 * Pure Kotlin incremental cosine-centroid speaker clusterer for live provisional
 * diarization during streaming recording. Assigns `speaker_0` ("Speaker 1"),
 * `speaker_1` ("Speaker 2"), etc. with running L2-normalized centroid updates.
 */
class OnlineSpeakerClusterer(
    val similarityThreshold: Float = 0.42f,
    val maxSpeakers: Int = 8
) {

    private companion object {
        // ERes2Net on the three-voice sample, including the glasses' mu-law encoding:
        // short clips can match a known voice, but are unreliable as new reference vectors.
        const val MIN_MATCH_SECONDS = 0.4
        const val MIN_UPDATE_SECONDS = 1.1
        const val SHORT_MATCH_MARGIN = 0.08f
        val INITIAL_SPEAKER = "speaker_0" to "Speaker 1"
    }

    private data class SpeakerCluster(
        val identity: Pair<String, String>,
        var centroid: FloatArray,
        var count: Int
    )

    private val clusters = mutableListOf<SpeakerCluster>()
    private var current = INITIAL_SPEAKER

    val clusterCount: Int
        @Synchronized get() = clusters.size

    /** Preserve the most recent assignment when a segment has no usable embedding. */
    val lastSpeaker: Pair<String, String>
        @Synchronized get() = current

    /** Callers without duration information continue to supply a full, trusted embedding. */
    @JvmOverloads
    @Synchronized
    fun assign(
        embedding: FloatArray,
        speechSeconds: Double = MIN_UPDATE_SECONDS
    ): Pair<String, String> {
        if (!speechSeconds.isFinite() || speechSeconds < MIN_MATCH_SECONDS) return current
        if (clusters.isNotEmpty() && embedding.size != clusters.first().centroid.size) return current
        val normalized = l2Normalize(embedding) ?: return current
        val reliable = speechSeconds >= MIN_UPDATE_SECONDS
        var best: SpeakerCluster? = null
        var bestSim = Float.NEGATIVE_INFINITY
        var secondSim = Float.NEGATIVE_INFINITY
        for (cluster in clusters) {
            val sim = cosineSimilarity(normalized, cluster.centroid)
            if (sim > bestSim) {
                secondSim = bestSim
                bestSim = sim
                best = cluster
            } else if (sim > secondSim) {
                secondSim = sim
            }
        }

        if (best != null && bestSim >= similarityThreshold) {
            if (!reliable) {
                // A clear return to a known speaker is useful even for a short reply.
                if (bestSim - secondSim < SHORT_MATCH_MARGIN) return current
            } else {
                val weight = best.count.toFloat()
                val updated = FloatArray(normalized.size) { best.centroid[it] * weight + normalized[it] }
                l2Normalize(updated)?.let {
                    best.centroid = it
                    best.count++
                }
            }
            current = best.identity
        } else if (reliable && clusters.size < maxSpeakers) {
            val index = clusters.size
            current = "speaker_$index" to "Speaker ${index + 1}"
            clusters.add(SpeakerCluster(current, normalized, 1))
        }
        // Unknown short speech and outliers at the speaker limit must not move any centroid.
        return current
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            if (!va.isFinite() || !vb.isFinite()) return 0f
            dot += va * vb
            normA += va * va
            normB += vb * vb
        }
        if (normA <= 0.0 || normB <= 0.0 || !dot.isFinite()) return 0f
        return (dot / (sqrt(normA) * sqrt(normB))).toFloat().coerceIn(-1f, 1f)
    }

    @Synchronized
    fun reset() {
        clusters.clear()
        current = INITIAL_SPEAKER
    }

    private fun l2Normalize(vec: FloatArray): FloatArray? {
        if (vec.isEmpty()) return null
        var sumSq = 0.0
        for (v in vec) {
            if (!v.isFinite()) return null
            val d = v.toDouble()
            sumSq += d * d
        }
        if (sumSq <= 0.0 || !sumSq.isFinite()) return null
        val invNorm = 1.0 / sqrt(sumSq)
        return FloatArray(vec.size) { i -> (vec[i] * invNorm).toFloat() }
    }
}
