package com.cy01.link.media

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import com.cy01.link.transfer.GlassesPeerMatch
import java.net.Inet4Address
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** BLE identity of the glasses for matching a discovered peer. */
internal data class GlassesIdentity(val bleMacAddress: String?)

/** One discovered Wi-Fi Direct peer, reduced to the two fields the match rule uses. */
internal data class P2pPeer(val deviceName: String?, val deviceAddress: String)

/** What the P2P side of a transfer produced. */
internal sealed interface P2pJoinOutcome {
    /**
     * The phone is in the glasses' group, in whichever role negotiation gave it.
     *
     * @param groupOwnerAddress `WifiP2pInfo.groupOwnerAddress`: the glasses when the phone
     *   is a client, the phone itself when it is the owner
     * @param interfaceName the group interface, for the socket binding downstream
     */
    data class Joined(
        val groupOwnerAddress: Inet4Address?,
        val interfaceName: String?,
        /** `WifiP2pInfo.isGroupOwner`, verbatim; the rendezvous uses it to pick the address source. */
        val isGroupOwner: Boolean,
    ) : P2pJoinOutcome

    /** Visible failure. There is no fallback path from any of these. */
    data class Refused(val reason: String) : P2pJoinOutcome
}

/**
 * Starts peer discovery as an app preflight step before BLE entry. After accepted entry, joins
 * only a uniquely identified peer. Android negotiates the Wi-Fi Direct role. The phone owned
 * the group in the observed passive capture and companion runs.
 */
internal class P2pClientJoin(
    private val ops: P2pJoinOps,
    private val discoveryTimeoutMs: Long = DISCOVERY_TIMEOUT_MS,
    private val actionTimeoutMs: Long = FRAMEWORK_ACTION_TIMEOUT_MS,
    private val associationTimeoutMs: Long = ASSOCIATION_TIMEOUT_MS,
) {
    private var channel: P2pChannel? = null

    @Volatile
    private var discovering = false

    /** Starts discovery before the transfer flow sends its BLE entry request. */
    suspend fun startDiscovery(): P2pJoinOutcome.Refused? {
        val active = channel ?: ops.initialize().also { channel = it }
        return try {
            val started = withTimeoutOrNull(actionTimeoutMs) { ops.startPeerDiscovery(active) }
            if (started == null) {
                P2pJoinOutcome.Refused("Wi-Fi Direct peer discovery did not start within $actionTimeoutMs ms")
            } else {
                discovering = true
                null
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            P2pJoinOutcome.Refused(
                "Wi-Fi Direct peer discovery could not be started: ${describe(failure)}",
            )
        }
    }

    /** Finds a unique peer and requests association after discovery and accepted BLE entry. */
    suspend fun joinGlasses(identity: GlassesIdentity): P2pJoinOutcome {
        val active = channel
        if (active == null || !discovering) {
            return P2pJoinOutcome.Refused("Peer discovery was never started before transfer entry")
        }
        if (GlassesPeerMatch.strippedMac(identity.bleMacAddress) == null) {
            return P2pJoinOutcome.Refused("The glasses' BLE address is unavailable or invalid")
        }

        val peer = withTimeoutOrNull(discoveryTimeoutMs) { awaitGlassesPeer(active, identity) }
            ?: return P2pJoinOutcome.Refused(
                "No unique Wi-Fi Direct peer matching the glasses appeared within $discoveryTimeoutMs ms",
            )

        connectOnce(active, peer)?.let { return it }

        return withTimeoutOrNull(associationTimeoutMs) { awaitAssociation(active) }
            ?: P2pJoinOutcome.Refused("No Wi-Fi Direct group was formed within $associationTimeoutMs ms")
    }

    /** Releases this join's own P2P state. See [TransferTeardown] for the full seam. */
    suspend fun cancelConnect(reportFailures: Boolean = false) {
        val active = channel ?: return
        var failure: Throwable? = null
        runCatching { withTimeout(actionTimeoutMs) { ops.cancelConnect(active) } }.onFailure { failure = it }
        if (discovering) {
            runCatching { withTimeout(actionTimeoutMs) { ops.stopPeerDiscovery(active) } }.onFailure { failure = failure ?: it }
            discovering = false
        }
        if (reportFailures) failure?.let { throw it }
    }

    /** Closes the channel this join opened. The pre-existing P2P subsystem is untouched. */
    fun close() {
        channel?.let { ops.closeChannel(it) }
        channel = null
        discovering = false
    }

    private suspend fun awaitGlassesPeer(
        active: P2pChannel,
        identity: GlassesIdentity,
    ): P2pPeer {
        while (true) {
            val peers = frameworkSnapshot { ops.peers(active) }.orEmpty()
            val matched = peers.filter {
                GlassesPeerMatch.matches(it.deviceName, identity.bleMacAddress)
            }
            // Ambiguity is a refusal everywhere else in this adapter, and it is
            // one here: two peers answering to the same identity means the rule
            // did not identify anything.
            matched.singleOrNull()?.let { return it }
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun connectOnce(active: P2pChannel, peer: P2pPeer): P2pJoinOutcome.Refused? =
        try {
            val accepted = withTimeoutOrNull(actionTimeoutMs) { ops.connect(active, peer.deviceAddress) }
            if (accepted == null) {
                P2pJoinOutcome.Refused("Wi-Fi Direct connect did not respond within $actionTimeoutMs ms")
            } else {
                null
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            P2pJoinOutcome.Refused("Wi-Fi Direct connect failed: ${describe(failure)}")
        }

    private suspend fun awaitAssociation(active: P2pChannel): P2pJoinOutcome.Joined {
        while (true) {
            val info = frameworkSnapshot { ops.connectionInfo(active) }
            if (info != null && info.groupFormed) {
                val interfaceName = frameworkSnapshot { ops.groupInfo(active)?.interfaceName }
                return P2pJoinOutcome.Joined(
                    groupOwnerAddress = info.groupOwnerAddress
                        ?.let { runCatching { AndroidTransferNetwork.parsePeerIpv4(it) }.getOrNull() },
                    interfaceName = interfaceName,
                    isGroupOwner = info.isGroupOwner,
                )
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun <T> frameworkSnapshot(request: suspend () -> T): T? =
        try {
            request()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    private companion object {
        // Project policy. Bound framework callbacks and association separately, with one connect request.
        const val FRAMEWORK_ACTION_TIMEOUT_MS = 6_000L
        const val DISCOVERY_TIMEOUT_MS = 12_000L
        const val ASSOCIATION_TIMEOUT_MS = 25_000L
        const val POLL_INTERVAL_MS = 500L

        fun describe(failure: Throwable): String =
            failure.message ?: failure.javaClass.simpleName
    }
}

/**
 * The platform calls the client join needs, behind a seam so the whole
 * discover/match/connect/associate state machine is testable on a bare JVM.
 *
 * Deliberately the same shape as [P2pOps], which the group diagnostic uses: a
 * scripted fake is how both are tested, because a shadow `WifiP2pManager` would
 * only echo what the test set up, and the questions worth asking here are about
 * ordering and refusal, not about the framework.
 */
internal interface P2pJoinOps {
    fun initialize(): P2pChannel

    suspend fun startPeerDiscovery(channel: P2pChannel)

    suspend fun stopPeerDiscovery(channel: P2pChannel)

    suspend fun peers(channel: P2pChannel): List<P2pPeer>

    /** Requests an Android Wi-Fi Direct association with the selected peer. */
    suspend fun connect(channel: P2pChannel, deviceAddress: String)

    suspend fun cancelConnect(channel: P2pChannel)

    suspend fun connectionInfo(channel: P2pChannel): P2pConnectionSnapshot

    suspend fun groupInfo(channel: P2pChannel): P2pGroupSnapshot?

    fun closeChannel(channel: P2pChannel)
}

/**
 * The real platform calls.
 *
 * The runtime permission is checked by the flow before any of these run, and a
 * revoked permission surfaces here as a `SecurityException` to that caller — so
 * the single check is deliberate rather than missing, exactly as in
 * [AndroidP2pOps].
 */
@SuppressLint("MissingPermission")
internal class AndroidP2pJoinOps(context: Context) : P2pJoinOps {
    private val appContext = context.applicationContext

    private val p2p: WifiP2pManager
        get() = appContext.getSystemService(WifiP2pManager::class.java)
            ?: error("Wi-Fi Direct is unavailable on this device")

    override fun initialize(): P2pChannel =
        P2pChannel(p2p.initialize(appContext, appContext.mainLooper, null))

    override suspend fun startPeerDiscovery(channel: P2pChannel) =
        awaitAction(channel) { framework, listener -> p2p.discoverPeers(framework, listener) }

    override suspend fun stopPeerDiscovery(channel: P2pChannel) =
        awaitAction(channel) { framework, listener -> p2p.stopPeerDiscovery(framework, listener) }

    override suspend fun peers(channel: P2pChannel): List<P2pPeer> =
        suspendCancellableCoroutine { continuation ->
            p2p.requestPeers(requireFramework(channel)) { peers ->
                if (continuation.isActive) {
                    continuation.resume(peers.deviceList.orEmpty().map(WifiP2pDevice::toPeer))
                }
            }
        }

    override suspend fun connect(channel: P2pChannel, deviceAddress: String) {
        // Use Android's push-button provisioning and let the framework negotiate the role.
        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            wps.setup = WpsInfo.PBC
        }
        awaitAction(channel) { framework, listener -> p2p.connect(framework, config, listener) }
    }

    override suspend fun cancelConnect(channel: P2pChannel) =
        awaitAction(channel) { framework, listener -> p2p.cancelConnect(framework, listener) }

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
                    continuation.resume(
                        group?.let {
                            P2pGroupSnapshot(
                                interfaceName = it.getInterface(),
                                isGroupOwner = it.isGroupOwner,
                                networkName = it.networkName,
                                clientCount = it.clientList?.size ?: 0,
                            )
                        },
                    )
                }
            }
        }

    override fun closeChannel(channel: P2pChannel) {
        channel.framework?.close()
    }

    private suspend fun awaitAction(
        channel: P2pChannel,
        action: (WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit,
    ) {
        val framework = requireFramework(channel)
        suspendCancellableCoroutine { continuation ->
            action(framework, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (continuation.isActive) continuation.resume(Unit)
                }

                override fun onFailure(reason: Int) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException("Wi-Fi Direct request failed (reason $reason)"),
                        )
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
}

private fun WifiP2pDevice.toPeer() = P2pPeer(deviceName = deviceName, deviceAddress = deviceAddress)
