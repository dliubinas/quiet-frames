package com.cy01.ai.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.cy01.ai.VoiceSpec
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * [TtsEngine] over Android's platform `TextToSpeech`.
 *
 * Chosen over a cloud voice because it is free, works offline, and routes to
 * the glasses over A2DP like any other audio. A cloud synthesiser can be added
 * later behind the same interface without touching anything above it.
 *
 * Deliberately thin, and untested by unit tests: initialisation is
 * asynchronous, rendering goes through a callback listener, and the whole thing
 * holds native resources. [EngineSpeechSynthesizer] carries the logic worth
 * asserting and is tested against a fake.
 */
class AndroidTtsEngine(context: Context) : TtsEngine {

    private val ready = CompletableDeferred<Result<Unit>>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result<Unit>>>()

    private val tts = TextToSpeech(context.applicationContext) { status ->
        ready.complete(
            if (status == TextToSpeech.SUCCESS) {
                Result.success(Unit)
            } else {
                Result.failure(TtsFailure.EngineUnavailable("init status $status"))
            },
        )
    }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                pending.remove(utteranceId)?.complete(Result.success(Unit))
            }

            @Deprecated("Superseded by the errorCode overload", ReplaceWith(""))
            override fun onError(utteranceId: String?) {
                pending.remove(utteranceId)
                    ?.complete(Result.failure(TtsFailure.SynthesisFailed("unspecified error")))
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                pending.remove(utteranceId)
                    ?.complete(Result.failure(TtsFailure.SynthesisFailed("error code $errorCode")))
            }
        })
    }

    override suspend fun prepare(voice: VoiceSpec): Result<Unit> {
        val readiness = ready.await()
        if (readiness.isFailure) return readiness

        val locale = Locale.forLanguageTag(voice.languageTag)
        when (tts.setLanguage(locale)) {
            TextToSpeech.LANG_MISSING_DATA, TextToSpeech.LANG_NOT_SUPPORTED ->
                return Result.failure(TtsFailure.LanguageUnsupported(voice.languageTag))
        }
        voice.voiceId?.let { requested ->
            tts.voices?.firstOrNull { it.name == requested }?.let { tts.voice = it }
        }
        return Result.success(Unit)
    }

    override suspend fun synthesizeToFile(
        text: String,
        voice: VoiceSpec,
        destination: File,
    ): Result<Unit> {
        val readiness = prepare(voice)
        if (readiness.isFailure) return readiness

        val utteranceId = "cy01-" + System.nanoTime()
        val completion = CompletableDeferred<Result<Unit>>()
        pending[utteranceId] = completion

        val queued = tts.synthesizeToFile(text, Bundle(), destination, utteranceId)
        if (queued != TextToSpeech.SUCCESS) {
            pending.remove(utteranceId)
            return Result.failure(TtsFailure.SynthesisFailed("queue status $queued"))
        }
        try {
            return completion.await()
        } finally {
            pending.remove(utteranceId)
            if (!completion.isCompleted) tts.stop()
        }
    }

    override fun shutdown() {
        tts.stop()
        tts.shutdown()
    }
}
