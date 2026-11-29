package com.cy01.audio

import com.cy01.link.AudioMode
import com.cy01.link.AudioRouteArbiter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Records lease acquire/release without touching [SystemAudioGateway] at all,
 * so [ScoMicrophoneSourceTest] can assert *that* the route was leased around
 * the capture loop without re-testing [AndroidAudioRouteArbiter]'s own
 * acquire/restore mechanics (covered by [AndroidAudioRouteArbiterTest]).
 */
class FakeAudioRouteArbiter(
    private val failWith: Throwable? = null,
) : AudioRouteArbiter {

    private val _mode = MutableStateFlow(AudioMode.IDLE)
    override val mode: StateFlow<AudioMode> = _mode

    var acquireCount = 0
        private set
    var releaseCount = 0
        private set
    var lastReason: String? = null
        private set

    override suspend fun <T> withCommunication(reason: String, block: suspend () -> T): T {
        lastReason = reason
        acquireCount++
        failWith?.let { throw it }
        _mode.value = AudioMode.COMMUNICATION_SCO
        try {
            return block()
        } finally {
            releaseCount++
            _mode.value = AudioMode.IDLE
        }
    }
}
