package com.cy01.link.transfer

import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01Frame
import com.cy01.protocol.Cy01TransferModeReplyCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull

/** What came back when the glasses were asked to enter Wi-Fi transfer mode. */
sealed interface TransferModeEntryOutcome {
    /** True only when the glasses agreed. Everything else, including silence, is false. */
    val entered: Boolean

    /** One line for an owner-visible transfer screen. */
    val summary: String

    /** The reply matched the recorded acceptance shape. */
    data class Entered(
        val reply: Cy01TransferModeReplyCandidate.Accepted,
    ) : TransferModeEntryOutcome {
        override val entered: Boolean get() = true
        override val summary: String get() = reply.describe()
    }

    /** The entry reply matched the prefix but did not confirm acceptance. */
    data class Unconfirmed(
        val reply: Cy01TransferModeReplyCandidate.Unconfirmed,
    ) : TransferModeEntryOutcome {
        override val entered: Boolean get() = false
        override val summary: String get() = reply.describe()
    }

    /** The command never reached the wire; [result] says why, in the session's own words. */
    data class NotSent(val result: SendResult) : TransferModeEntryOutcome {
        override val entered: Boolean get() = false
        override val summary: String
            get() = when (result) {
                is SendResult.Rejected -> "Transfer-mode entry was refused locally: ${result.reason}"
                is SendResult.Failed -> "Transfer-mode entry could not be written: ${result.cause}"
                SendResult.Sent -> "Transfer-mode entry was written"
            }
    }

    /** No recognizable entry reply arrived by the deadline. The flow tears down without retrying. */
    data class NoReply(val waitedMs: Long) : TransferModeEntryOutcome {
        override val entered: Boolean get() = false
        override val summary: String
            get() = "No transfer-mode reply within $waitedMs ms. The glasses may still have " +
                "entered transfer mode; nothing is re-sent on that guess."
    }
}

/**
 * Sends the captured transfer-entry command once under the issuing session's capability.
 * Subscribe before sending so a fast reply can reach the replay-zero event stream. The
 * general decoder forwards the frame as [Cy01DomainEvent.Unknown]. The transfer parser
 * accepts only the reply shape recorded in the passive capture and both companion runs.
 */
class TransferModeEntry(
    private val session: Cy01Session,
    /**
     * The session's transfer capability, issued by [Cy01Session.openTransfer] for the owner's
     * action. Entry is its first step; a second attempt is refused because the step is spent.
     */
    private val capability: Cy01TransferCapability,
    private val replyTimeoutMs: Long = ENTRY_REPLY_TIMEOUT_MS,
) {
    suspend fun enter(): TransferModeEntryOutcome = coroutineScope {
        val command = Cy01CommandFactory.transferModeEnterCommand()
        val sent = CompletableDeferred<SendResult>()

        val reply = async {
            session.events
                .onSubscription { sent.complete(session.send(command, capability)) }
                .mapNotNull(::asTransferReply)
                .first()
        }

        val sendResult = sent.await()
        if (sendResult !is SendResult.Sent) {
            reply.cancel()
            return@coroutineScope TransferModeEntryOutcome.NotSent(sendResult)
        }

        val answer = withTimeoutOrNull(replyTimeoutMs) { reply.await() }
        if (answer == null) {
            reply.cancel()
            return@coroutineScope TransferModeEntryOutcome.NoReply(replyTimeoutMs)
        }
        when (answer) {
            is Cy01TransferModeReplyCandidate.Accepted -> TransferModeEntryOutcome.Entered(answer)
            is Cy01TransferModeReplyCandidate.Unconfirmed -> TransferModeEntryOutcome.Unconfirmed(answer)
        }
    }

    private fun asTransferReply(
        event: Cy01DomainEvent,
    ): Cy01TransferModeReplyCandidate.Reply? {
        val unknown = event as? Cy01DomainEvent.Unknown ?: return null
        if (unknown.command != Cy01TransferModeReplyCandidate.COMMAND) return null
        return Cy01TransferModeReplyCandidate
            .match(Cy01Frame(unknown.command, unknown.rawPayload))
            .orElse(null)
    }

    private companion object {
        // Project policy. Allows margin over the observed 3.5 s reply without extending entry indefinitely.
        const val ENTRY_REPLY_TIMEOUT_MS = 8_000L
    }
}
