package com.cy01.companion.ask

import com.cy01.companion.assistant.AssistantAnswer
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantState
import com.cy01.companion.shell.OperationJobs
import com.cy01.companion.voice.CapturedFinal
import com.cy01.companion.voice.VoiceModeController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class QuestionDraft(
    val checkedText: String,
    val source: CapturedFinal?,
    val recognizer: String,
) {
    val emptyCapture: Boolean get() = source == null
}

data class AskTurn(
    val requestId: Long,
    val prompt: String,
    val source: CapturedFinal?,
    val provider: String,
    val answer: AssistantAnswer? = null,
    val status: AssistantState = AssistantState.Idle,
)

data class AskUiState(
    val listening: Boolean = false,
    val capturing: Boolean = false,
    val captureStarted: Boolean = false,
    val finishing: Boolean = false,
    val partial: String? = null,
    val finals: List<CapturedFinal> = emptyList(),
    val draft: QuestionDraft? = null,
    val recognizer: String = "Parakeet 110M",
    val turns: List<AskTurn> = emptyList(),
    val failure: String? = null,
    val preparing: Boolean = false,
)

/** Process-owned transient review state. Only [ask] can dispatch a text request. */
class AskController(
    private val voice: VoiceModeController,
    private val assistant: AssistantPipeline,
    val replay: LocalReplayController,
    private val scope: CoroutineScope,
    private val stopListening: suspend () -> Unit,
    private val preparePrompt: suspend (Long?, String) -> Long? = { _, _ -> null },
) {
    private val _state = MutableStateFlow(AskUiState())
    val state = _state.asStateFlow()
    private val jobs = OperationJobs()
    val busy = combine(state, jobs.busy) { state, work -> state.listening || state.finishing || work }
    var startsAllowed: () -> Boolean = { true }
    private var previousCaptureId: String? = null
    private var activeCaptureId: String? = null
    private var generation = 0L
    private var draftVersion = 0L

    init {
        scope.launch {
            voice.uiState.collect { voiceState ->
                val current = _state.value
                if (current.listening || current.finishing) {
                    if (activeCaptureId == null && voiceState.captureId != previousCaptureId) {
                        activeCaptureId = voiceState.captureId
                    }
                    if (activeCaptureId != null && voiceState.captureId == activeCaptureId) {
                        _state.value = current.copy(partial = voiceState.partial, finals = voiceState.finals,
                            failure = voiceState.failure, capturing = voiceState.capturing, captureStarted = true)
                    } else if (voiceState.failure != null) {
                        _state.value = current.copy(failure = voiceState.failure)
                    }
                }
            }
        }
        scope.launch {
            combine(assistant.state, assistant.answer) { status, answer -> status to answer }
                .collect { (status, answer) ->
                    val id = assistant.requestId
                    _state.value = _state.value.copy(turns = _state.value.turns.map { turn ->
                        turn.copy(
                            answer = answer?.takeIf { it.requestId == turn.requestId } ?: turn.answer,
                            status = if (turn.requestId == id) status else when (turn.status) {
                                is AssistantState.Thinking, is AssistantState.Speaking ->
                                    AssistantState.Failed(turn.prompt, "Superseded by another question")
                                else -> turn.status
                            },
                        )
                    })
                }
        }
    }

    fun startListening(recognizer: String, requestCapture: () -> Unit) {
        if (!startsAllowed() || _state.value.listening || _state.value.finishing || voice.uiState.value.capturing ||
            assistant.busy.value || replay.busy.value) return
        generation++
        previousCaptureId = voice.uiState.value.captureId
        activeCaptureId = null
        _state.value = _state.value.copy(listening = true, capturing = false, captureStarted = false,
            partial = null, finals = emptyList(),
            draft = null, failure = null, recognizer = recognizer)
        requestCapture()
    }

    /** Teardown may discard partials. It never converts them into a recognizer final. */
    fun finish() {
        if (!startsAllowed() || !_state.value.listening || _state.value.finishing) return
        val finishedGeneration = generation
        _state.value = _state.value.copy(finishing = true)
        jobs.launch(scope) {
            stopListening()
            if (finishedGeneration != generation) return@launch
            val finals = voice.uiState.value.takeIf { it.captureId == activeCaptureId }?.finals.orEmpty()
            val selected = finals.firstOrNull()
            _state.value = _state.value.copy(listening = false, capturing = false, finishing = false, partial = null,
                finals = finals, draft = QuestionDraft(selected?.text.orEmpty(), selected, _state.value.recognizer))
        }
    }

    /** Each finalized phrase is selected by its identity, never by a text search. */
    fun checkFinal(key: String) {
        if (_state.value.listening || _state.value.finishing) return
        val source = _state.value.finals.firstOrNull { it.key == key } ?: return
        draftVersion++
        _state.value = _state.value.copy(draft = QuestionDraft(source.text, source, _state.value.recognizer))
    }

    fun editDraft(text: String) {
        val draft = _state.value.draft ?: return
        draftVersion++
        _state.value = _state.value.copy(draft = draft.copy(checkedText = text))
    }

    fun ask() {
        if (!startsAllowed() || _state.value.preparing || assistant.busy.value || replay.busy.value) return
        val draft = _state.value.draft ?: return
        if (draft.checkedText.isBlank()) return
        val prompt = draft.checkedText.trim()
        _state.value = _state.value.copy(preparing = true)
        val selectedGeneration = generation
        val selectedVersion = draftVersion
        jobs.launch(scope) {
            try {
                val correctionId = preparePrompt(draft.source?.utteranceId, prompt)
                if (generation != selectedGeneration || draftVersion != selectedVersion || !startsAllowed()) return@launch
                assistant.ask(prompt, draft.source?.utteranceId, correctionId)
                _state.value = _state.value.copy(draft = null, turns = _state.value.turns + AskTurn(
                    assistant.requestId, prompt, draft.source, assistant.providerName(),
                    answer = assistant.answer.value?.takeIf { it.requestId == assistant.requestId },
                    status = assistant.state.value,
                ))
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (generation == selectedGeneration && draftVersion == selectedVersion)
                    _state.value = _state.value.copy(failure = "Words could not be saved. Nothing was sent.")
            } finally { _state.value = _state.value.copy(preparing = false) }
        }
    }

    fun replay(turn: AskTurn) {
        if (!startsAllowed() || _state.value.listening || assistant.busy.value || voice.uiState.value.capturing) return
        turn.answer?.let { replay.replay(it.reply) }
    }

    suspend fun cancelAndJoin() {
        generation++
        // Stop clears capture review intent; it does not open a draft or dispatch Ask.
        _state.value = _state.value.copy(listening = false, capturing = false, finishing = false, partial = null)
        jobs.cancelAndJoin()
    }
}
