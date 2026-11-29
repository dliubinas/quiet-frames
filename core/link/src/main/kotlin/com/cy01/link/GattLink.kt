package com.cy01.link

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

sealed interface WriteResult {
    data object Success : WriteResult
    data class Failed(val status: Int) : WriteResult
    data object TimedOut : WriteResult
    data object NotConnected : WriteResult
}

/**
 * The raw byte transport, below any CY01 semantics.
 *
 * This seam is the one that makes every layer above it testable on a plain JVM
 * with no Android and no hardware — which, given how scarce device sessions are,
 * is the single most valuable property in the codebase. `FixtureGattLink`
 * replays a recorded session here and asserts that the writes the code under
 * test produces match the writes that were recorded.
 */
interface GattLink {
    /** Raw notification payloads from `DE5BF729`, before any decoding. */
    val notifications: Flow<ByteArray>

    /** The negotiated ATT MTU. Frame-splitting behaviour depends on it. */
    val mtu: StateFlow<Int>

    /** An accepted write lost its callback; this connection must never write again. */
    val writeCallbackTimedOut: Boolean get() = false

    suspend fun write(bytes: ByteArray): WriteResult

    fun close()
}
