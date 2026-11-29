package com.cy01.link.transfer

import com.cy01.link.Cy01TransferCapability
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01Telemetry
import com.cy01.link.OpusFrame
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01Frame
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * A session that records what was sent and lets a test push events back.
 *
 * It honours only the transfer capability it issued, in order, as the real session does;
 * the real gate itself is tested against `Cy01SessionImpl`. Set [capabilityAware] to false
 * to fall back to the interface default, which ignores the capability.
 */
class FakeTransferSession(
    private val capabilityAware: Boolean = true,
    private val writeResult: SendResult = SendResult.Sent,
    /** Sends READ_ONLY commands without a capability, as a production session does. */
    private val readOnlyAllowed: Boolean = false,
) : Cy01Session {

    /** Every command handed to [send], in order, whether or not it was permitted. */
    val attempted = mutableListOf<Cy01Command>()

    /** Only the commands that actually got as far as "sent". */
    val sent = mutableListOf<Cy01Command>()

    /** Capabilities presented alongside a send, in order. */
    val capabilities = mutableListOf<Cy01TransferCapability?>()

    private var issued: Cy01TransferCapability? = null

    /** Issues one capability, as the real session does. */
    override fun openTransfer(ownerAction: String): Cy01TransferCapability? =
        if (issued == null) Cy01TransferCapability(ownerAction).also { issued = it } else null

    /** Result for a capability send; a test may make one step fail. */
    var capabilityResult: (Cy01Command) -> SendResult = { writeResult }

    private val _events = MutableSharedFlow<Cy01DomainEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val events: SharedFlow<Cy01DomainEvent> = _events.asSharedFlow()

    override val state: StateFlow<Cy01ConnectionState> =
        MutableStateFlow(Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0)).asStateFlow()

    override val telemetry: StateFlow<Cy01Telemetry> =
        MutableStateFlow(Cy01Telemetry.Empty).asStateFlow()

    override val opus: Flow<OpusFrame> = emptyFlow()

    override val thumbnailFrames: Flow<Cy01Frame> = emptyFlow()

    /** What the fake does when a command arrives; a test may replace it. */
    var onSend: suspend (Cy01Command) -> Unit = {}

    override suspend fun send(command: Cy01Command): SendResult {
        attempted += command
        capabilities += null
        if (readOnlyAllowed && command.risk() == com.cy01.protocol.Cy01CommandRisk.READ_ONLY) {
            sent += command
            onSend(command)
            return SendResult.Sent
        }
        // A session without a capability permits READ_ONLY only, as production does.
        return SendResult.Rejected(
            "${command.name()} is ${command.risk()}, which this session does not permit",
        )
    }

    override suspend fun send(command: Cy01Command, capability: Cy01TransferCapability): SendResult {
        if (!capabilityAware) return send(command)
        attempted += command
        capabilities += capability
        if (capability !== issued || !capability.claim(command)) {
            return SendResult.Rejected("${command.name()} is not allowed by this session's transfer capability")
        }
        val result = capabilityResult(command)
        if (result is SendResult.Sent) {
            sent += command
        }
        onSend(command)
        return result
    }

    /** Pushes one event onto the session's flow, as the real decoder would. */
    suspend fun emit(event: Cy01DomainEvent) {
        _events.emit(event)
    }

    /** Pushes a raw frame the way an undecoded layout reaches a consumer. */
    suspend fun emitRaw(command: Int, payload: ByteArray) {
        emit(Cy01DomainEvent.Unknown(command, payload))
    }
}
