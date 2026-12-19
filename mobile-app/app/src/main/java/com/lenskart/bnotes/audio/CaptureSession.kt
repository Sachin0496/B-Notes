package com.lenskart.bnotes.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Keep the capture thread responsive during native decoding. A full queue is
 * reported explicitly rather than dropping samples and corrupting timestamps. */
class CaptureSession {
    private val end = CompletableDeferred<String?>()

    fun finish(reason: String? = null) {
        end.complete(reason)
    }

    suspend fun run(
        source: AudioSource,
        onReceived: (FloatArray) -> Unit,
        onFinishing: () -> Unit,
        prepareDecoder: () -> Unit = {},
        consume: (FloatArray) -> Unit
    ): String? = coroutineScope {
        if (end.isCompleted) return@coroutineScope end.await()
        val frames = Channel<FloatArray>(300) // 30 s, about 1.9 MB at 16 kHz
        // Opening native models must not delay the first microphone read. Initialize on
        // the decoder thread only after a frame arrives. Capture can queue more meanwhile.
        val decoder = launch {
            var ready = false
            for (frame in frames) {
                if (!ready) {
                    prepareDecoder()
                    ready = true
                }
                consume(frame)
            }
        }
        val reason = try {
            source.start { frame ->
                if (!end.isCompleted && frame.isNotEmpty()) {
                    if (frames.trySend(frame).isSuccess) onReceived(frame)
                    else finish("This phone fell behind. Recording stopped to protect the transcript.")
                }
            }
            end.await()
        } finally {
            onFinishing()
            try { source.stop() } finally { frames.close() }
        }
        decoder.join()
        reason
    }
}
