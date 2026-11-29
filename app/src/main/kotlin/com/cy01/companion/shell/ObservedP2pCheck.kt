package com.cy01.companion.shell

import com.cy01.link.media.P2pDiagnosticProgress
import com.cy01.link.media.P2pDiagnosticReport
import com.cy01.link.media.P2pNetworkCheck
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Observation only; all permissions, cleanup and release stay with the existing diagnostic. */
class ObservedP2pCheck(private val delegate: P2pNetworkCheck) : P2pNetworkCheck {
    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()
    override suspend fun run(onProgress: (P2pDiagnosticProgress) -> Unit): P2pDiagnosticReport {
        _running.value = true
        try { return delegate.run(onProgress) } finally { _running.value = false }
    }
    override fun releaseDwell() = delegate.releaseDwell()
}
