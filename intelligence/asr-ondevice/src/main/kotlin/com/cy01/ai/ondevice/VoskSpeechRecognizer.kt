package com.cy01.ai.ondevice

import com.cy01.ai.AsrCapabilities
import com.cy01.ai.AiProvenance
import com.cy01.ai.SpeechRecognizer
import com.cy01.ai.TranscriptChunk
import com.cy01.model.PcmChunk
import com.cy01.model.Residency
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * [SpeechRecognizer] backed by [Vosk](https://alphacephei.com/vosk/), the only
 * on-device engine that can accept the app's caller-supplied PCM stream — see
 * the KDoc on [SpeechRecognizer] for why the platform `android.speech.SpeechRecognizer`
 * cannot be used here at all.
 *
 * ### Getting a model
 *
 * Download the model separately using the public README's speech model
 * instructions. [modelDir] must point at an already-unpacked
 * Vosk model directory by the time [transcribe] is collected. Its absence is
 * not a crash: it surfaces as [AsrException.ModelNotFound] thrown from the
 * returned flow, which callers are expected to catch (e.g. to show a
 * "download a model" prompt) via [kotlinx.coroutines.flow.catch].
 *
 * ### Model reuse
 *
 * Loading a Vosk model is the expensive part (reads and mmaps the model's
 * graph files); opening a *recognizer* against an already-loaded model is
 * cheap. So the model is loaded once, lazily, on the first [transcribe] call,
 * and kept alive across calls until [close] is invoked — while each
 * [transcribe] call gets its own fresh [org.vosk.Recognizer] session, closed
 * when that call's flow completes or is cancelled. This class is safe to keep
 * as a long-lived singleton for the app's process lifetime.
 *
 * @param languages Vosk model directories don't self-describe their language
 *   in any way this wrapper can introspect, so the caller must state it based
 *   on which model they installed. Passed straight through into
 *   [AsrCapabilities.languages] — get this right, since it's the honesty this
 *   class promises callers.
 */
class VoskSpeechRecognizer internal constructor(
    private val modelDir: File,
    languages: Set<String>,
    private val modelLoader: VoskModelLoader,
    private val dispatcher: CoroutineDispatcher,
) : SpeechRecognizer, Closeable {

    constructor(
        modelDir: File,
        languages: Set<String>,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(modelDir, languages, DefaultVoskModelLoader(), dispatcher)

    override val capabilities: AsrCapabilities = AsrCapabilities(
        languages = languages,
        streaming = true,
        // Vosk supports speaker identification via a separate SpeakerModel, but
        // this pass doesn't wire one up — TranscriptChunk.speakerId is always
        // null. Left false rather than guessed, per the "populate honestly" brief.
        diarization = false,
        onDevice = true,
    )

    private val stateLock = Any()
    private var modelHandle: VoskModelHandle? = null
    private var activeSessions = 0
    private var closed = false
    private val modelId by lazy { modelIdentity(File(modelDir, "am/final.mdl"), "vosk-owner-imported") }

    /** Loads (or returns the cached) model. Runs blocking I/O — call only from [dispatcher]. */
    private fun obtainModel(): VoskModelHandle = synchronized(stateLock) {
        if (closed) throw AsrException.RecognizerClosed()
        (modelHandle ?: loadModel().also { modelHandle = it }).also {
            activeSessions++
        }
    }

    private fun loadModel(): VoskModelHandle = try {
        modelLoader.load(modelDir)
    } catch (failure: LinkageError) {
        throw AsrException.ModelLoadFailed(modelDir, failure)
    }

    override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = flow {
        val model = obtainModel()
        val engine = try {
            model.newRecognizer(PcmChunk.SAMPLE_RATE_HZ.toFloat())
        } catch (failure: Throwable) {
            releaseSession()
            throw if (failure is LinkageError) AsrException.RecognizerCreationFailed(failure) else failure
        }
        var samplesConsumed = 0L
        var segmentStartMs = 0L
        try {
            audio.collect { chunk ->
                require(chunk.sampleRateHz == PcmChunk.SAMPLE_RATE_HZ) {
                    "VoskSpeechRecognizer only accepts ${PcmChunk.SAMPLE_RATE_HZ} Hz " +
                        "audio (the fixed hardware format); got ${chunk.sampleRateHz} Hz. " +
                        "This indicates a bug upstream, not a recoverable runtime condition."
                }
                val started = System.nanoTime()
                val isUtteranceComplete = engine.acceptWaveForm(chunk.samples, chunk.samples.size)
                samplesConsumed += chunk.samples.size
                val nowMs = millisFor(samplesConsumed)
                if (isUtteranceComplete) {
                    val text = extractVoskText(engine.result())
                    if (text.isNotEmpty()) {
                        emit(TranscriptChunk(text = text, isFinal = true, startMs = segmentStartMs, endMs = nowMs,
                            provenance = provenanceSince(started)))
                    }
                    segmentStartMs = nowMs
                } else {
                    val text = extractVoskPartial(engine.partialResult())
                    if (text.isNotEmpty()) {
                        emit(TranscriptChunk(text = text, isFinal = false, startMs = segmentStartMs, endMs = nowMs,
                            provenance = provenanceSince(started)))
                    }
                }
            }
            // Upstream (the mic/BLE source) ended without Vosk ever declaring the
            // last utterance complete — flush whatever it has buffered so a
            // trailing partial isn't silently dropped.
            val flushStarted = System.nanoTime()
            val tailText = extractVoskText(engine.finalResult())
            if (tailText.isNotEmpty()) {
                emit(TranscriptChunk(text = tailText, isFinal = true, startMs = segmentStartMs, endMs = millisFor(samplesConsumed),
                    provenance = provenanceSince(flushStarted)))
            }
        } finally {
            // Runs on normal completion, on upstream error, and on collector
            // cancellation alike — this is what keeps a cancelled transcription
            // from leaking a native Recognizer handle.
            try {
                engine.close()
            } finally {
                releaseSession()
            }
        }
    }.flowOn(dispatcher)

    private fun millisFor(sampleCount: Long): Long = (sampleCount * 1000L) / PcmChunk.SAMPLE_RATE_HZ

    private fun provenanceSince(startedNanos: Long) = AiProvenance(
        providerId = "vosk", modelId = modelId,
        latencyMs = (System.nanoTime() - startedNanos) / 1_000_000,
        residency = Residency.ON_DEVICE_ONLY,
    )

    /** Releases the loaded model, if any. Idempotent. Does not affect in-flight [transcribe] calls' recognizers. */
    override fun close() {
        synchronized(stateLock) {
            closed = true
            closeModelIfIdle()
        }
    }

    private fun releaseSession() {
        synchronized(stateLock) {
            check(activeSessions > 0) { "No active Vosk recognition session to release" }
            activeSessions--
            closeModelIfIdle()
        }
    }

    private fun closeModelIfIdle() {
        if (closed && activeSessions == 0) {
            modelHandle?.close()
            modelHandle = null
        }
    }
}
