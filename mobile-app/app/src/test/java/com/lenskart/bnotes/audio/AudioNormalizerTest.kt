package com.lenskart.bnotes.audio

import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.speech.DiarizationSpan
import com.lenskart.bnotes.speech.SherpaSpeechEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AudioNormalizerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sineWave(
        amplitude: Float,
        freqHz: Float = 440f,
        sampleRate: Int = 16000,
        numSamples: Int = 16000
    ): FloatArray {
        return FloatArray(numSamples) { i ->
            amplitude * sin(2.0 * PI * freqHz * i / sampleRate).toFloat()
        }
    }

    private fun normalizeUnit(v: FloatArray): FloatArray {
        val norm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(v.size) { v[it] / norm }
    }

    @Test
    fun rms_handlesEmptySilenceAndSineWave() {
        assertEquals(0f, AudioNormalizer.rms(FloatArray(0)), 1e-6f)
        assertEquals(0f, AudioNormalizer.rms(FloatArray(1600)), 1e-6f)

        val sine = sineWave(amplitude = 0.5f)
        val expectedRms = 0.5f / sqrt(2.0f)
        assertEquals(expectedRms, AudioNormalizer.rms(sine), 1e-3f)
    }

    @Test
    fun normalizeAdaptiveAgc_doesNotAmplifySilenceOrNoiseFloor() {
        val silence = FloatArray(1600) { 0f }
        val normalizedSilence = AudioNormalizer.normalizeAdaptiveAgc(silence)
        assertArrayEquals(silence, normalizedSilence, 0f)

        // RMS ~ 0.002 (below default noiseFloorRms = 0.004)
        val fanHum = sineWave(amplitude = 0.0028f)
        val rmsBefore = AudioNormalizer.rms(fanHum)
        assertTrue("Expected noise floor test signal < 0.004, got $rmsBefore", rmsBefore < 0.004f)

        val normalizedNoise = AudioNormalizer.normalizeAdaptiveAgc(fanHum)
        val rmsAfter = AudioNormalizer.rms(normalizedNoise)
        assertEquals("Noise below floor must not be amplified", rmsBefore, rmsAfter, 1e-6f)
    }

    @Test
    fun normalizeAdaptiveAgc_boostsQuietDistantSpeakerTowardTargetWithoutClipping() {
        // Sine amplitude = 0.0212 -> RMS ~ 0.015 (quiet distant speaker)
        val quietSpeaker = sineWave(amplitude = 0.0212f)
        val rmsBefore = AudioNormalizer.rms(quietSpeaker)
        assertEquals(0.015f, rmsBefore, 0.001f)

        val boosted = AudioNormalizer.normalizeAdaptiveAgc(quietSpeaker)
        val rmsAfter = AudioNormalizer.rms(boosted)

        assertTrue("Expected boosted RMS near 0.08, got $rmsAfter", rmsAfter in 0.07f..0.09f)
        assertTrue("No sample may clip outside [-1, 1]", boosted.all { it in -1.0f..1.0f })
    }

    @Test
    fun normalizeAdaptiveAgc_capsGainAtMaxGainForVeryQuietSpeech() {
        // RMS ~ 0.005 (just above 0.004 floor) -> ideal gain 16x, must cap at maxGain = 8x -> RMS ~ 0.04
        val veryQuiet = sineWave(amplitude = 0.00707f)
        val rmsBefore = AudioNormalizer.rms(veryQuiet)
        assertEquals(0.005f, rmsBefore, 0.0005f)

        val boosted = AudioNormalizer.normalizeAdaptiveAgc(veryQuiet, targetRms = 0.08f, maxGain = 8.0f)
        val rmsAfter = AudioNormalizer.rms(boosted)
        assertTrue("Expected gain capped at 8x (~0.04 RMS), got $rmsAfter", rmsAfter in 0.036f..0.042f)
    }

    @Test
    fun normalizeAdaptiveAgc_softLimitsLoudCloseSpeakerStrictlyWithinUnitRange() {
        // Sine amplitude = 1.202 -> RMS ~ 0.85 (loud close glasses wearer exceeding full scale)
        val loudSpeaker = sineWave(amplitude = 1.202f)
        val rmsBefore = AudioNormalizer.rms(loudSpeaker)
        assertEquals(0.85f, rmsBefore, 0.01f)

        val limited = AudioNormalizer.normalizeAdaptiveAgc(loudSpeaker)
        assertTrue("Every sample must be finite", limited.all { it.isFinite() })
        assertTrue("Every sample must be strictly inside (-1.0, 1.0)", limited.all { it > -1.0f && it < 1.0f })
        val maxAbs = limited.maxOf { abs(it) }
        assertTrue("Soft limiter should keep peak substantial without clipping, got $maxAbs", maxAbs in 0.7f..0.99f)
    }

    @Test
    fun onlineSpeakerClusterer_separatesThreeDistinctSpeakersAndMergesJitter() {
        val clusterer = OnlineSpeakerClusterer(similarityThreshold = 0.62f, maxSpeakers = 8)

        val spkA = normalizeUnit(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f))
        val spkB = normalizeUnit(floatArrayOf(0f, 1f, 0f, 0f, 0f, 0f))
        val spkC = normalizeUnit(floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f))

        val (idA1, labelA1) = clusterer.assign(spkA)
        val (idB1, labelB1) = clusterer.assign(spkB)
        val (idC1, labelC1) = clusterer.assign(spkC)

        assertEquals("speaker_0", idA1)
        assertEquals("Speaker 1", labelA1)
        assertEquals("speaker_1", idB1)
        assertEquals("Speaker 2", labelB1)
        assertEquals("speaker_2", idC1)
        assertEquals("Speaker 3", labelC1)

        // Jittered same-speaker embeddings should merge into existing clusters
        val spkAJitter = normalizeUnit(floatArrayOf(0.92f, 0.15f, -0.05f, 0.1f, 0f, 0f))
        val spkBJitter = normalizeUnit(floatArrayOf(-0.1f, 0.90f, 0.12f, 0f, 0.1f, 0f))
        val spkCJitter = normalizeUnit(floatArrayOf(0.05f, -0.08f, 0.94f, 0f, 0f, 0.12f))

        assertEquals("speaker_0", clusterer.assign(spkAJitter).first)
        assertEquals("speaker_1", clusterer.assign(spkBJitter).first)
        assertEquals("speaker_2", clusterer.assign(spkCJitter).first)
        assertEquals(3, clusterer.clusterCount)

        clusterer.reset()
        assertEquals(0, clusterer.clusterCount)
        assertEquals("speaker_0", clusterer.assign(spkC).first)
    }

    @Test
    fun onlineSpeakerClusterer_matchesVoiceVariationAndKeepsDistinctSpeakers() {
        val c = OnlineSpeakerClusterer()
        val first = floatArrayOf(1f, 0f, 0f)
        val variation = floatArrayOf(0.43f, sqrt(1f - 0.43f * 0.43f), 0f)
        val other = floatArrayOf(0.36f, 0f, sqrt(1f - 0.36f * 0.36f))
        assertEquals("speaker_0", c.assign(first).first)
        assertEquals("speaker_0", c.assign(variation).first)
        assertEquals("speaker_1", c.assign(other).first)
        assertEquals("speaker_0", c.assign(first).first)
        assertEquals(2, c.clusterCount)
    }

    @Test
    fun onlineSpeakerClusterer_shortSpeechCanMatchButCannotSeedOrMoveACentroid() {
        val c = OnlineSpeakerClusterer()
        val a = floatArrayOf(1f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f)
        val other = floatArrayOf(0f, 0f, 1f)
        assertEquals("speaker_0", c.assign(a, speechSeconds = 0.7).first)
        assertEquals(0, c.clusterCount)
        val first = c.assign(a, speechSeconds = 1.35)
        val second = c.assign(b, speechSeconds = 1.35)
        assertEquals(second, c.assign(other, speechSeconds = 1.0))
        assertEquals(second, c.assign(floatArrayOf(0.71f, 0.70f, 0f), speechSeconds = 0.7))
        assertEquals(second, c.assign(a, speechSeconds = 0.25))
        assertEquals(first, c.assign(a, speechSeconds = 0.8))
        assertEquals(first, c.lastSpeaker)

        // Repeated uncertain replies would drag speaker 2 toward a third voice if learned.
        repeat(20) {
            assertEquals(second, c.assign(floatArrayOf(0f, 0.6f, 0.8f), speechSeconds = 0.6))
        }
        assertEquals(2, c.clusterCount)
        assertEquals("speaker_2", c.assign(other, speechSeconds = 1.35).first)
        assertEquals(second, c.assign(b, speechSeconds = 1.35))
    }

    @Test
    fun onlineSpeakerClusterer_preservesLastSpeakerOnInvalidInputAndResetsBetweenSessions() {
        val c = OnlineSpeakerClusterer(maxSpeakers = 2)
        val first = c.assign(floatArrayOf(1f, 0f, 0f))
        val second = c.assign(floatArrayOf(0f, 1f, 0f))
        assertEquals("speaker_1" to "Speaker 2", second)
        for (bad in listOf(FloatArray(0), FloatArray(3), floatArrayOf(Float.NaN, 1f, 0f), floatArrayOf(1f))) {
            assertEquals(second, c.assign(bad))
        }
        assertEquals(second, c.assign(floatArrayOf(1f, 0f, 0f), Double.NaN))
        repeat(12) { assertEquals(second, c.assign(floatArrayOf(0f, 0f, 1f))) }
        assertEquals(2, c.clusterCount)
        assertEquals(second, c.lastSpeaker)
        assertEquals(first, c.assign(floatArrayOf(1f, 0f, 0f)))
        assertEquals(second, c.assign(floatArrayOf(0f, 1f, 0f)))
        c.reset()
        assertEquals(first, c.lastSpeaker)
        assertEquals(0, c.clusterCount)
    }

    @Test
    fun onlineSpeakerClusterer_respectsMaxSpeakersAndCosineEdgeCases() {
        val clusterer = OnlineSpeakerClusterer(similarityThreshold = 0.9f, maxSpeakers = 2)
        val e0 = normalizeUnit(floatArrayOf(1f, 0f, 0f))
        val e1 = normalizeUnit(floatArrayOf(0f, 1f, 0f))
        val e2 = normalizeUnit(floatArrayOf(0f, 0f, 1f))

        assertEquals("speaker_0", clusterer.assign(e0).first)
        assertEquals("speaker_1", clusterer.assign(e1).first)
        val third = clusterer.assign(e2)
        assertEquals(2, clusterer.clusterCount)
        assertTrue(third.first == "speaker_0" || third.first == "speaker_1")

        assertEquals(1.0f, clusterer.cosineSimilarity(e0, e0), 1e-5f)
        assertEquals(0.0f, clusterer.cosineSimilarity(e0, e1), 1e-5f)
        assertEquals(-1.0f, clusterer.cosineSimilarity(e0, floatArrayOf(-1f, 0f, 0f)), 1e-5f)
        assertEquals(0.0f, clusterer.cosineSimilarity(FloatArray(3), e0), 1e-5f)
        assertEquals(0.0f, clusterer.cosineSimilarity(floatArrayOf(1f, 0f), e0), 1e-5f)
    }

    @Test
    fun wavCodec_encodeHeaderAndRoundTripAndSegmentSlice() {
        val sampleRate = 16000
        val original = sineWave(amplitude = 0.35f, freqHz = 523.25f, sampleRate = sampleRate, numSamples = 16000)

        val header = WavCodec.encodeWavHeader(pcmDataBytes = original.size * 2, sampleRate = sampleRate)
        assertEquals(44, header.size)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + original.size * 2, bb.getInt(4))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20)) // PCM
        assertEquals(1.toShort(), bb.getShort(22)) // Mono
        assertEquals(sampleRate, bb.getInt(24))
        assertEquals(sampleRate * 2, bb.getInt(28)) // ByteRate
        assertEquals(2.toShort(), bb.getShort(32)) // BlockAlign
        assertEquals(16.toShort(), bb.getShort(34)) // BitsPerSample
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        assertEquals(original.size * 2, bb.getInt(40))

        val wavFile = tempFolder.newFile("roundtrip.wav")
        WavCodec.writeWav16Mono(wavFile, original, sampleRate)
        val (readRate, readSamples) = WavCodec.readWav16Mono(wavFile)
        assertEquals(sampleRate, readRate)
        assertEquals(original.size, readSamples.size)
        for (i in original.indices) {
            assertEquals("Mismatch at sample $i", original[i], readSamples[i], 0.001f)
        }

        // Segment slicing [0.25s, 0.75s] -> 8000 samples starting at index 4000
        val (segRate, segSamples) = WavCodec.readWavSegment(wavFile, startSec = 0.25, endSec = 0.75)
        assertEquals(sampleRate, segRate)
        assertEquals(8000, segSamples.size)
        for (i in segSamples.indices) {
            assertEquals("Segment mismatch at $i", original[4000 + i], segSamples[i], 0.001f)
        }

        // Out-of-range segment clamped safely
        val (_, emptySeg) = WavCodec.readWavSegment(wavFile, startSec = 5.0, endSec = 6.0)
        assertEquals(0, emptySeg.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun wavCodec_rejectsInvalidFile() {
        val bad = tempFolder.newFile("not_a_wav.wav")
        bad.writeText("this is definitely not a riff wave file")
        WavCodec.readWav16Mono(bad)
    }

    @Test
    fun wavRecorder_streamsChunksAndPatchesValidHeaderOnClose() {
        val outFile = tempFolder.newFile("streamed.wav")
        val chunk1 = sineWave(amplitude = 0.2f, freqHz = 300f, numSamples = 1600)
        val chunk2 = sineWave(amplitude = 0.4f, freqHz = 600f, numSamples = 2400)
        val chunk3 = sineWave(amplitude = 0.1f, freqHz = 900f, numSamples = 800)
        val expectedSamples = chunk1 + chunk2 + chunk3

        WavRecorder(outFile, sampleRate = 16000).use { recorder ->
            recorder.writeChunk(chunk1)
            recorder.writeChunk(chunk2)
            recorder.writeChunk(chunk3)
            assertEquals(expectedSamples.size.toDouble() / 16000.0, recorder.durationSec, 1e-6)
        }

        assertEquals(44L + expectedSamples.size * 2L, outFile.length())

        // Verify raw RIFF/WAVE header bytes patched correctly
        val headerBytes = ByteArray(44)
        RandomAccessFile(outFile, "r").use { it.readFully(headerBytes) }
        val bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(headerBytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(headerBytes, 8, 4, Charsets.US_ASCII))
        assertEquals(36 + expectedSamples.size * 2, bb.getInt(4))
        assertEquals(expectedSamples.size * 2, bb.getInt(40))

        val (rate, readBack) = WavCodec.readWav16Mono(outFile)
        assertEquals(16000, rate)
        assertEquals(expectedSamples.size, readBack.size)
        for (i in expectedSamples.indices) {
            assertEquals("Streamed sample mismatch at $i", expectedSamples[i], readBack[i], 0.001f)
        }
    }

    @Test
    fun diarizationAlignment_mapsUtterancesToMaxOverlapSpeaker() {
        val utterances = listOf(
            Utterance(id = "u1", speakerId = "speaker_0", speakerLabel = "Speaker 1", text = "Hello", startSec = 0.0, endSec = 2.0),
            Utterance(id = "u2", speakerId = "speaker_0", speakerLabel = "Speaker 1", text = "Agree", startSec = 2.0, endSec = 4.5),
            Utterance(id = "u3", speakerId = "speaker_9", speakerLabel = "Speaker X", text = "Unmatched", startSec = 10.0, endSec = 12.0)
        )
        val segments = listOf(
            DiarizationSpan(startSec = 0.0, endSec = 1.9, rawSpeakerId = 7),
            DiarizationSpan(startSec = 1.9, endSec = 5.0, rawSpeakerId = 2)
        )

        val aligned = SherpaSpeechEngine.alignUtterancesWithSegments(utterances, segments)
        assertEquals(3, aligned.size)
        assertEquals("speaker_0", aligned[0].speakerId)
        assertEquals("Speaker 1", aligned[0].speakerLabel)
        assertEquals("speaker_1", aligned[1].speakerId)
        assertEquals("Speaker 2", aligned[1].speakerLabel)
        assertNotEquals(aligned[0].speakerId, aligned[1].speakerId)
        // No overlap -> keep original provisional label
        assertEquals("speaker_9", aligned[2].speakerId)
        assertEquals("Speaker X", aligned[2].speakerLabel)
    }
}
