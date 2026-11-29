package com.cy01.companion.glasses

import com.cy01.companion.ask.LocalReplayController
import com.cy01.companion.shell.OperationJobs
import com.cy01.companion.voice.VoiceModeController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class MicTestResult(val words: String, val testedAt: Long, val failure: String?)

/** No providers or history writers. Uses the same permission/service path as normal capture. */
class LocalAudioTests(
    private val scope: CoroutineScope,
    private val voice: VoiceModeController,
    val playback: LocalReplayController,
    private val requestTransientCapture: () -> Unit,
    private val stopCapture: suspend () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val jobs = OperationJobs()
    val micBusy = jobs.busy
    private val result = MutableStateFlow<MicTestResult?>(null)
    val micResult = result.asStateFlow()
    var startsAllowed: () -> Boolean = { true }

    fun playTestAnswer() {
        if (startsAllowed()) playback.replay("This is a local test answer from Glasses. Check where you hear it.")
    }

    fun startMicTest() {
        if (!startsAllowed() || micBusy.value || voice.uiState.value.capturing) return
        result.value = null
        jobs.launch(scope) {
            val previousCapture = voice.uiState.value.captureId
            var started = false
            try {
                requestTransientCapture()
                val capture = withTimeoutOrNull(10_000) {
                    voice.uiState.first { it.captureId != previousCapture && it.transientCapture }
                }
                if (capture == null) {
                    result.value = MicTestResult("", clock(), voice.uiState.value.failure ?: "Microphone did not start")
                } else {
                    started = true
                    withTimeoutOrNull(8_000) { voice.uiState.first { !it.capturing } }
                }
            } finally {
                withContext(NonCancellable) { stopCapture() }
                if (started) {
                    val state = voice.uiState.value
                    result.value = MicTestResult(state.finals.asReversed().joinToString(" ") { it.text }, clock(), state.failure)
                }
            }
        }
    }

    suspend fun cancelAndJoin() = jobs.cancelAndJoin()
}
