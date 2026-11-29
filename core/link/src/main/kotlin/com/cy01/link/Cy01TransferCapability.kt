package com.cy01.link

import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01CommandFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Permission for one Wi-Fi transfer. Each of the four commands may be sent at most once.
 * Their order comes from live HeyCyan traffic: entry, heartbeat, exit, P2P reset.
 *
 * To prevent callers from issuing their own grants, a [Cy01Session] honours
 * **only the capability it issued** through
 * [Cy01Session.openTransfer], issues one per session instance, and demands it for these four
 * frames whatever risk classes the session otherwise permits. Constructing a capability
 * directly is therefore harmless: no real session will accept it.
 *
 * Steps may be skipped forward (a failed transfer goes from entry straight to exit), never
 * repeated or taken backwards.
 */
class Cy01TransferCapability(
    /** The owner action this capability answers, for the session record. */
    val ownerAction: String,
) {
    init {
        require(ownerAction.isNotBlank()) { "An owner action must say what the owner asked for" }
    }

    private val next = AtomicInteger(0)

    /** Whether [command] is the next allowed step, or a later one. Pure. */
    fun permits(command: Cy01Command): Boolean {
        val step = stepOf(command) ?: return false
        return step >= next.get()
    }

    /**
     * Consumes the step for [command], returning whether it was allowed. Concurrent claims
     * resolve to one winner; a refused claim consumes nothing.
     */
    fun claim(command: Cy01Command): Boolean {
        val step = stepOf(command) ?: return false
        while (true) {
            val current = next.get()
            if (step < current) return false
            if (next.compareAndSet(current, step + 1)) return true
        }
    }

    /** True once the P2P reset, the last step, has been claimed. */
    val finished: Boolean
        get() = next.get() >= STEPS.size

    override fun toString(): String = "Cy01TransferCapability(ownerAction=$ownerAction, next=${next.get()})"

    companion object {
        /** The four transfer frames, in the order HeyCyan sent them. */
        private val STEPS: List<ByteArray> = listOf(
            Cy01CommandFactory.transferModeEnterCommand().frame(),
            Cy01CommandFactory.transferHeartbeatCommand().frame(),
            Cy01CommandFactory.transferModeExitCommand().frame(),
            Cy01CommandFactory.transferP2pResetCommand().frame(),
        )

        /** The step index of [command], or null if it is not one of the four transfer frames. */
        fun stepOf(command: Cy01Command): Int? {
            val frame = command.frame()
            return STEPS.indexOfFirst { it.contentEquals(frame) }.takeIf { it >= 0 }
        }

        /** Whether [command] is a transfer frame, which no session may send without a capability. */
        fun isTransferCommand(command: Cy01Command): Boolean = stepOf(command) != null
    }
}
