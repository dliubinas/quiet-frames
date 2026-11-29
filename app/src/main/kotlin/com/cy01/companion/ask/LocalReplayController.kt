package com.cy01.companion.ask

import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.VoiceSpec
import com.cy01.companion.shell.OperationJobs
import com.cy01.link.SpeakerSink
import com.cy01.model.PcmChunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/** One process instance is shared by answer speech, replay and narration.
 * The PCM flow is collected inside the lock, serializing local synthesis as well as output.
 */
class SerializedSpeaker(private val delegate: SpeakerSink) : SpeakerSink {
    private val mutex = Mutex()
    override suspend fun play(audio: Flow<PcmChunk>) = mutex.withLock { delegate.play(audio) }
}

/** Local TTS only: this owner has neither a provider nor a history writer. */
class LocalReplayController(
    private val scope: CoroutineScope,
    private val synthesizer: SpeechSynthesizer,
    private val speaker: SpeakerSink,
) {
    private val jobs = OperationJobs()
    val busy = jobs.busy
    private val _failure = MutableStateFlow<String?>(null)
    val failure = _failure.asStateFlow()
    var startsAllowed: () -> Boolean = { true }
    private var job: Job? = null

    fun replay(text: String) {
        if (!startsAllowed() || text.isBlank()) return
        val previous = job
        previous?.cancel()
        _failure.value = null
        job = jobs.launch(scope) {
            // Joining the superseded owner prevents its finally blocks overlapping this playback.
            previous?.join()
            try {
                withTimeout(120_000L) {
                    speaker.play(synthesizer.synthesize(text, VoiceSpec(languageTag = "en-US")))
                }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                _failure.value = "Local replay timed out"
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (failure: Exception) {
                _failure.value = "Replay could not be played on Android's current media output"
            }
        }
    }

    suspend fun cancelAndJoin() {
        job?.cancel()
        jobs.cancelAndJoin()
    }
}
