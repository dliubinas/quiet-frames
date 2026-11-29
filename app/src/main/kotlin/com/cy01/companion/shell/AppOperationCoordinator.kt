package com.cy01.companion.shell

import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.vision.VisionNarrationPipeline
import com.cy01.companion.voice.VoiceModeController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class StopOperation(val busy: Flow<Boolean>, val cancelAndJoin: suspend () -> Unit)

/** Process-owned cancellation barrier. Navigation and sheet lifetimes do not own work. */
class AppOperationCoordinator(
    private val scope: CoroutineScope,
    private val operations: List<StopOperation>,
) {
    private val _stopping = MutableStateFlow(false)
    val stopping = _stopping.asStateFlow()
    var startGeneration: Long = 0
        private set
    val startsAllowed: Boolean get() = !_stopping.value
    val busy = (if (operations.isEmpty()) flowOf(false) else
        combine(operations.map { it.busy }) { flags -> flags.any { it } })
        .stateIn(scope, SharingStarted.Eagerly, false)
    private val _observed = MutableStateFlow<Set<String>>(emptySet())
    val observed = _observed.asStateFlow()
    private val _failure = MutableStateFlow<String?>(null)
    val failure = _failure.asStateFlow()

    /** Experiments are observed only: no cancellation or teardown capability is accepted. */
    fun observe(name: String, running: Flow<Boolean>) {
        scope.launch {
            running.collect { active ->
                _observed.value = if (active) _observed.value + name else _observed.value - name
            }
        }
    }

    fun stop() {
        if (_stopping.value) return
        // Close the start gate synchronously, before dispatching any cancellation.
        startGeneration++
        _stopping.value = true
        _failure.value = null
        scope.launch {
            try {
                coroutineScope { operations.map { async { it.cancelAndJoin() } }.awaitAll() }
                _stopping.value = false
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                // Never publish idle on failed teardown; keep starts barred.
                _failure.value = "Stop cleanup failed; work may still be active"
            }
        }
    }

    companion object {
        fun forControllers(
            scope: CoroutineScope, voice: VoiceModeController,
            assistant: AssistantPipeline?, vision: VisionNarrationPipeline,
            stopVoiceRequest: suspend () -> Unit,
            pendingVoice: Flow<Boolean> = flowOf(false),
            extraOperations: List<StopOperation> = emptyList(),
        ): AppOperationCoordinator {
            val coordinator = AppOperationCoordinator(scope, buildList {
                add(StopOperation(combine(voice.uiState, pendingVoice) { state, pending -> state.capturing || pending }) {
                    stopVoiceRequest()
                    voice.stopAndJoin()
                })
                assistant?.let { add(StopOperation(it.busy, it::cancelAndJoin)) }
                add(StopOperation(vision.busy, vision::cancelAndJoin))
                addAll(extraOperations)
            })
            voice.startsAllowed = { coordinator.startsAllowed }
            assistant?.startsAllowed = { coordinator.startsAllowed }
            vision.startsAllowed = { coordinator.startsAllowed }
            return coordinator
        }
    }
}
