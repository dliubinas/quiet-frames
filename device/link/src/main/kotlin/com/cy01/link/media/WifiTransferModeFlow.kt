package com.cy01.link.media

import android.content.Context
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.SendResult
import com.cy01.link.TransferSession
import com.cy01.link.transfer.TransferModeEntry
import com.cy01.link.transfer.TransferModeHeartbeat
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01Frame
import com.cy01.protocol.Cy01TransferNotifyCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Establishes a bound Wi-Fi Direct transfer session for one guarded action. Live runs recorded
 * accepted BLE entry, one heartbeat, group association and a BLE address report before HTTP.
 * The app subscribes and starts discovery before entry, awaits the heartbeat send, and requires
 * both the association and BLE report before attempting to bind the interface.
 */
class WifiTransferModeFlow internal constructor(
    private val session: Cy01Session,
    private val scope: CoroutineScope,
    private val identity: suspend () -> GlassesIdentity,
    private val join: P2pClientJoin,
    private val heartbeat: TransferModeHeartbeat,
    private val entry: TransferModeEntry,
    private val teardown: TransferTeardown,
    /**
     * Hands the agreed peer address to the binding half. Production passes
     * [AndroidTransferNetwork.acquire] wrapped so the address it resolved here is
     * the address that adapter sees — the adapter then re-derives agreement from
     * the framework itself, which is deliberate double-checking, not duplication.
     */
    private val acquireBinding: suspend (String) -> Result<TransferSession>,
    private val permissionCheck: () -> String?,
    private val rendezvousTimeoutMs: Long = ADDRESS_RENDEZVOUS_TIMEOUT_MS,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /**
     * Durable record of each write's intent and result; returns whether the line was saved.
     * A forward write requires a saved intent. Production passes the app's
     * flushed session notes.
     */
    private val record: suspend (String) -> Boolean = { true },
    /** Import's caller owns BLE cleanup before phone-side teardown, even on entry cancellation. */
    private val deferTeardown: Boolean = false,
) {
    private val rendezvous = TransferRendezvous()

    @Volatile
    private var established = false

    /**
     * Ends the phone side of a transfer that [enterTransferMode] established: cancels the P2P
     * join and releases the binding. The caller owns the BLE exit and conditional reset.
     * This method is idempotent. Guarded import also calls it after a failed/canceled
     * entry so that phone-side cleanup follows its BLE cleanup; Lab keeps its existing path.
     */
    suspend fun finish(): List<String> {
        if (!established && !(deferTeardown && started.get())) return emptyList()
        if (!finished.compareAndSet(false, true)) return emptyList()
        established = false
        return withContext(NonCancellable) { teardown.run() }.steps
    }

    /** A flow is created for one confirmed action, which uses its single run. */
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)

    private suspend fun failureTeardown(): List<String> =
        if (deferTeardown) emptyList() else withContext(NonCancellable) { teardown.run() }.steps

    /** Every step this flow took, in order, for the session record. */
    @Volatile
    var trail: List<String> = emptyList()
        private set

    /**
     * Runs the whole upstream sequence once.
     *
     * Failure is a `Result.failure` whose message is the visible reason; nothing
     * here falls back to a default network, a guessed address, or a second mode
     * write.
     */
    suspend fun enterTransferMode(): Result<TransferSession> {
        if (!started.compareAndSet(false, true)) {
            // Not fail(): tearing down here would disturb the run that owns this flow.
            return Result.failure(
                IllegalStateException("This transfer flow has already run; one owner action, one transfer"),
            )
        }
        val steps = mutableListOf<String>()
        permissionCheck()?.let { missing ->
            return fail(steps, missing)
        }

        // The replay-zero address stream must have a subscriber before the entry write.
        val notifies = observeTransferNotifies()
        try {
            join.startDiscovery()?.let { refusal -> return fail(steps, refusal.reason) }
            steps += "peer discovery started before the BLE command"

            if (!record("intent: send transfer entry 02 01 04 01")) {
                return fail(steps, "The entry intent could not be recorded, so the entry was not sent")
            }
            val outcome = entry.enter()
            steps += outcome.summary
            record("entry result: ${outcome.summary}")
            if (!outcome.entered) {
                return fail(steps, outcome.summary)
            }

            // The observed heartbeat followed acceptance. Wait for the send result before joining.
            if (!record("intent: send heartbeat 45 04 01")) {
                return fail(steps, "The heartbeat intent could not be recorded, so the heartbeat was not sent")
            }
            val beat = heartbeat.beat()
            steps += "heartbeat 45 04 01: $beat"
            record("heartbeat result: $beat")
            if (beat !is SendResult.Sent) {
                return fail(steps, "The heartbeat was not sent ($beat)")
            }

            when (val joined = join.joinGlasses(identity())) {
                is P2pJoinOutcome.Refused -> return fail(steps, joined.reason)
                is P2pJoinOutcome.Joined -> {
                    rendezvous.p2pConnected(joined.groupOwnerAddress, joined.isGroupOwner)
                    val role = if (joined.isGroupOwner) "as group owner" else "as a client"
                    steps += "joined the glasses in a Wi-Fi Direct group $role on ${joined.interfaceName}"
                }
            }

            val ready = when (val state = awaitRendezvous()) {
                is RendezvousState.Ready -> state
                is RendezvousState.Refused -> return fail(steps, state.reason)
                is RendezvousState.Waiting -> return fail(
                    steps,
                    "Transfer rendezvous timed out after $rendezvousTimeoutMs ms still waiting " +
                        "for ${state.missing.joinToString()}",
                )
            }
            steps += "rendezvous agreed on ${ready.peer.hostAddress} via ${ready.source}"

            val address = ready.peer.hostAddress
                ?: return fail(steps, "The agreed peer address has no textual form")
            val bound = acquireBinding(address)
            val failure = bound.exceptionOrNull()
                ?: run {
                    trail = steps + "interface binding acquired"
                    established = true
                    return bound
                }
            // A binding refusal ends the transfer. Use the configured cleanup
            // order, which defers phone teardown for the guarded import.
            val teardownSteps = failureTeardown()
            trail = steps + "interface binding refused: ${failure.message}" + teardownSteps
            return bound
        } catch (cancellation: CancellationException) {
            // NonCancellable: the teardown must run even though the caller that
            // started the flow is already gone.
            val teardownSteps = failureTeardown()
            trail = steps + "cancelled" + teardownSteps
            throw cancellation
        } catch (failure: Exception) {
            return fail(steps, failure.message ?: failure.javaClass.simpleName)
        } finally {
            notifies.cancel()
        }
    }

    /** Waits for both inputs within the local address budget. */
    private suspend fun awaitRendezvous(): RendezvousState {
        var waited = 0L
        while (true) {
            when (val state = rendezvous.state()) {
                is RendezvousState.Waiting ->
                    if (waited >= rendezvousTimeoutMs) return state
                else -> return state
            }
            val step = minOf(pollIntervalMs, rendezvousTimeoutMs - waited)
            pause(step)
            waited += step
        }
    }

    /** Forwards recognized address reports from the general decoder's unknown-event stream. */
    private suspend fun observeTransferNotifies(): Job {
        // Await subscription before sending entry. A queued dispatcher may
        // start the collector later, and the event flow replays no reports.
        val subscribed = CompletableDeferred<Unit>()
        val job = scope.launch {
            session.events
                .onSubscription { subscribed.complete(Unit) }
                .collect { event -> onTransferEvent(event) }
        }
        job.invokeOnCompletion { cause ->
            if (!subscribed.isCompleted) {
                subscribed.completeExceptionally(
                    cause ?: IllegalStateException("The transfer notify listener ended before subscribing"),
                )
            }
        }
        try { subscribed.await() } catch (failure: Throwable) { job.cancel(); throw failure }
        return job
    }

    private fun onTransferEvent(event: Cy01DomainEvent) {
        val unknown = event as? Cy01DomainEvent.Unknown ?: return
        if (unknown.command != Cy01TransferNotifyCandidate.COMMAND) return
        val notify = Cy01TransferNotifyCandidate
            .match(Cy01Frame(unknown.command, unknown.rawPayload))
            .orElse(null) ?: return
        rendezvous.bleAddressReported(notify.ipv4())
    }

    private suspend fun fail(steps: MutableList<String>, reason: String): Result<TransferSession> {
        val teardownSteps = failureTeardown()
        trail = steps + reason + teardownSteps
        return Result.failure(IllegalStateException(reason))
    }

    companion object {
        // Project policy. Bound the time waiting for the BLE report after association.
        private const val ADDRESS_RENDEZVOUS_TIMEOUT_MS = 12_000L
        private const val POLL_INTERVAL_MS = 250L

        /**
         * Wires the production flow against the real framework.
         *
         * A factory rather than a secondary constructor because the P2P join has to be
         * **the same instance** the teardown later cancels. Constructor delegation cannot
         * share a local, and a teardown holding its own second join would cancel nothing.
         */
        fun create(
            context: Context,
            session: Cy01Session,
            scope: CoroutineScope,
            /** The session's transfer capability, from [Cy01Session.openTransfer] for the owner's action. */
            capability: Cy01TransferCapability,
            bleMacAddress: suspend () -> String?,
            acquireBinding: suspend (String) -> Result<TransferSession>,
            releaseBinding: () -> Unit = {},
            /** Durable per-write record; see the constructor parameter. */
            record: suspend (String) -> Boolean = { true },
            deferTeardown: Boolean = false,
        ): WifiTransferModeFlow {
            val appContext = context.applicationContext
            val join = P2pClientJoin(AndroidP2pJoinOps(appContext))
            return WifiTransferModeFlow(
                session = session,
                scope = scope,
                identity = { GlassesIdentity(bleMacAddress()) },
                join = join,
                heartbeat = TransferModeHeartbeat(session, capability),
                entry = TransferModeEntry(session, capability),
                teardown = TransferTeardown(join, releaseBinding, reportCancelFailures = deferTeardown),
                acquireBinding = acquireBinding,
                permissionCheck = { missingP2pPermission(appContext) },
                record = record,
                deferTeardown = deferTeardown,
            )
        }
    }
}
