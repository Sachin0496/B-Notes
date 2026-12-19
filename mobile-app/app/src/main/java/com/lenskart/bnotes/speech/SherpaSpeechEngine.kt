package com.lenskart.bnotes.speech

import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.lenskart.bnotes.audio.AudioNormalizer
import com.lenskart.bnotes.audio.OnlineSpeakerClusterer
import com.lenskart.bnotes.audio.WavCodec
import com.lenskart.bnotes.model.ModelReadiness
import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.speech.nemotron.NemotronDiarizer
import java.io.Closeable
import java.io.File

/**
 * Pure Kotlin representation of a diarization time span used for overlap alignment.
 */
data class DiarizationSpan(
    val startSec: Double,
    val endSec: Double,
    val rawSpeakerId: Int
)

/**
 * Offline, streaming sherpa-onnx STT (CPU) with parallel Nemotron diarization (GPU).
 * If that GPU path is unavailable, use Sherpa speaker embeddings and a final CPU pass.
 * - `diarization-nemotron/` contains the verified LiteRT graphs and lookup tables.
 *
 * Expected model layout under [modelsDir]:
 * - `vad/silero_vad_v5.onnx`
 * - `asr/encoder.int8.onnx`, `asr/decoder.int8.onnx`, `asr/joiner.int8.onnx`, `asr/tokens.txt`
 * - `diarization-seg/model.int8.onnx` (fallback `model.onnx`)
 * - `diarization-emb/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx` (or any `.onnx`)
 * - `llm/qwen3-1.7b.litertlm`
 */
class SherpaSpeechEngine(
    val modelsDir: File,
    private val asrThreads: Int = 4,
    private val preferGpuDiarization: Boolean = true,
    private val mixedPrecision: Boolean = false
) : Closeable {

    companion object {
        private const val TAG = "SherpaSpeechEngine"

        const val SAMPLE_RATE = 16000
        private const val VAD_WINDOW_SIZE = 512
        // Cap extra stop-time work at six minutes of mono PCM16. Longer meetings
        // retain the streaming estimates and do not need a second model load.
        private const val MAX_REVIEW_WAV_BYTES = 360L * SAMPLE_RATE * 2 + 44
        private const val MIN_EMBEDDING_SAMPLES = (SAMPLE_RATE * 0.4).toInt()
        private const val MAX_EMBEDDING_SAMPLES = SAMPLE_RATE * 4
        // A cold encoder can miss speech starting on the first PCM packet.
        private val LEAD_IN = FloatArray(SAMPLE_RATE * 32 / 100)
        private val FINAL_PADDING = FloatArray(SAMPLE_RATE * 12 / 10)
        private const val DEFAULT_EMB_FILENAME = "3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx"
        private const val DEFAULT_LLM_FILENAME = "qwen3-1.7b.litertlm"

        fun alignUtterancesWithSegments(
            utterances: List<Utterance>,
            segments: List<DiarizationSpan>
        ): List<Utterance> = SpeakerTimeline().apply { addAll(segments) }.alignAll(utterances)
    }

    private data class AsrFiles(
        val encoder: File,
        val decoder: File,
        val joiner: File,
        val tokens: File
    )

    private var vad: Vad? = null
    private var recognizer: OnlineRecognizer? = null
    private var asrStream: OnlineStream? = null
    private var embeddingExtractor: SpeakerEmbeddingExtractor? = null
    private var initialized = false
    private var language = SpeechLanguage.HINGLISH

    private val speakerClusterer = OnlineSpeakerClusterer()
    private var speakerWorker: SpeakerWorker? = null
    private var timeline = SpeakerTimeline()
    private var evidence = SpeakerEvidence()
    private val emittedIds = HashSet<String>()
    private var receivedSpans = false
    private var timelineComplete = false
    private var fileMode = false

    var speakerBackend: String = "none"
        private set

    private fun clearTimeline() {
        timeline = SpeakerTimeline()
        evidence = SpeakerEvidence()
        emittedIds.clear()
        wordsById.clear()
        receivedSpans = false
        timelineComplete = false
    }

    private fun releaseGpu() {
        val worker = speakerWorker ?: return
        speakerWorker = null
        try { worker.close() } catch (e: Exception) {
            Log.w(TAG, "Error releasing speaker model", e)
        }
    }

    private inline fun runSpeakers(operation: (SpeakerWorker) -> Unit) {
        val worker = speakerWorker ?: return
        try {
            operation(worker)
        } catch (error: Throwable) {
            if (error !is Exception && error !is LinkageError) throw error
            if (error is InterruptedException) throw error
            Log.w(TAG, "LiteRT speaker model unavailable. Switching to CPU embeddings.", error)
            releaseGpu()
            timelineComplete = false
            fileMode = false
            startEmbeddings()
        }
    }

    private fun startEmbeddings() {
        speakerBackend = "none"
        val file = findDiarizationEmbModel() ?: return
        try {
            embeddingExtractor = SpeakerEmbeddingExtractor(null, SpeakerEmbeddingExtractorConfig(
                model = file.absolutePath, numThreads = 2, debug = false, provider = "cpu"
            ))
            speakerBackend = "sherpa-cpu"
        } catch (error: Exception) {
            Log.w(TAG, "Speaker embeddings unavailable", error)
        }
    }

    private fun emitTurn(turn: Utterance, onFinal: (Utterance) -> Unit) {
        // The offline graph waits for ~30 seconds of context. Keep STT moving
        // during that time and perform one word-level join after the last step.
        if (!fileMode) runSpeakers { it.drain() }
        val words = wordsFor(turn)
        val pieces = if (fileMode || speakerWorker == null) listOf(turn) else timeline.align(turn, words)
        for (piece in pieces) {
            if (pieces.size > 1) {
                wordsById[piece.id] = words.filter { it.startSec >= piece.startSec && it.endSec <= piece.endSec }
            }
            emittedIds.add(piece.id)
            onFinal(piece)
        }
    }

    private val audio = AsrAudioWindow(initialPadding = LEAD_IN.size)
    private var englishStream: OnlineStream? = null
    private var englishOffset = 0
    private var englishFed = 0
    private var englishFailed = false
    private val fileBlock = FloatArray(AsrAudioWindow.SHIFT_SAMPLES)
    private val vadWindow = FloatArray(VAD_WINDOW_SIZE)
    private var lastEmittedPartial = ""
    private var cpuPreview: Pair<String, String>? = null

    /** Valid during onPartial. Keep tentative words out of the finalized transcript and notes. */
    internal var partialTurns: List<Utterance> = emptyList()
        private set

    // The caller releases ASR before post-meeting diarization. Keep only word
    // metadata across close(), then discard it when the next meeting starts.
    private val wordsById = mutableMapOf<String, List<TimedWord>>()

    @Synchronized
    internal fun wordsFor(utterance: Utterance): List<TimedWord> = wordsById[utterance.id].orEmpty()

    fun checkReadiness(): ModelReadiness {
        val gpuFiles = preferGpuDiarization && NemotronDiarizer.isAvailable(modelsDir)
        return ModelReadiness(
            vadReady = findVadModel() != null,
            asrReady = findAsrFiles() != null,
            diarizationSegReady = gpuFiles || findDiarizationSegModel() != null,
            diarizationEmbReady = gpuFiles || findDiarizationEmbModel() != null,
            llmReady = findLlmModel() != null,
            modelsDirPath = modelsDir.absolutePath
        )
    }

    @Synchronized
    fun initialize(language: SpeechLanguage = SpeechLanguage.HINGLISH, recorded: Boolean = false): Boolean {
        val fastFile = recorded && preferGpuDiarization && NemotronDiarizer.isFileModeAvailable(modelsDir)
        if (initialized && (language != this.language || fileMode != fastFile)) close()
        if (initialized) {
            if (asrStream == null) resetSession()
            return true
        }
        clearTimeline()
        this.language = language
        fileMode = fastFile

        val vadFile = findVadModel()
        val asrFiles = findAsrFiles()
        if (vadFile == null || asrFiles == null) {
            Log.w(TAG, "Speech models missing under ${modelsDir.absolutePath} (vad=${vadFile != null}, asr=${asrFiles != null})")
            return false
        }

        return try {
            // Compile the GPU graphs while the CPU recognizer opens its weights.
            if (fastFile || (preferGpuDiarization && NemotronDiarizer.isAvailable(modelsDir))) {
                speakerWorker = SpeakerWorker({ NemotronDiarizer(modelsDir, mixedPrecision, fileMode) }) { spans ->
                    val confirmed = evidence.accept(spans)
                    if (confirmed.isNotEmpty()) {
                        receivedSpans = true
                        timeline.addAll(confirmed)
                    }
                }
            }
            val vadConfig = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = vadFile.absolutePath,
                    threshold = 0.45f,
                    minSilenceDuration = 0.4f,
                    minSpeechDuration = 0.2f,
                    windowSize = VAD_WINDOW_SIZE
                ),
                sampleRate = SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false
            )
            vad = Vad(null, vadConfig)

            val recognizerConfig = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 128),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = asrFiles.encoder.absolutePath,
                        decoder = asrFiles.decoder.absolutePath,
                        joiner = asrFiles.joiner.absolutePath
                    ),
                    tokens = asrFiles.tokens.absolutePath,
                    numThreads = asrThreads.coerceAtLeast(1),
                    debug = false,
                    provider = "cpu"
                ),
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.4f, minUtteranceLength = 0f),
                    rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.1f, minUtteranceLength = 0f),
                    rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0f, minUtteranceLength = AsrAudioWindow.MAX_TURN_SAMPLES.toFloat() / SAMPLE_RATE)
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search"
            )
            val rec = OnlineRecognizer(null, recognizerConfig)
            recognizer = rec
            asrStream = createStream(rec, language, leadIn = true)

            if (speakerWorker == null) startEmbeddings()
            else runSpeakers {
                it.ready()
                speakerBackend = if (fileMode) "nemotron-gpu-file" else "nemotron-gpu-live"
            }

            resetTrackingState()
            speakerClusterer.reset()
            initialized = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize SherpaSpeechEngine", t)
            close()
            false
        }
    }

    private fun createStream(rec: OnlineRecognizer, mode: SpeechLanguage, leadIn: Boolean): OnlineStream =
        rec.createStream().apply {
            setOption("language", mode.prompt)
            if (leadIn) acceptWaveform(LEAD_IN, SAMPLE_RATE)
        }

    private fun releaseEnglish() {
        val stream = englishStream
        englishStream = null
        englishFailed = false
        englishOffset = 0
        englishFed = 0
        try {
            stream?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing English speech stream", e)
        }
    }

    private data class EnglishReading(val result: OnlineRecognizerResult, val ongoing: Boolean)

    // Share the loaded weights. Feed a second stream only if auto is emitting
    // Devanagari, once per PCM sample rather than re-decoding every preview.
    private fun englishReading(
        rec: OnlineRecognizer, primary: OnlineRecognizerResult, flush: Boolean, endpoint: Boolean = false
    ): EnglishReading? {
        if (language != SpeechLanguage.HINGLISH || englishFailed) return null
        return try {
            var stream = englishStream
            if (stream == null) {
                if (primary.text.none { it in 'अ'..'ह' }) return null
                englishOffset = audio.englishOffset
                stream = createStream(rec, SpeechLanguage.ENGLISH, leadIn = englishOffset < 0)
                englishStream = stream
                englishFed = maxOf(0, englishOffset)
            }
            if (englishFed < audio.size) {
                stream.acceptWaveform(audio.samples.copyOfRange(englishFed, audio.size), SAMPLE_RATE)
                englishFed = audio.size
            }
            val result = if (flush) drain(rec, stream) else {
                while (rec.isReady(stream)) rec.decode(stream)
                rec.getResult(stream)
            }
            EnglishReading(result, endpoint && result.text.isNotBlank() && !rec.isEndpoint(stream))
        } catch (e: Exception) {
            Log.w(TAG, "Continuing with automatic speech recognition for this turn", e)
            releaseEnglish()
            englishFailed = true
            null
        }
    }

    private fun reading(
        result: OnlineRecognizerResult, length: Int, mode: SpeechLanguage,
        offset: Int = -audio.leadingSamples, scoreWords: Boolean = false
    ) = recognizedText(
        mode, result.text, result.tokens, result.timestamps,
        audio.startSample.toDouble() / SAMPLE_RATE, (audio.startSample + length).toDouble() / SAMPLE_RATE,
        offset, if (scoreWords) result.ysProbs else null
    )

    private fun transcript(
        result: OnlineRecognizerResult, english: OnlineRecognizerResult?, length: Int
    ): RecognizedText {
        val primary = reading(result, length, language)
        if (language != SpeechLanguage.HINGLISH) return primary
        // The English prompt is soft and can itself emit Devanagari. Apply
        // script selection even when the optional second stream is absent.
        val other = if (primary.words.isEmpty() || english == null || english.text.isBlank()) {
            emptyList()
        } else {
            reading(english, length, SpeechLanguage.HINGLISH, englishOffset, scoreWords = true).words
        }
        return selectHinglishText(primary, other)
    }

    /** Accept every sample, including quiet speech, on the original recording clock. */
    @Synchronized
    fun processChunk(
        samples: FloatArray,
        onPartial: (String) -> Unit,
        onFinal: (Utterance) -> Unit
    ) {
        if (!initialized || samples.isEmpty()) return
        val rec = recognizer ?: return
        if (asrStream == null) resetSession()
        val stream = asrStream ?: return

        // Microphone buffers go straight to JNI. Bound large recorded-file reads
        // so their endpoint handling and memory footprint match live operation.
        var offset = 0
        while (offset < samples.size) {
            val block = when {
                samples.size <= fileBlock.size -> samples
                samples.size - offset >= fileBlock.size ->
                    samples.copyInto(fileBlock, 0, offset, offset + fileBlock.size)
                else -> samples.copyOfRange(offset, samples.size)
            }
            offset += block.size
            runSpeakers { it.offer(block) }
            audio.append(block)
            stream.acceptWaveform(block, SAMPLE_RATE)
            // There is no new text or endpoint until an encoder step runs.
            while (rec.isReady(stream)) {
                rec.decode(stream)
                audio.decoded()
                val result = rec.getResult(stream)
                val endpoint = rec.isEndpoint(stream)
                val english = englishReading(rec, result, flush = false, endpoint = endpoint)
                val selected = transcript(result, english?.result, audio.decodedSize)
                if (endSpeechTurn(endpoint, english?.ongoing == true, audio.decodedSize)) {
                    finishTurn(rec, selected, audio.decodedSize)?.let { emitTurn(it, onFinal) }
                    releaseEnglish()
                    rec.reset(stream)
                    stream.setOption("language", language.prompt)
                    audio.commit()
                    cpuPreview = null
                    partialTurns = emptyList()
                    if (lastEmittedPartial.isNotEmpty()) onPartial("")
                    lastEmittedPartial = ""
                } else {
                    val text = selected.text
                    if (text.isNotEmpty() && text != lastEmittedPartial) {
                        lastEmittedPartial = text
                        partialTurns = if (fileMode) emptyList() else previewTurns(text, selected.words)
                        onPartial(text)
                    }
                }
            }
        }
    }

    private fun previewTurns(text: String, words: List<TimedWord>): List<Utterance> {
        val origin = audio.startSample.toDouble() / SAMPLE_RATE
        val limit = (audio.startSample + audio.decodedSize).toDouble() / SAMPLE_RATE
        val start = words.firstOrNull()?.startSec ?: origin
        val end = words.lastOrNull()?.endSec ?: limit
        if (speakerWorker != null) return timeline.preview(text, words, start, end)
        if (embeddingExtractor == null) return emptyList()
        // The CPU fallback needs an actual voice sample. Compute just once per turn
        // and reuse the same assignment at the endpoint, avoiding a second inference.
        if (cpuPreview == null && words.size >= 2 && end - start >= 1.6) {
            val from = ((start - origin - 0.24) * SAMPLE_RATE).toInt().coerceAtLeast(0)
            val until = ((end - origin + 0.16) * SAMPLE_RATE).toInt().coerceAtMost(audio.size)
            cpuPreview = assignProvisionalSpeaker(from, until, end - start)
        }
        val (id, label) = cpuPreview ?: return emptyList()
        return listOf(Utterance("live", id, label, text, start, end, isFinal = false))
    }

    /** Drain lookahead exactly once. Padding is never counted as recorded PCM. */
    @Synchronized
    fun flushPending(onFinal: (Utterance) -> Unit) {
        val rec = recognizer ?: return
        val stream = asrStream ?: return
        asrStream = null
        try {
            runSpeakers {
                it.finish()
                timelineComplete = receivedSpans
            }
            if (audio.size != 0) {
                val result = drain(rec, stream)
                val english = englishReading(rec, result, flush = true)
                finishTurn(rec, transcript(result, english?.result, audio.size), audio.size)?.let { emitTurn(it, onFinal) }
            }
        } finally {
            // inputFinished() is terminal for the native feature extractor.
            // reset() only starts another segment on a still-open stream.
            partialTurns = emptyList()
            cpuPreview = null
            releaseEnglish()
            stream.release()
        }
    }

    private fun drain(rec: OnlineRecognizer, stream: OnlineStream): OnlineRecognizerResult {
        stream.acceptWaveform(FINAL_PADDING, SAMPLE_RATE)
        stream.inputFinished()
        while (rec.isReady(stream)) rec.decode(stream)
        return rec.getResult(stream)
    }

    private fun finishTurn(
        rec: OnlineRecognizer, selected: RecognizedText, length: Int
    ): Utterance? {
        if (selected.text.isNotEmpty()) return buildFinalUtterance(selected, length, language)
        // Keep the existing speech-gated rescue for an empty or unusable
        // auto result. Do not replay the next turn's lookahead.
        if (language != SpeechLanguage.HINGLISH || length < SAMPLE_RATE / 2 || !hasSpeech(length)) return null
        val retry = createStream(rec, SpeechLanguage.ENGLISH, leadIn = audio.leadingSamples > 0)
        return try {
            retry.acceptWaveform(audio.samples.copyOf(length), SAMPLE_RATE)
            val fallback = reading(drain(rec, retry), length, SpeechLanguage.ENGLISH)
            if (fallback.text.isNotEmpty()) buildFinalUtterance(fallback, length, SpeechLanguage.ENGLISH) else null
        } finally {
            retry.release()
        }
    }

    /** Start a fresh meeting without reloading the model weights. */
    @Synchronized
    fun resetSession() {
        releaseEnglish()
        asrStream?.release()
        asrStream = null
        vad?.reset()
        speakerClusterer.reset()
        runSpeakers { it.reset() }
        clearTimeline()
        resetTrackingState()
        asrStream = recognizer?.let { createStream(it, language, leadIn = true) }
    }

    /** After close(), reuse completed GPU results only for the matching recording's turns.
     * Other recordings and phones without usable GPU graphs still get CPU refinement. */
    @Synchronized
    fun diarizeMeeting(wavFile: File, utterances: List<Utterance>): List<Utterance> {
        if (utterances.isEmpty() || !wavFile.isFile) return utterances

        if (timelineComplete && utterances.all { it.id in emittedIds }) {
            val live = timeline.alignAll(utterances, wordsById)
            // Only recheck short, unstable live recordings after the streaming models
            // have closed. Never schedule an extra full-hour pass when Stop is tapped.
            if (fileMode || initialized || wavFile.length() > MAX_REVIEW_WAV_BYTES ||
                !NemotronDiarizer.isFileModeAvailable(modelsDir)) return live
            return reviewSpeakerChanges(live) {
                val review = SpeakerTimeline()
                val gate = SpeakerEvidence()
                NemotronDiarizer(modelsDir, mixedPrecision, fileMode = true).use { model ->
                    forEachSpeechFrame(wavFile) { frame -> review.addAll(gate.accept(model.push(frame))) }
                    review.addAll(gate.accept(model.finish()))
                }
                // The live transcript is already split at word boundaries. Keep those
                // evidence IDs so names and timestamp replay survive the review.
                review.alignAll(live)
            }
        }
        val segModel = findDiarizationSegModel()
        val embModel = findDiarizationEmbModel()
        if (segModel == null || embModel == null) {
            Log.w(TAG, "Diarization models missing; returning provisional speaker labels")
            return utterances
        }

        // The full pass needs two FloatArrays plus JNI space. Keep the streaming
        // voice labels for long sessions that would exhaust this phone's Java heap.
        val heap = Runtime.getRuntime()
        val available = heap.maxMemory() - (heap.totalMemory() - heap.freeMemory())
        if (wavFile.length() * 6L > available) {
            Log.w(TAG, "Keeping live speaker labels because the full recording exceeds free heap")
            return utterances
        }

        val samples = try {
            val (_, raw) = WavCodec.readWav16Mono(wavFile)
            raw
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read meeting WAV for diarization: ${wavFile.absolutePath}", t)
            return utterances
        }

        if (samples.isEmpty()) return utterances

        val normalized = AudioNormalizer.normalizeAdaptiveAgc(samples)
        val config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                    model = segModel.absolutePath
                ),
                numThreads = 2,
                debug = false,
                provider = "cpu"
            ),
            embedding = SpeakerEmbeddingExtractorConfig(
                model = embModel.absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu"
            ),
            clustering = FastClusteringConfig(
                numClusters = -1,
                threshold = 0.46f
            ),
            minDurationOn = 0.3f,
            minDurationOff = 0.5f
        )

        var diarizer: OfflineSpeakerDiarization? = null
        return try {
            diarizer = OfflineSpeakerDiarization(null, config)
            val rawSegments = diarizer.process(normalized)
            if (rawSegments.isEmpty()) {
                utterances
            } else {
                val spans = rawSegments.map { seg ->
                    DiarizationSpan(
                        startSec = seg.start.toDouble(),
                        endSec = seg.end.toDouble(),
                        rawSpeakerId = seg.speaker
                    )
                }
                val confirmed = SpeakerEvidence().accept(spans)
                SpeakerTimeline().apply { addAll(confirmed) }.alignAll(utterances, wordsById)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Offline diarization failed; falling back to provisional labels", t)
            utterances
        } finally {
            try {
                diarizer?.release()
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    override fun close() {
        initialized = false
        releaseEnglish()
        releaseGpu()
        try {
            asrStream?.release()
        } catch (_: Exception) {
        }
        asrStream = null

        try {
            recognizer?.release()
        } catch (_: Exception) {
        }
        recognizer = null

        try {
            vad?.release()
        } catch (_: Exception) {
        }
        vad = null

        try {
            embeddingExtractor?.release()
        } catch (_: Exception) {
        }
        embeddingExtractor = null

        resetTrackingState()
    }

    // Silero only decides whether a blank auto result warrants a second pass.
    // It never gates ASR, cuts off an active turn, or discards a quiet onset.
    private fun hasSpeech(length: Int): Boolean {
        val detector = vad ?: return false
        detector.reset()
        var offset = 0
        while (offset < length) {
            val count = minOf(vadWindow.size, length - offset)
            audio.samples.copyInto(vadWindow, 0, offset, offset + count)
            if (count < vadWindow.size) vadWindow.fill(0f, count)
            detector.acceptWaveform(vadWindow)
            if (detector.isSpeechDetected() || !detector.empty()) return true
            offset += count
        }
        return false
    }

    private fun buildFinalUtterance(
        result: RecognizedText,
        length: Int,
        mode: SpeechLanguage
    ): Utterance {
        val (text, words) = result
        val origin = audio.startSample.toDouble() / SAMPLE_RATE
        val limit = (audio.startSample + length).toDouble() / SAMPLE_RATE
        // Include a little context before the first RNN-T emission for replay.
        val start = words.firstOrNull()?.let { maxOf(origin, it.startSec - 0.24) } ?: origin
        val end = words.lastOrNull()?.let { minOf(limit, it.endSec + 0.16) } ?: limit
        val from = ((start - origin) * SAMPLE_RATE).toInt().coerceIn(0, length)
        val endIndex = ((end - origin) * SAMPLE_RATE).toInt().coerceIn(from, length)
        // Context padding helps identify the voice but must not make a short
        // response look long enough to enroll as a new speaker.
        val speechSeconds = if (words.isEmpty()) end - start else words.last().endSec - words.first().startSec
        val (speakerId, speakerLabel) = cpuPreview ?: assignProvisionalSpeaker(from, endIndex, speechSeconds)
        var sumSq = 0.0
        for (i in from until endIndex) {
            val sample = audio.samples[i].toDouble()
            sumSq += sample * sample
        }
        val utterance = Utterance(
            speakerId = speakerId,
            speakerLabel = speakerLabel,
            text = text,
            startSec = start,
            endSec = end,
            rmsBeforeGain = kotlin.math.sqrt(sumSq / maxOf(1, endIndex - from)).toFloat(),
            languageHint = mode.prompt,
            isFinal = true
        )
        if (words.isNotEmpty()) wordsById[utterance.id] = words
        return utterance
    }

    private fun assignProvisionalSpeaker(from: Int, endIndex: Int, speechSeconds: Double): Pair<String, String> {
        val extractor = embeddingExtractor
        if (extractor == null || endIndex - from < MIN_EMBEDDING_SAMPLES) {
            return speakerClusterer.lastSpeaker
        }
        // Cap synchronous speaker work even when a talker goes on for 20 s.
        val audioCopy = audio.samples.copyOfRange(from, minOf(endIndex, from + MAX_EMBEDDING_SAMPLES))
        var embStream: OnlineStream? = null
        return try {
            embStream = extractor.createStream()
            embStream.acceptWaveform(audioCopy, SAMPLE_RATE)
            embStream.inputFinished()
            if (extractor.isReady(embStream)) {
                val embedding = extractor.compute(embStream)
                speakerClusterer.assign(embedding, minOf(speechSeconds, audioCopy.size.toDouble() / SAMPLE_RATE))
            } else {
                speakerClusterer.lastSpeaker
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Embedding unavailable. Retaining the last speaker.", t)
            speakerClusterer.lastSpeaker
        } finally {
            try {
                embStream?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun resetTrackingState() {
        audio.reset()
        lastEmittedPartial = ""
        partialTurns = emptyList()
        cpuPreview = null
    }

    private fun findVadModel(): File? {
        return File(modelsDir, "vad/silero_vad_v5.onnx").takeIf { it.isFile }
    }

    private fun findAsrFiles(): AsrFiles? {
        val dir = File(modelsDir, "asr")
        val encoder = File(dir, "encoder.int8.onnx")
        val decoder = File(dir, "decoder.int8.onnx")
        val joiner = File(dir, "joiner.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        return if (encoder.isFile && decoder.isFile && joiner.isFile && tokens.isFile) {
            AsrFiles(encoder = encoder, decoder = decoder, joiner = joiner, tokens = tokens)
        } else {
            null
        }
    }

    private fun findDiarizationSegModel(): File? {
        val int8 = File(modelsDir, "diarization-seg/model.int8.onnx")
        if (int8.isFile) return int8
        val fp32 = File(modelsDir, "diarization-seg/model.onnx")
        return fp32.takeIf { it.isFile }
    }

    private fun findDiarizationEmbModel(): File? {
        val dir = File(modelsDir, "diarization-emb")
        val preferred = File(dir, DEFAULT_EMB_FILENAME)
        if (preferred.isFile) return preferred
        return dir.listFiles()?.firstOrNull { it.isFile && it.extension.equals("onnx", ignoreCase = true) }
    }

    fun findLlmModel(): File? {
        val dir = File(modelsDir, "llm")
        val preferred = File(dir, DEFAULT_LLM_FILENAME)
        return preferred.takeIf { it.isFile && it.length() >= 1024L }
    }
}
