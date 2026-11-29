package com.cy01.link

import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** The latest sticky values from the glasses. Safe to replay to a new subscriber. */
data class Cy01Telemetry(
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val photos: Int? = null,
    val videos: Int? = null,
    val recordings: Int? = null,
    val musicVolume: Int? = null,
) {
    companion object {
        val Empty = Cy01Telemetry()
    }
}

sealed interface SendResult {
    data object Sent : SendResult
    data class Rejected(val reason: String) : SendResult
    data class Failed(val cause: DisconnectCause) : SendResult
}

/**
 * One connected pair of glasses.
 *
 * Owned by the Application as a process-scoped singleton, *not* by the
 * foreground service. The service only keeps the process alive and declares
 * foreground types; if the session lived inside it, every rebind would be a
 * lifecycle hazard and none of this would be testable without a service.
 *
 * The four-way flow split is deliberate:
 *  - [events] are discrete facts with replay = 0. Replaying a
 *    RecognitionPhotoReady on rotation would double-fire a thumbnail request.
 *  - [telemetry] is sticky state, which is exactly what a freshly opened screen
 *    wants. Replay state; never replay facts.
 *  - [opus] is separate because at the 50 frames per second measured on
 *    hardware (20 ms frames, 40 bytes, 15.8 kbps) it would overflow a shared
 *    buffer within seconds and silently drop a button press.
 *  - [thumbnailFrames] preserves complete CRC-checked `0xFD` frames for the
 *    bounded thumbnail assembler instead of flattening them into an unknown event.
 *
 * [events] must be shared eagerly rather than while-subscribed: the session
 * collects whether or not any UI is watching, because the fixture recorder and
 * background automation depend on it. Stopping collection when the screen turns
 * off would be the worst available failure mode, given how scarce device
 * sessions are.
 */
interface Cy01Session {
    val state: StateFlow<Cy01ConnectionState>

    val events: SharedFlow<Cy01DomainEvent>

    val telemetry: StateFlow<Cy01Telemetry>

    /** Changes synchronously when album values change, before asynchronous UI collectors. */
    val mediaCountsVersion: Long get() = 0

    /** Transport delivery is unknown and all writes on this connection are barred. */
    val writeCallbackTimedOut: Boolean get() = false

    /** Timeout on this transfer's connection, retained even after automatic reconnect. */
    fun transferWriteCallbackTimedOut(capability: Cy01TransferCapability): Boolean = writeCallbackTimedOut

    val opus: Flow<OpusFrame>

    val thumbnailFrames: Flow<Cy01Frame>

    suspend fun send(command: Cy01Command): SendResult

    /** Exclusive, listen-first count query. Uncorrelated/sticky reports cannot satisfy it. */
    suspend fun freshMediaCounts(timeoutMs: Long = 5_000): Result<Cy01DomainEvent.MediaCounts> =
        Result.failure(IllegalStateException("Fresh correlated album counts are unavailable"))

    /**
     * Issues this session's one [Cy01TransferCapability] for [ownerAction], or `null` if it has
     * already issued one. Every transfer write requires the capability from that session.
     * Implementations opt in to transfers by overriding the default `null` result.
     */
    fun openTransfer(ownerAction: String): Cy01TransferCapability? = null

    /**
     * Sends one of the four transfer commands under [capability]. The default ignores the
     * capability and delegates to [send], which refuses them; only the real session honours it.
     */
    suspend fun send(command: Cy01Command, capability: Cy01TransferCapability): SendResult = send(command)
}
