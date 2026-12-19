package com.lenskart.bnotes.audio

import android.media.MediaRecorder
import org.junit.Assert.*
import org.junit.Test

class PhoneMicSourceTest {
    private class Input(
        private val starts: Boolean = true,
        override val silenced: Boolean = false,
        private val readSamples: (ShortArray, Int) -> Int = { _, _ -> -3 }
    ) : PhoneRecorder {
        var closes = 0
        override fun start() = starts
        override fun read(buffer: ShortArray, offset: Int) = readSamples(buffer, offset)
        override fun close() { closes++ }
    }

    @Test fun unstartedOrStalledVoiceSourceFallsBackAndPreservesQuietSamples() {
        for (first in listOf(Input(starts = false), Input(), Input { _, _ -> 0 })) {
            val fallback = Input { buffer, offset ->
                buffer[offset] = if (offset == 0) 1 else -1
                1
            }
            val frames = mutableListOf<FloatArray>()
            val reason = capturePhonePcm(
                sampleRate = 16_000, chunkSamples = 2,
                open = { if (it == MediaRecorder.AudioSource.MIC) fallback else first },
                onChunk = { frames.add(it) },
                running = { frames.isEmpty() },
                waitForAudio = {}
            )
            assertNull(reason)
            assertArrayEquals(floatArrayOf(1f / 32768, -1f / 32768), frames.single(), 0f)
            assertEquals(1, first.closes)
            assertEquals(1, fallback.closes)
        }
    }

    @Test fun zeroReadsOnBothInputsCannotSpinIndefinitely() {
        var waits = 0
        val reason = capturePhonePcm(16_000, 1600, { Input { _, _ -> 0 } },
            { fail("No PCM was read") }, { waits < 500 }, { waits++ })
        assertNotNull(reason)
        assertTrue(waits in 1 until 500)
    }

    @Test fun initialDigitalSilenceRetriesMicWithoutDiscardingTheRecordingClock() {
        val zero = Input { data, _ -> data.fill(0); data.size }
        val good = Input { data, _ -> data.fill(2); data.size }
        var received = 0
        var heard = false
        val reason = capturePhonePcm(16_000, 1600,
            { if (it == MediaRecorder.AudioSource.MIC) good else zero },
            { heard = it.any { v -> v != 0f }; received += it.size },
            { !heard && received < 80_000 }, {})
        assertNull(reason)
        assertTrue(heard)
        assertTrue(received > 1600)
        assertEquals(1, zero.closes)
        assertEquals(1, good.closes)
    }

    @Test fun confirmedSystemSilencingAndPermissionRevocationExplainWhyCaptureStopped() {
        val muted = Input(silenced = true) { buffer, _ -> buffer.fill(0); buffer.size }
        var frames = 0
        val reason = capturePhonePcm(16_000, 1600, { muted }, { frames++ }, { frames < 60 }, {})
        assertTrue(reason.orEmpty().contains("microphone", ignoreCase = true))
        val denied = capturePhonePcm(16_000, 1600, { throw SecurityException() },
            { fail("Revoked permission must stop capture") })
        assertTrue(denied.orEmpty().contains("permission", ignoreCase = true))
    }

    @Test fun cancellingWhileWaitingClosesOnlyTheCurrentRecorderWithoutAnError() {
        var running = true
        val input = Input { _, _ -> 0 }
        val reason = capturePhonePcm(16_000, 1600, { input }, { fail("Unexpected PCM") },
            { running }, { running = false })
        assertNull(reason)
        assertEquals(1, input.closes)
    }

    @Test fun speechConsumerFailureDoesNotReopenTheMicrophoneOrDuplicateAudio() {
        val input = Input { buffer, _ -> buffer.fill(1); buffer.size }
        val problem = IllegalStateException("Speech consumer stopped")
        var attempts = 0
        val actual = assertThrows(IllegalStateException::class.java) {
            capturePhonePcm(16_000, 1600, { input }, { attempts++; throw problem })
        }
        assertSame(problem, actual)
        assertEquals(1, attempts)
        assertEquals(1, input.closes)
    }

    @Test fun aPauseAfterRealSpeechDoesNotChangeInputOrTruncateTheRecording() {
        var chunks = 0
        val input = Input { buffer, _ -> buffer.fill(if (chunks == 0) 1 else 0); buffer.size }
        val result = capturePhonePcm(16_000, 1600, { input }, { chunks++ }, { chunks < 50 }, {})
        assertNull(result)
        assertEquals(50, chunks)
        assertEquals(1, input.closes)
    }
}
