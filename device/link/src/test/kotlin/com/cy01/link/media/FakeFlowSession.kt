package com.cy01.link.media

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
 * A glasses session for the flow tests: records what was sent, honours its transfer capability the way the real session does, and lets a test push frames back.
 *
 * `Cy01SessionImplTest` is where the *gate* is tested against the real
 * implementation; this fake exists so the flow's ordering and teardown can be
 * exercised without a GATT transport.
 */
internal class FakeFlowSession : Cy01Session {

    val sent = mutableListOf<Cy01Command>()

    /** Runs after a permitted command is written; a test uses it to reply. */
    var onSend: suspend (Cy01Command) -> Unit = {}

    private val _events = MutableSharedFlow<Cy01DomainEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    /** How many collectors the event flow has right now. */
    val subscribers: Int
        get() = _events.subscriptionCount.value

    override val events: SharedFlow<Cy01DomainEvent> = _events.asSharedFlow()

    override val state: StateFlow<Cy01ConnectionState> =
        MutableStateFlow(Cy01ConnectionState.Ready(mtu = 517, sinceEpochMs = 0)).asStateFlow()

    override val telemetry: StateFlow<Cy01Telemetry> =
        MutableStateFlow(Cy01Telemetry.Empty).asStateFlow()

    override val opus: Flow<OpusFrame> = emptyFlow()

    override val thumbnailFrames: Flow<Cy01Frame> = emptyFlow()

    override suspend fun send(command: Cy01Command): SendResult = SendResult.Rejected(
        "${command.name()} is ${command.risk()}, which this session does not permit",
    )

    private var issued: Cy01TransferCapability? = null

    /** Issues one capability, as the real session does. */
    override fun openTransfer(ownerAction: String): Cy01TransferCapability? =
        if (issued == null) Cy01TransferCapability(ownerAction).also { issued = it } else null

    /** What a send may return; a test can make the heartbeat fail. */
    var capabilityResult: (Cy01Command) -> SendResult = { SendResult.Sent }

    override suspend fun send(command: Cy01Command, capability: Cy01TransferCapability): SendResult {
        if (capability !== issued || !capability.claim(command)) {
            return SendResult.Rejected("${command.name()} is not allowed by this session's transfer capability")
        }
        val result = capabilityResult(command)
        if (result is SendResult.Sent) sent += command
        onSend(command)
        return result
    }

    suspend fun emitRaw(command: Int, payload: ByteArray) {
        _events.emit(Cy01DomainEvent.Unknown(command, payload))
    }

    companion object {
        fun payload(hex: String): ByteArray {
            val compact = hex.replace(" ", "")
            return ByteArray(compact.length / 2) {
                compact.substring(it * 2, it * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
