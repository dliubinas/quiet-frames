package com.cy01.companion.fake

import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01Telemetry
import com.cy01.link.OpusFrame
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update

/**
 * An in-memory, script-driven [Cy01Session].
 *
 * Screens can use this for offline previews and tests without Bluetooth or
 * Android transport. State only changes when [emitState],
 * [emitTelemetry] or [emitEvent] is called, which is exactly what makes it
 * usable from a `@Preview` and from a plain JVM unit test.
 */
class FakeCy01Session(
    initialState: Cy01ConnectionState = Cy01ConnectionState.Idle,
    initialTelemetry: Cy01Telemetry = Cy01Telemetry.Empty,
) : Cy01Session {

    private val _state = MutableStateFlow(initialState)
    override val state: StateFlow<Cy01ConnectionState> = _state.asStateFlow()

    private val _telemetry = MutableStateFlow(initialTelemetry)
    override val telemetry: StateFlow<Cy01Telemetry> = _telemetry.asStateFlow()

    // Generous extra buffer so a script can fire several events back-to-back
    // from a test or a preview without needing a slow collector to keep up.
    private val _events = MutableSharedFlow<Cy01DomainEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<Cy01DomainEvent> = _events.asSharedFlow()

    override val opus: Flow<OpusFrame> = emptyFlow()

    private val _thumbnailFrames = MutableSharedFlow<Cy01Frame>(extraBufferCapacity = 64)
    override val thumbnailFrames: Flow<Cy01Frame> = _thumbnailFrames.asSharedFlow()

    /** What [send] returns for every call; scriptable so a test can force a rejection. */
    var sendResult: SendResult = SendResult.Sent

    private val _sentCommands = MutableStateFlow<List<Cy01Command>>(emptyList())

    /** Every command handed to [send], oldest first — lets a test assert what the UI sent. */
    val sentCommands: StateFlow<List<Cy01Command>> = _sentCommands.asStateFlow()

    override suspend fun send(command: Cy01Command): SendResult {
        _sentCommands.update { it + command }
        return sendResult
    }

    /** Scripts a new connection state, as if the (absent) transport reported one. */
    fun emitState(newState: Cy01ConnectionState) {
        _state.value = newState
    }

    /** Scripts a new telemetry snapshot. */
    fun emitTelemetry(newTelemetry: Cy01Telemetry) {
        _telemetry.value = newTelemetry
    }

    /** Scripts a domain event, suspending until current subscribers have seen it. */
    suspend fun emitEvent(event: Cy01DomainEvent) {
        _events.emit(event)
    }

    /** Non-suspending best-effort version of [emitEvent] for call sites without a coroutine. */
    fun tryEmitEvent(event: Cy01DomainEvent): Boolean = _events.tryEmit(event)

    /** Scripts a complete, CRC-checked thumbnail response frame. */
    suspend fun emitThumbnailFrame(frame: Cy01Frame) {
        _thumbnailFrames.emit(frame)
    }

    /** Non-suspending best-effort thumbnail response for previews and simple fakes. */
    fun tryEmitThumbnailFrame(frame: Cy01Frame): Boolean = _thumbnailFrames.tryEmit(frame)
}
