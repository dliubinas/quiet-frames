package com.cy01.link.media

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * User-triggered, phone-only Wi-Fi Direct group check.
 *
 * > When a Wi-Fi Direct group is formed, does Android expose it as a `Network`
 * > that [AndroidTransferNetwork] can bind a request to?
 *
 * Safety boundaries, all stronger than the import path's:
 *
 * - It **refuses to run when any group already exists** that this check did not
 *   create. It may only remove what it made itself.
 * - It removes its own group in a `finally`, so timeout, early release and
 *   caller cancellation all still clean up.
 * - It is deliberately separate from [AndroidTransferNetwork], which keeps its
 *   documented property of never creating, discovering or removing a group.
 * - It sends no BLE or protocol traffic; the glasses may stay out of range.
 */
interface P2pNetworkCheck {
    /**
     * Forms one group, records what Android exposes, holds it for the bounded
     * [P2pDiagnosticPhase.HOLDING_FOR_ADB] dwell, then removes it. Returns a
     * report for every expected outcome; only cancellation throws.
     */
    suspend fun run(onProgress: (P2pDiagnosticProgress) -> Unit = {}): P2pDiagnosticReport

    /** Ends the ADB dwell early; the group is still removed afterwards. */
    fun releaseDwell()
}

/** Where a run currently is, for visible progress while the group check runs. */
enum class P2pDiagnosticPhase {
    CHECKING_PERMISSIONS,
    CHECKING_EXISTING_GROUP,
    CREATING_GROUP,
    WAITING_FOR_GROUP,
    RESOLVING_NETWORK,
    HOLDING_FOR_ADB,
    REMOVING_GROUP,
}

data class P2pDiagnosticProgress(
    val phase: P2pDiagnosticPhase,
    /** Milliseconds left in the bounded ADB dwell when [phase] is HOLDING_FOR_ADB. */
    val remainingMs: Long? = null,
)

/**
 * Records whether the group and a matching `Network` appeared, or why the
 * check could not run.
 */
enum class P2pDiagnosticOutcome {
    /** A: exactly one Wi-Fi `Network` carries the group interface. */
    NETWORK_AVAILABLE,

    /** B: a group formed without a matching Android `Network`. */
    GROUP_FORMED_NO_NETWORK,

    /** C: no group formed — `createGroup` failed, or none was observed in time. */
    GROUP_NOT_FORMED,

    /** Refused: a group this check did not create was already present. */
    REFUSED_GROUP_EXISTS,

    /** Refused: the runtime permission was not held, so no P2P call was made. */
    PERMISSION_DENIED,

    /** An unexpected platform failure; [P2pDiagnosticReport.failure] says why. */
    FAILED,
}

/** A snapshot of the formed group, with identifiers suitable for a report. */
data class P2pGroupSnapshot(
    val interfaceName: String?,
    val isGroupOwner: Boolean,
    val networkName: String?,
    val clientCount: Int,
)

internal data class P2pConnectionSnapshot(
    val groupFormed: Boolean,
    val groupOwnerAddress: String?,
    /**
     * `WifiP2pInfo.isGroupOwner`. The diagnostic creates a group it owns.
     * [P2pClientJoin] carries the negotiated role so the transfer can interpret
     * the group owner address as local or remote.
     */
    val isGroupOwner: Boolean = false,
)

/**
 * Everything one run observed. This is the evidence; the screen renders it and
 * the ADB captures recorded during the dwell are the durable copy.
 */
data class P2pDiagnosticReport(
    val outcome: P2pDiagnosticOutcome,
    val existingGroup: P2pGroupSnapshot? = null,
    val group: P2pGroupSnapshot? = null,
    val interfaceName: String? = null,
    val groupOwnerAddress: String? = null,
    /** `Network.toString()` when resolution succeeded. */
    val network: String? = null,
    val networkFailure: String? = null,
    val linkAddresses: List<String> = emptyList(),
    val routes: List<String> = emptyList(),
    /**
     * The IPv4 addresses the group interface actually carries, read through
     * [readInterfaceIpv4] rather than through `ConnectivityManager`.
     *
     * Live checks on one phone found no Android `Network` for the group,
     * including after a client joined. The import path needs a local source
     * address for its interface-bound sockets, so the diagnostic records the
     * addresses directly.
     */
    val interfaceAddresses: List<String> = emptyList(),
    val interfaceAddressFailure: String? = null,
    /**
     * Whether a socket can actually be bound to that address. No packet is
     * sent — the socket is bound and closed — so this stays a read-like check
     * while exercising source-address availability only. It does not measure
     * kernel interface binding or routing behavior.
     */
    val bindProbe: String? = null,
    /** Actual time the group was held for ADB capture. */
    val dwellMs: Long = 0,
    val groupCreated: Boolean = false,
    /** Null when no removal was attempted (refusal or early failure). */
    val groupRemoved: Boolean? = null,
    val removalFailure: String? = null,
    val failure: String? = null,
)

/** The real implementation, bound to the framework. */
class P2pGroupDiagnostic internal constructor(
    context: Context,
    private val ops: P2pOps,
    private val connectivity: ConnectivityManager,
    private val dispatcher: CoroutineDispatcher,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val dwellMs: Long = DEFAULT_DWELL_MS,
    private val interfaceAddresses: (String) -> List<InterfaceIpv4> = ::readInterfaceIpv4,
    private val bindProbe: (Inet4Address) -> String = ::describeBindProbe,
) : P2pNetworkCheck {

    private val appContext = context.applicationContext

    @Volatile
    private var dwellGate: CompletableDeferred<Unit>? = null

    constructor(context: Context) : this(
        context = context,
        ops = AndroidP2pOps(context.applicationContext),
        connectivity = requireNotNull(
            context.applicationContext.getSystemService(ConnectivityManager::class.java),
        ) { "ConnectivityManager is unavailable on this device" },
        dispatcher = Dispatchers.Main.immediate,
    )

    override suspend fun run(onProgress: (P2pDiagnosticProgress) -> Unit): P2pDiagnosticReport =
        withContext(dispatcher) {
            try {
                execute(onProgress)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                P2pDiagnosticReport(
                    outcome = P2pDiagnosticOutcome.FAILED,
                    failure = failure.message ?: failure.javaClass.simpleName,
                )
            }
        }

    override fun releaseDwell() {
        dwellGate?.complete(Unit)
    }

    private suspend fun execute(
        onProgress: (P2pDiagnosticProgress) -> Unit,
    ): P2pDiagnosticReport {
        onProgress(P2pDiagnosticProgress(P2pDiagnosticPhase.CHECKING_PERMISSIONS))
        missingP2pPermission(appContext)?.let { failure ->
            return P2pDiagnosticReport(
                outcome = P2pDiagnosticOutcome.PERMISSION_DENIED,
                failure = failure,
            )
        }

        var core = P2pDiagnosticReport(outcome = P2pDiagnosticOutcome.FAILED)
        var created = false
        var channel: P2pChannel? = null
        var removed: Boolean? = null
        var removalFailure: String? = null
        var failureOutcome = P2pDiagnosticOutcome.FAILED
        try {
            onProgress(P2pDiagnosticProgress(P2pDiagnosticPhase.CHECKING_EXISTING_GROUP))
            channel = ops.initialize()

            // Refuse to touch a group this check did not create: a pre-existing
            // group belongs to something else (another app, or a previous
            // session) and is not ours to remove.
            val existingConnection = bounded("checking for an existing group") {
                ops.connectionInfo(channel)
            }
            val existingGroup = if (existingConnection.groupFormed) {
                bounded("reading the existing group") { ops.groupInfo(channel) }
            } else {
                null
            }
            if (existingConnection.groupFormed || existingGroup != null) {
                core = P2pDiagnosticReport(
                    outcome = P2pDiagnosticOutcome.REFUSED_GROUP_EXISTS,
                    existingGroup = existingGroup,
                    failure = "Refused: a Wi-Fi Direct group already exists that this check did not create.",
                )
            } else {
                onProgress(P2pDiagnosticProgress(P2pDiagnosticPhase.CREATING_GROUP))
                // The guide's outcome C is "no group forms at all, record
                // createGroup's reason", so a createGroup failure maps there.
                failureOutcome = P2pDiagnosticOutcome.GROUP_NOT_FORMED
                bounded("creating the group") { ops.createGroup(channel) }
                // The platform says the group now exists; from here on it must
                // be removed, even if the state machine below fails to observe it.
                created = true
                failureOutcome = P2pDiagnosticOutcome.FAILED

                onProgress(P2pDiagnosticProgress(P2pDiagnosticPhase.WAITING_FOR_GROUP))
                val connection = awaitGroupFormed(channel)
                val group = bounded("reading the created group") { ops.groupInfo(channel) }
                if (connection == null) {
                    core = P2pDiagnosticReport(
                        outcome = P2pDiagnosticOutcome.GROUP_NOT_FORMED,
                        group = group,
                        failure = "createGroup succeeded but no group formed within $timeoutMs ms",
                        groupCreated = true,
                    )
                } else {
                    val interfaceName = group?.interfaceName

                    onProgress(P2pDiagnosticProgress(P2pDiagnosticPhase.RESOLVING_NETWORK))
                    val resolution = interfaceName?.let {
                        AndroidTransferNetwork.findGroupNetwork(connectivity, it)
                    }
                    val usable = resolution as? AndroidTransferNetwork.Resolution.Usable
                    val unusable = resolution as? AndroidTransferNetwork.Resolution.Unusable

                    // Read the import socket's potential source addresses while the group is up.
                    // A failure here is recorded, not thrown: the Network
                    // answer above is this run's primary result and must
                    // survive an unreadable interface.
                    val addresses = interfaceName?.let { name ->
                        runCatching { interfaceAddresses(name) }
                    }
                    val addressFailure = when {
                        interfaceName == null -> "The formed group reports no interface name"
                        addresses?.exceptionOrNull() != null -> describeFailure(addresses.exceptionOrNull()!!)
                        addresses?.getOrNull().isNullOrEmpty() -> "Interface $interfaceName has no IPv4 address"
                        addresses.getOrNull()?.size != 1 -> "Interface $interfaceName has multiple IPv4 addresses"
                        else -> null
                    }
                    val bindResult = addresses?.getOrNull()?.singleOrNull()?.let { local ->
                        runCatching { bindProbe(local.address) }
                    }

                    val dwelled = holdForAdb(onProgress)

                    core = P2pDiagnosticReport(
                        outcome = if (usable != null) {
                            P2pDiagnosticOutcome.NETWORK_AVAILABLE
                        } else {
                            P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK
                        },
                        group = group,
                        interfaceName = interfaceName,
                        groupOwnerAddress = connection.groupOwnerAddress,
                        network = usable?.network?.toString(),
                        networkFailure = unusable?.reason
                            ?: "The formed group reports no interface name to resolve",
                        linkAddresses = usable?.properties?.let(::describeLinkAddresses).orEmpty(),
                        routes = usable?.properties?.let(::describeRoutes).orEmpty(),
                        interfaceAddresses = addresses?.getOrNull()
                            .orEmpty().map(InterfaceIpv4::toString),
                        interfaceAddressFailure = addressFailure,
                        bindProbe = bindResult?.fold(
                            onSuccess = { it },
                            onFailure = { "refused — ${describeFailure(it)}" },
                        ) ?: "refused — $addressFailure; source-address bind skipped",
                        dwellMs = dwelled,
                        groupCreated = true,
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            core = core.copy(
                outcome = failureOutcome,
                failure = failure.message ?: failure.javaClass.simpleName,
            )
        } finally {
            val active = channel
            if (active != null && created) {
                onProgress(P2pDiagnosticProgress(P2pDiagnosticPhase.REMOVING_GROUP))
                // NonCancellable: the group must come down even when the caller
                // that started the check is already gone (ViewModel cleared,
                // screen navigated away, process teardown).
                withContext(NonCancellable) {
                    runCatching {
                        withTimeout(REMOVE_TIMEOUT_MS) { ops.removeGroup(active) }
                    }.onSuccess { removed = true }
                        .onFailure {
                            removed = false
                            removalFailure = it.message ?: it.javaClass.simpleName
                        }
                }
            }
            active?.let { ops.closeChannel(it) }
        }
        return core.copy(groupRemoved = removed, removalFailure = removalFailure)
    }

    /**
     * Holds the group up so the operator can take `dumpsys`/`ip` captures while
     * it is alive. Bounded: [dwellMs] maximum, one-second ticks, and an
     * owner-triggered [releaseDwell] that ends it early.
     */
    private suspend fun holdForAdb(onProgress: (P2pDiagnosticProgress) -> Unit): Long {
        var waited = 0L
        val gate = CompletableDeferred<Unit>().also { dwellGate = it }
        try {
            while (waited < dwellMs) {
                onProgress(P2pDiagnosticProgress(
                    phase = P2pDiagnosticPhase.HOLDING_FOR_ADB,
                    remainingMs = dwellMs - waited,
                ))
                val step = minOf(DWELL_TICK_MS, dwellMs - waited)
                if (withTimeoutOrNull(step) { gate.await() } != null) break
                waited += step
            }
        } finally {
            dwellGate = null
        }
        return waited
    }

    /** Null means createGroup succeeded but no group was observed in time. */
    private suspend fun awaitGroupFormed(channel: P2pChannel): P2pConnectionSnapshot? {
        var waited = 0L
        while (true) {
            val info = bounded("waiting for the group") { ops.connectionInfo(channel) }
            if (info.groupFormed) return info
            if (waited >= timeoutMs) return null
            val step = minOf(POLL_INTERVAL_MS, timeoutMs - waited)
            delay(step)
            waited += step
        }
    }

    private suspend fun <T> bounded(what: String, block: suspend () -> T): T = try {
        withTimeout(timeoutMs) { block() }
    } catch (failure: TimeoutCancellationException) {
        throw IllegalStateException("Timed out $what", failure)
    }

    companion object {
        /** Default timeout for Android Wi-Fi Direct operations during this check. */
        const val DEFAULT_TIMEOUT_MS = 15_000L

        /** Time to inspect the temporary Wi-Fi Direct group before cleanup. */
        const val DEFAULT_DWELL_MS = 60_000L

        private const val POLL_INTERVAL_MS = 500L
        private const val DWELL_TICK_MS = 1_000L
        private const val REMOVE_TIMEOUT_MS = 5_000L

        internal fun describeFailure(failure: Throwable): String =
            failure.message ?: failure.javaClass.simpleName

        internal fun describeLinkAddresses(properties: LinkProperties): List<String> =
            properties.linkAddresses.map { link ->
                "${link.address.hostAddress}/${link.prefixLength}"
            }

        internal fun describeRoutes(properties: LinkProperties): List<String> =
            properties.routes.map { route ->
                val destination = route.destination
                val via = route.gateway?.hostAddress ?: "direct"
                "-> ${destination.address.hostAddress}/${destination.prefixLength} " +
                    "via $via dev ${route.getInterface()}"
            }
    }
}

/**
 * Binds a socket to one address and closes it again, describing what happened.
 *
 * Nothing is connected and no byte is sent, so this stays a read-like check.
 * A successful bind confirms that the source address is available. Kernel
 * interface binding and egress isolation require separate tests.
 */
internal fun describeBindProbe(address: Inet4Address): String = Socket().use { socket ->
    socket.bind(InetSocketAddress(address, 0))
    "bound to ${socket.localAddress?.hostAddress}:${socket.localPort}; nothing sent"
}

/**
 * The platform calls this diagnostic needs, behind a seam so the
 * refuse/create/hold/remove state machine is testable on a bare JVM. The real
 * implementation is [AndroidP2pOps]; tests pass a scripted fake.
 */
internal interface P2pOps {
    fun initialize(): P2pChannel

    suspend fun connectionInfo(channel: P2pChannel): P2pConnectionSnapshot

    suspend fun groupInfo(channel: P2pChannel): P2pGroupSnapshot?

    /** Fails with the platform's reason when the group cannot be created. */
    suspend fun createGroup(channel: P2pChannel)

    /** Fails with the platform's reason when the group cannot be removed. */
    suspend fun removeGroup(channel: P2pChannel)

    fun closeChannel(channel: P2pChannel)
}

/**
 * Opaque channel handle. The real implementation wraps `WifiP2pManager.Channel`;
 * tests pass a marker, which is what keeps the state-machine tests free of
 * framework channel construction.
 */
internal class P2pChannel(val framework: WifiP2pManager.Channel?)

/**
 * The real platform calls. The runtime permission is checked once, before any
 * of these run ([P2pGroupDiagnostic.execute] refuses before `initialize`), and
 * ops methods surface a revoked permission as a SecurityException to that
 * caller — so the single check is deliberate rather than missing.
 */
@SuppressLint("MissingPermission")
internal class AndroidP2pOps(context: Context) : P2pOps {
    private val appContext = context.applicationContext

    private val p2p: WifiP2pManager
        get() = appContext.getSystemService(WifiP2pManager::class.java)
            ?: error("Wi-Fi Direct is unavailable on this device")

    override fun initialize(): P2pChannel =
        P2pChannel(p2p.initialize(appContext, appContext.mainLooper, null))

    override suspend fun connectionInfo(channel: P2pChannel): P2pConnectionSnapshot =
        suspendCancellableCoroutine { continuation ->
            p2p.requestConnectionInfo(requireFramework(channel)) { info ->
                if (continuation.isActive) continuation.resume(info.toSnapshot())
            }
        }

    override suspend fun groupInfo(channel: P2pChannel): P2pGroupSnapshot? =
        suspendCancellableCoroutine { continuation ->
            p2p.requestGroupInfo(requireFramework(channel)) { group ->
                if (continuation.isActive) {
                    continuation.resume(group?.toSnapshot())
                }
            }
        }

    override suspend fun createGroup(channel: P2pChannel) =
        awaitAction(channel) { framework, listener -> p2p.createGroup(framework, listener) }

    override suspend fun removeGroup(channel: P2pChannel) =
        awaitAction(channel) { framework, listener -> p2p.removeGroup(framework, listener) }

    override fun closeChannel(channel: P2pChannel) {
        channel.framework?.close()
    }

    private suspend fun awaitAction(
        channel: P2pChannel,
        action: (WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit,
    ) {
        val framework = requireFramework(channel)
        suspendCancellableCoroutine<Unit> { continuation ->
            action(framework, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (continuation.isActive) continuation.resume(Unit)
                }

                override fun onFailure(reason: Int) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException("Wi-Fi Direct request failed (reason $reason)"))
                    }
                }
            })
        }
    }

    private fun requireFramework(channel: P2pChannel): WifiP2pManager.Channel =
        channel.framework ?: error("Wi-Fi Direct channel is not initialized")

    private fun WifiP2pInfo.toSnapshot() = P2pConnectionSnapshot(
        groupFormed = groupFormed,
        groupOwnerAddress = groupOwnerAddress?.hostAddress,
        isGroupOwner = isGroupOwner,
    )

    private fun WifiP2pGroup.toSnapshot() = P2pGroupSnapshot(
        interfaceName = getInterface(),
        isGroupOwner = isGroupOwner,
        networkName = networkName,
        clientCount = clientList?.size ?: 0,
    )
}
