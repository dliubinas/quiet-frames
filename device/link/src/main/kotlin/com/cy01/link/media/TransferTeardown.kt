package com.cy01.link.media

/**
 * What teardown actually did, in order, for the session record.
 *
 * A list of strings rather than a boolean because the interesting thing about
 * this teardown is which of its steps ran at all: "no exit command sent" is a
 * fact worth writing down next to a transfer that ended badly.
 */
internal data class TeardownRecord(val steps: List<String>)

/**
 * Cancels the phone-side join, stops discovery and releases the interface binding.
 * The guarded caller owns BLE cleanup. Group removal is opt-in and disabled by default.
 */
internal class TransferTeardown(
    private val join: P2pClientJoin,
    private val releaseBinding: () -> Unit = {},
    /** Optional cleanup seam. The guarded flow leaves it unset. */
    private val exitCommand: (suspend () -> Unit)? = null,
    /** Optional phone-side group removal. The guarded flow leaves it unset. */
    private val removeGroup: (suspend () -> Unit)? = null,
    /** Only the guarded import opts into reporting framework cancellation failures. */
    private val reportCancelFailures: Boolean = false,
) {
    /**
     * Runs every step, never throwing. A teardown that gives up halfway because
     * one step failed would leave more behind than one that keeps going.
     */
    suspend fun run(): TeardownRecord {
        val steps = mutableListOf<String>()

        runCatching { join.cancelConnect(reportFailures = reportCancelFailures) }
            .onSuccess { steps += "P2P connection and discovery cancelled" }
            .onFailure { steps += "P2P cancel failed: ${it.message ?: it.javaClass.simpleName}" }

        runCatching { join.close() }
            .onFailure { steps += "P2P channel close failed: ${it.message ?: it.javaClass.simpleName}" }

        runCatching { releaseBinding() }
            .onSuccess { steps += "interface binding token released" }
            .onFailure { steps += "binding release failed: ${it.message ?: it.javaClass.simpleName}" }

        val leaveGroup = removeGroup
        steps += if (leaveGroup == null) {
            "group not removed (disabled for this transfer)"
        } else {
            runCatching { leaveGroup() }
                .fold({ "group removed" }, { "group removal failed: ${it.message}" })
        }

        val exit = exitCommand
        steps += if (exit == null) {
            "teardown sent no BLE command (the calling flow owns BLE cleanup)"
        } else {
            runCatching { exit() }
                .fold({ "exit command sent" }, { "exit command failed: ${it.message}" })
        }

        return TeardownRecord(steps)
    }
}
