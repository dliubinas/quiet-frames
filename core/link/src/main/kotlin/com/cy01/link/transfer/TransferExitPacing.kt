package com.cy01.link.transfer

import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01FrameCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull

internal const val TRANSFER_EXIT_REPLY_TIMEOUT_MS = 5_000L
internal const val TRANSFER_EXIT_SETTLE_MS = 3_000L

/**
 * Requires a sent exit, a recorded matching reply and a recorded settling interval before
 * the caller can proceed with reset. The caller records exit intent before invoking this.
 */
internal suspend fun awaitExitAndSettle(
    session: Cy01Session,
    capability: Cy01TransferCapability,
    replyTimeoutMs: Long,
    settleMs: Long,
    pause: suspend (Long) -> Unit,
    record: suspend (String) -> Boolean,
): Unit = coroutineScope {
    val sent = CompletableDeferred<SendResult>()
    // Subscribe before sending, so the non-replaying flow also delivers an immediate reply.
    val reply = async {
        session.events
            .onSubscription {
                try {
                    sent.complete(session.send(Cy01CommandFactory.transferModeExitCommand(), capability))
                } catch (error: Throwable) {
                    sent.completeExceptionally(error)
                    throw error
                }
            }
            .mapNotNull(::asExitReply)
            .first()
    }
    try {
        val result = sent.await()
        check(record("02 01 09 (exit): $result")) { "Exit result could not be recorded" }
        check(result is SendResult.Sent) { "Exit was not sent: $result" }
        val payload = withTimeoutOrNull(replyTimeoutMs) { reply.await() }
        val description = payload?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
            ?: "none within $replyTimeoutMs ms"
        check(record("02 01 09 reply: $description")) { "Exit reply could not be recorded" }
        checkNotNull(payload) { "No 02 01 09 reply within $replyTimeoutMs ms" }
        pause(settleMs)
        check(record("settled $settleMs ms")) { "Settle could not be recorded" }
    } finally {
        reply.cancel()
    }
}

private val EXIT_FRAME = Cy01FrameCodec.decode(Cy01CommandFactory.transferModeExitCommand().frame())
private val EXIT_ECHO = EXIT_FRAME.payload()

/** The undecoded frame must echo the exit. The meaning of trailing status bytes is unknown. */
private fun asExitReply(event: Cy01DomainEvent): ByteArray? {
    val unknown = event as? Cy01DomainEvent.Unknown ?: return null
    if (unknown.command != EXIT_FRAME.command()) return null
    val payload = unknown.rawPayload
    if (payload.size < EXIT_ECHO.size) return null
    return payload.takeIf { EXIT_ECHO.indices.all { index -> payload[index] == EXIT_ECHO[index] } }
}
