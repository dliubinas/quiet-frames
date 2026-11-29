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

/** Final-only Parakeet transcription behind the fixed Silero VAD settings used in the on-phone benchmark. */
class SherpaSpeechRecognizer internal constructor(
    private val modelDir: File,
    private val loader: SherpaModelLoader,
    private val dispatcher: CoroutineDispatcher,
) : SpeechRecognizer, Closeable {
    constructor(modelDir: File, dispatcher: CoroutineDispatcher = Dispatchers.IO) :
        this(modelDir, DefaultSherpaModelLoader(), dispatcher)

    override val capabilities = AsrCapabilities(setOf("en"), streaming = false, diarization = false, onDevice = true)
    private val lock = Any()
    private var model: SherpaModelHandle? = null
    private var sessions = 0
    private var closed = false
    private val modelId by lazy { modelIdentity(File(modelDir, "model.int8.onnx"), SherpaVadSettings.MODEL_ID) }

    private fun acquire(): SherpaModelHandle = synchronized(lock) {
        if (closed) throw AsrException.RecognizerClosed()
        val loaded = model ?: try { loader.load(modelDir).also { model = it } }
        catch (failure: LinkageError) { throw AsrException.ModelLoadFailed(modelDir, failure) }
        sessions++
        loaded
    }

    override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = flow {
        val handle = acquire()
        val engine = try { handle.newEngine() }
        catch (failure: Throwable) {
            release()
            throw if (failure is LinkageError) AsrException.RecognizerCreationFailed(failure) else failure
        }
        var consumed = 0L
        suspend fun emitSegments(segments: List<SherpaSegment>) {
            for (segment in segments) {
                require(segment.samples.size <= SherpaVadSettings.MAX_SEGMENT_SAMPLES) { "VAD segment exceeds 30 seconds" }
                val end = (segment.startSample + segment.samples.size).coerceAtMost(consumed)
                if (segment.samples.isEmpty() || end <= segment.startSample) continue
                val started = System.nanoTime()
                val text = engine.decode(segment.samples).trim()
                if (text.isNotEmpty()) emit(TranscriptChunk(
                    text = text,
                    isFinal = true,
                    startMs = segment.startSample * 1000 / PcmChunk.SAMPLE_RATE_HZ,
                    endMs = end * 1000 / PcmChunk.SAMPLE_RATE_HZ,
                    provenance = AiProvenance("sherpa-onnx", modelId,
                        (System.nanoTime() - started) / 1_000_000, Residency.ON_DEVICE_ONLY),
                ))
            }
        }
        try {
            audio.collect { chunk ->
                require(chunk.sampleRateHz == PcmChunk.SAMPLE_RATE_HZ) { "Sherpa requires 16000 Hz mono PCM" }
                consumed += chunk.samples.size
                emitSegments(engine.accept(chunk.samples))
            }
            emitSegments(engine.flush())
        } finally {
            try { engine.close() } finally { release() }
        }
    }.flowOn(dispatcher)

    private fun release() = synchronized(lock) {
        check(sessions > 0)
        sessions--
        if (closed && sessions == 0) { model?.close(); model = null }
    }

    override fun close() = synchronized(lock) {
        closed = true
        if (sessions == 0) { model?.close(); model = null }
    }
}
