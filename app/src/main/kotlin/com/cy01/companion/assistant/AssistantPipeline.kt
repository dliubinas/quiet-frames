package com.cy01.companion.assistant

import android.util.Log
import com.cy01.ai.LlmRequest
import com.cy01.ai.Message
import com.cy01.ai.Role
import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.TextGenerator
import com.cy01.ai.VoiceSpec
import com.cy01.data.db.AssistantTurnDao
import com.cy01.data.db.AssistantTurnEntity
import com.cy01.link.SpeakerSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the assistant is doing, for the screen and the shell to render. */
sealed interface AssistantState {
    data object Idle : AssistantState
    data class Thinking(val prompt: String) : AssistantState
    data class Speaking(val prompt: String, val reply: String) : AssistantState
    data class Completed(val prompt: String, val reply: String) : AssistantState
    data class Failed(val prompt: String?, val reason: String) : AssistantState
}

enum class AnswerSave { Saving, Saved, NotSaved }

/** A delivered reply survives speech cancellation and a failed local save. */
data class AssistantAnswer(
    val requestId: Long,
    val prompt: String,
    val reply: String,
    val provenance: com.cy01.ai.AiProvenance,
    val receivedAtEpochMs: Long,
    val save: AnswerSave = AnswerSave.Saving,
    val turnId: Long? = null,
)

/**
 * App-layer orchestration for transcript -> [TextGenerator] -> reply -> optional speech,
 * persisted as an [AssistantTurnEntity].
 *
 * Lives in `:app` for the same reason [com.cy01.companion.vision.VisionNarrationPipeline]
 * does: `:core:link` must not depend on AI providers.
 *
 * **Two boundaries this class exists to hold.**
 *
 * First, *text only*. [TextGenerator]'s own contract says it takes text and never audio, "so a
 * cloud implementation cannot become a path for ambient audio to escape the device". [ask]
 * therefore accepts a `String` that has already been through on-device recognition. This class
 * has no inbound audio path: it constructs outbound PCM only after a text reply has returned.
 * [Message] content is a `String`, so nothing but text can reach a provider.
 *
 * Second, *asking is an explicit act*. Nothing here subscribes to the transcript stream, and
 * [ask] is never called on the app's own initiative. Auto-sending every final transcript would
 * turn ambient speech into cloud traffic, which is precisely what the capture discipline
 * elsewhere in this app exists to prevent. [cloudAllowed] gates it a second time, the same way
 * the vision pipeline gates scene narration.
 */
class AssistantPipeline(
    private val textGenerator: TextGenerator,
    private val scope: CoroutineScope,
    private val speechSynthesizer: SpeechSynthesizer? = null,
    private val speakerSink: SpeakerSink? = null,
    private val turnDaoProvider: () -> AssistantTurnDao? = { null },
    private val voiceSpec: VoiceSpec = VoiceSpec(languageTag = "en-US"),
    private val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    private val historyTurns: Int = DEFAULT_HISTORY_TURNS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cloudAllowed: () -> Boolean = { true },
    private val reportLocalTimeout: (String) -> Unit = { Log.w("AssistantPipeline", it) },
    /**
     * When this stream reports withdrawal, the pipeline cancels any in-flight ask and clears
     * its conversation context. [cloudAllowed] still checks consent for new asks if this stream
     * is absent. Clearing context on withdrawal requires the stream.
     */
    consentGranted: Flow<Boolean>? = null,
) {
    private val _state = MutableStateFlow<AssistantState>(AssistantState.Idle)
    val state: StateFlow<AssistantState> = _state.asStateFlow()
    private val _answer = MutableStateFlow<AssistantAnswer?>(null)
    val answer = _answer.asStateFlow()
    var requestId: Long = 0L
        private set

    /** Kept in memory so a reply has conversational context without re-reading the database. */
    private val history = ArrayDeque<Message>()

    // The production scope uses Dispatchers.Main. State, generation, history and askJob are
    // confined to that dispatcher; the synchronous prefix after each suspension must finish
    // before another ask or consent withdrawal can interleave on Main.
    private var generation = 0L
    private var askJob: Job? = null
    private val operationJobs = com.cy01.companion.shell.OperationJobs()
    val busy = operationJobs.busy
    var startsAllowed: () -> Boolean = { true }
    private val _uploadProvider = MutableStateFlow<String?>(null)
    val uploadProvider = _uploadProvider.asStateFlow()
    private val _uploads = MutableStateFlow<Map<Long, String>>(emptyMap())
    val uploads = _uploads.asStateFlow()
    var providerName: () -> String = { "the selected text provider" }

    suspend fun cancelAndJoin() {
        if (busy.value) cancel()
        operationJobs.cancelAndJoin()
    }

    init {
        if (consentGranted != null) {
            scope.launch {
                consentGranted.collect { allowed ->
                    if (!allowed) onConsentWithdrawn()
                }
            }
        }
    }

    /**
     * Withdrawing consent must not leave the transcripts that were already sent sitting in memory,
     * ready to be attached as context to the next question if consent is granted again. It also
     * stops anything in flight. During [AssistantState.Thinking] no reply exists yet, so none is
     * spoken or stored. During [AssistantState.Speaking] the reply has already been received and,
     * once its insert returns, stored (see [ask]), so withdrawal stops the speech but leaves that
     * stored turn in place. The exception is the narrow window [ask] describes: a withdrawal after
     * the state becomes Speaking but before the database insert returns cancels the insert, so
     * that turn is not stored.
     *
     * The persisted log is deliberately untouched. Those turns are the owner's own record of what
     * was sent, and silently deleting history is a different decision from closing the gate.
     */
    private fun onConsentWithdrawn() {
        val wasWorking = _state.value is AssistantState.Thinking ||
            _state.value is AssistantState.Speaking
        askJob?.cancel()
        askJob = null
        generation++
        history.clear()
        if (wasWorking) {
            _state.value = AssistantState.Failed(null, "Cloud assistant turned off")
        }
    }

    /**
     * Ask the assistant about [prompt], optionally attributing it to the utterance it came
     * from so the stored turn can be joined back to the transcript.
     *
     * A second ask supersedes an in-flight one rather than queueing behind it: the user has
     * moved on, and the earlier reply is no longer the one they are waiting for.
     *
     * A reply is stored once it has been received, before it is spoken, so cancelling or
     * superseding it during [AssistantState.Speaking] stops the speech and keeps the stored turn,
     * with no mark that it was interrupted. A turn cancelled during [AssistantState.Thinking] is
     * never stored. Cancellation after [AssistantState.Speaking] begins can still interrupt
     * the database insert if it has yet to return.
     */
    fun ask(prompt: String, utteranceId: Long? = null, correctionId: Long? = null) {
        if (!startsAllowed()) return
        val trimmed = prompt.trim()
        askJob?.cancel()
        generation++
        val askGeneration = generation
        requestId = askGeneration

        if (trimmed.isEmpty()) {
            _state.value = AssistantState.Failed(null, "Nothing to ask — the transcript was empty")
            return
        }
        if (!cloudAllowed()) {
            _state.value = AssistantState.Failed(
                trimmed,
                "Enable the cloud assistant and set an API key in settings first",
            )
            return
        }

        _uploadProvider.value = providerName()
        _uploads.value = _uploads.value + (askGeneration to _uploadProvider.value!!)
        _state.value = AssistantState.Thinking(trimmed)
        askJob = operationJobs.launch(scope) {
            try {
                // Time only the provider call here. Persistence and playback have separate
                // deadlines so a slow speaker cannot turn a saved reply into a provider timeout.
                val request = LlmRequest(messages = buildMessages(trimmed))
                val response = try {
                    withTimeoutOrNull(REPLY_TIMEOUT_MS) { textGenerator.complete(request) }
                } finally { _uploads.value = _uploads.value - askGeneration } ?: run {
                    if (askGeneration == generation) {
                        _state.value = AssistantState.Failed(trimmed, "The assistant provider timed out")
                    }
                    return@launch
                }

                val reply = response.text.trim()
                check(reply.isNotEmpty()) { "Assistant returned an empty reply" }
                if (askGeneration != generation) return@launch

                _answer.value = AssistantAnswer(askGeneration, trimmed, reply, response.provenance, clock())

                val synthesizer = speechSynthesizer
                val sink = speakerSink
                if (synthesizer != null && sink != null) {
                    _state.value = AssistantState.Speaking(trimmed, reply)
                } else {
                    // The provider round trip is over. Do not leave a cloud-upload indicator up
                    // while an optional local database write is stalled.
                    _state.value = AssistantState.Completed(trimmed, reply)
                }
                remember(trimmed, reply)
                // withTimeoutOrNull consumes only this timeout's cancellation. A cancellation
                // from the parent or another owner still propagates to the outer handler.
                val persisted = withTimeoutOrNull(PERSISTENCE_TIMEOUT_MS) {
                    persist(trimmed, reply, utteranceId, correctionId, response.provenance)
                }
                if (persisted == null) reportLocalTimeout("Assistant turn persistence timed out")
                updateSave(askGeneration, persisted?.id)
                if (askGeneration != generation) return@launch
                if (synthesizer != null && sink != null) {
                    val played = withTimeoutOrNull(PLAYBACK_TIMEOUT_MS) {
                        sink.play(synthesizer.synthesize(reply, voiceSpec))
                        true
                    }
                    if (played == null) reportLocalTimeout("Assistant reply playback timed out")
                }
                if (askGeneration == generation) {
                    _state.value = AssistantState.Completed(trimmed, reply)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (askGeneration == generation) {
                    _state.value = AssistantState.Failed(
                        trimmed,
                        failure.message ?: failure.javaClass.simpleName,
                    )
                }
            }
        }
        askJob?.invokeOnCompletion { _uploads.value = _uploads.value - askGeneration }
        askJob?.invokeOnCompletion {
            // A canceled insert is not evidence of a committed save.
            if (_answer.value?.requestId == askGeneration && _answer.value?.save == AnswerSave.Saving) {
                updateSave(askGeneration, null)
            }
        }
    }

    /**
     * Persisting must not lose a reply the user can already see, so a database failure
     * surfaces as a note on the turn rather than replacing it with [AssistantState.Failed].
     */
    private suspend fun persist(
        prompt: String,
        reply: String,
        utteranceId: Long?,
        correctionId: Long?,
        provenance: com.cy01.ai.AiProvenance,
    ): Persisted {
        val dao = try {
            turnDaoProvider()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        } ?: return Persisted(null)
        return try {
            Persisted(dao.insert(
                AssistantTurnEntity.of(
                    utteranceId = utteranceId,
                    createdAtEpochMs = clock(),
                    prompt = prompt,
                    responseText = reply,
                    provenance = provenance,
                ).copy(correctionId = correctionId),
            ))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            Persisted(null)
        }
    }

    private data class Persisted(val id: Long?)

    private fun updateSave(requestId: Long, id: Long?) {
        _answer.value?.takeIf { it.requestId == requestId }?.let {
            _answer.value = it.copy(save = if (id != null) AnswerSave.Saved else AnswerSave.NotSaved, turnId = id)
        }
    }

    private fun buildMessages(prompt: String): List<Message> = buildList {
        if (systemPrompt.isNotBlank()) add(Message(Role.SYSTEM, systemPrompt))
        addAll(history)
        add(Message(Role.USER, prompt))
    }

    private fun remember(prompt: String, reply: String) {
        history.addLast(Message(Role.USER, prompt))
        history.addLast(Message(Role.ASSISTANT, reply))
        // Two entries per turn, so the cap is expressed in turns rather than messages.
        while (history.size > historyTurns * 2) {
            history.removeFirst()
        }
    }

    /** Drops conversational context without touching the persisted log. */
    fun clearHistory() {
        history.clear()
    }

    fun cancel(reason: String = "Assistant cancelled") {
        askJob?.cancel()
        askJob = null
        generation++
        val prompt = when (val current = _state.value) {
            is AssistantState.Thinking -> current.prompt
            is AssistantState.Speaking -> current.prompt
            else -> null
        }
        _state.value = AssistantState.Failed(prompt, reason)
    }

    companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "You are a concise assistant for someone wearing smart glasses. " +
                "Replies are read aloud, so answer in one or two short sentences " +
                "and avoid lists, markdown and headings."
        internal const val DEFAULT_HISTORY_TURNS = 8
        internal const val REPLY_TIMEOUT_MS = 60_000L
        /** Local work gets its own, longer bounds and must never be blamed on the provider. */
        internal const val PERSISTENCE_TIMEOUT_MS = 90_000L
        internal const val PLAYBACK_TIMEOUT_MS = 120_000L
    }
}
