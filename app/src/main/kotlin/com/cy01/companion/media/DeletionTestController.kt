package com.cy01.companion.media

import androidx.annotation.StringRes
import com.cy01.companion.R
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.transfer.DeletionTriggerProbe
import com.cy01.link.transfer.DeletionTriggerResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Where the owner-started deletion-trigger test stands, for the Media tab. */
sealed interface DeletionTestState {
    data object Ready : DeletionTestState

    /** The test was refused before anything was sent; nothing reached the glasses. */
    data class Refused(@get:StringRes val reason: Int) : DeletionTestState

    data class Running(val trail: List<String>) : DeletionTestState

    /** A null result means the test ran but its outcome could not be saved. */
    data class Finished(val result: DeletionTriggerResult?, val trail: List<String>) : DeletionTestState
}

/**
 * Entry point for the album safety test.
 *
 * Only the user's confirmed action requests a transfer capability. The BLE session
 * issues one capability per process. [DeletionResultStore] records the test attempt
 * on disk so relaunching cannot authorize a second one. After the user confirms that
 * the glasses hold one expendable photo, the probe verifies the counts itself.
 */
class DeletionTestController(
    private val scope: CoroutineScope,
    /** The session's `openTransfer`; `null` once the session has issued its capability. */
    private val openTransfer: (String) -> Cy01TransferCapability?,
    private val resultStore: DeletionResultStore,
    private val buildProbe: (Cy01TransferCapability) -> DeletionTriggerProbe,
) {
    private val _state = MutableStateFlow<DeletionTestState>(DeletionTestState.Ready)
    val state: StateFlow<DeletionTestState> = _state.asStateFlow()

    fun run(ownerConfirmedOneExpendablePhoto: Boolean) {
        if (_state.value !is DeletionTestState.Ready) return
        // The UI keeps the button disabled until the owner ticks the confirmation; an
        // unconfirmed call is ignored rather than spending the process's one authorization.
        if (!ownerConfirmedOneExpendablePhoto) return
        // Spent before the grant, whatever happens next: the capability lasts only this process,
        // so this durable mark prevents a second test after relaunch.
        if (!runCatching { resultStore.claimProbeRun() }.getOrDefault(false)) {
            _state.value = DeletionTestState.Refused(R.string.album_safety_test_attempt_unavailable)
            return
        }
        if (!resultStore.save(null)) {
            _state.value = DeletionTestState.Refused(R.string.album_safety_test_previous_result_unavailable)
            return
        }
        val capability = openTransfer("User started the album safety test in Lab") ?: run {
            _state.value = DeletionTestState.Refused(R.string.album_safety_test_transfer_unavailable)
            return
        }
        val probe = buildProbe(capability)
        _state.value = DeletionTestState.Running(emptyList())
        scope.launch {
            _state.value = DeletionTestState.Finished(
                probe.run().takeIf(resultStore::save),
                probe.trail,
            )
        }
    }
}
