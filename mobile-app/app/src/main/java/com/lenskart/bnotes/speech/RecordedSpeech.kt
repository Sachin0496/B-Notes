package com.lenskart.bnotes.speech

import com.lenskart.bnotes.audio.WavCodec
import com.lenskart.bnotes.model.Utterance
import java.io.File

/**
 * Replay a local PCM16 WAV through the live models without allocating a meeting-sized
 * FloatArray. WavCodec handles RIFF metadata and mixes multichannel input to mono.
 */
internal fun forEachSpeechFrame(file: File, accept: (FloatArray) -> Unit) {
    val rate = SherpaSpeechEngine.SAMPLE_RATE
    require(WavCodec.readSampleRate(file) == rate) { "Expected a 16 kHz PCM16 WAV" }
    var from = 0.0
    while (true) {
        val window = WavCodec.readWavSegment(file, from, from + 10.0).second
        for (offset in window.indices step (rate / 10)) {
            accept(window.copyOfRange(offset, minOf(offset + rate / 10, window.size)))
        }
        if (window.size < 10 * rate) break
        from += 10.0
    }
}

/** Run a saved meeting as fast as the device allows. The caller supplies an idle engine.
 * Native sessions are closed before the fallback CPU refinement can allocate buffers. */
fun SherpaSpeechEngine.transcribeRecording(
    wavFile: File,
    language: SpeechLanguage = SpeechLanguage.HINGLISH,
    onPartial: (String) -> Unit = {},
    onTurn: (Utterance) -> Unit = {}
): List<Utterance> {
    val turns = mutableListOf<Utterance>()
    val collect: (Utterance) -> Unit = { turns.add(it) }
    use {
        check(initialize(language, recorded = true)) { "Speech models unavailable" }
        resetSession()
        forEachSpeechFrame(wavFile) { processChunk(it, onPartial, collect) }
        flushPending(collect)
    }
    return diarizeMeeting(wavFile, turns).also { it.forEach(onTurn) }
}
