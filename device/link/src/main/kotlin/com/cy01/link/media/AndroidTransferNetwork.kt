package com.cy01.link.media

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.security.NetworkSecurityPolicy
import com.cy01.link.TransferSession
import com.cy01.link.net.BoundHttpConnection
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One IPv4 address configured on an interface, with its prefix length.
 *
 * Public only because it appears in [AndroidTransferNetwork]'s injection seam,
 * which tests in other modules and the P2P diagnostic both supply.
 */
data class InterfaceIpv4(val address: Inet4Address, val prefixLength: Int) {
    override fun toString(): String = "${address.hostAddress}/$prefixLength"
}

/** What Wi-Fi Direct says about the group owner, for the cross-check in [AndroidTransferNetwork]. */
internal data class GroupOwner(val address: Inet4Address?, val isThisDevice: Boolean)

/** Which source supplied the glasses' address, recorded so a refusal can name it. */
internal enum class PeerSource { BLE_REPORT, GROUP_OWNER, OWNER_PROVIDED }

internal sealed interface PeerResolution {
    data class Resolved(val peer: Inet4Address, val source: PeerSource) : PeerResolution
    data class Unusable(val reason: String) : PeerResolution
}

/**
 * The real interface read. Injected into [AndroidTransferNetwork] and
 * [P2pGroupDiagnostic] so that every decision made from it stays testable on a
 * bare JVM, and so the two read the interface the same way.
 *
 * A missing interface and an interface with no IPv4 address are both an empty
 * list here; the callers turn that into their own visible refusal.
 */
fun readInterfaceIpv4(interfaceName: String): List<InterfaceIpv4> =
    NetworkInterface.getByName(interfaceName)
        ?.interfaceAddresses
        .orEmpty()
        .mapNotNull { entry ->
            (entry.address as? Inet4Address)?.let {
                InterfaceIpv4(it, entry.networkPrefixLength.toInt())
            }
        }

/**
 * Binds one already-established Wi-Fi Direct group's **interface** for media
 * transfer. This deliberately does not discover, create, or negotiate a P2P
 * group and does not alter the process default network.
 *
 * Live checks on one phone found no Android [Network] for the group interface
 * with or without a joined client. Android has a `NetworkCapabilities` transport
 * for Wi-Fi Aware and none for Wi-Fi Direct. This adapter binds the socket
 * directly, using the group's configured prefix to check the peer. It binds the
 * source address and sets the kernel interface index before connecting.
 * Failures stop the request before it can use the phone's default network.
 *
 * [freshBlePeerIpv4] supplies the current BLE-reported peer in the guarded import. The
 * binding checks the peer against the acquired interface and the current group.
 */
class AndroidTransferNetwork(
    context: Context,
    private val freshBlePeerIpv4: (suspend () -> String?)? = null,
    private val ownerProvidedPeerIpv4: (suspend () -> String?)? = null,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val p2pOverride: WifiP2pManager? = null,
    /**
     * Reads the IPv4 addresses configured on one interface. Injected so the
     * binding decision is testable on a bare JVM; the default reads the real
     * [NetworkInterface].
     */
    private val interfaceAddresses: (String) -> List<InterfaceIpv4> = ::readInterfaceIpv4,
) {
    private val appContext = context.applicationContext
    private val bindings = ConcurrentHashMap<String, Binding>()
    private var channel: WifiP2pManager.Channel? = null

    private data class Binding(
        val interfaceName: String,
        val interfaceIndex: Int,
        val local: InterfaceIpv4,
        val peer: Inet4Address,
        val port: Int,
    )

    private val p2p: WifiP2pManager
        get() = p2pOverride
            ?: appContext.getSystemService(WifiP2pManager::class.java)
            ?: error("Wi-Fi Direct is unavailable on this device")

    suspend fun acquire(): Result<TransferSession> = withContext(Dispatchers.Main.immediate) {
        try {
            checkPermissions()
            val activeChannel = channel ?: p2p.initialize(appContext, appContext.mainLooper, null)
                .also { channel = it }
            val info = awaitConnectionInfo(activeChannel)
            check(info.groupFormed) { "Wi-Fi Direct group is not formed" }
            val group = awaitGroupInfo(activeChannel)
            // WifiP2pGroup.getInterface() is the public Android accessor (the
            // Kotlin property name would collide with the `interface` keyword).
            val interfaceName = group.getInterface()?.takeIf { it.isNotBlank() }
                ?: error("Wi-Fi Direct group has no interface name")
            val peer = when (
                val resolved = resolvePeerAddress(
                    reported = freshBlePeerIpv4?.invoke(),
                    groupOwnerAddress = (info.groupOwnerAddress as? Inet4Address)
                        ?.takeUnless { info.isGroupOwner },
                    ownerProvided = ownerProvidedPeerIpv4?.invoke(),
                )
            ) {
                is PeerResolution.Resolved -> resolved.peer
                is PeerResolution.Unusable -> error(resolved.reason)
            }
            val local = when (
                val resolution = resolveInterfaceBinding(
                    interfaceName = interfaceName,
                    addresses = localAddressesOf(interfaceName),
                    peer = peer,
                    groupOwner = GroupOwner(
                        address = info.groupOwnerAddress as? Inet4Address,
                        isThisDevice = info.isGroupOwner,
                    ),
                )
            ) {
                is InterfaceResolution.Bound -> resolution.local
                is InterfaceResolution.Unusable -> error(resolution.reason)
            }
            val token = UUID.randomUUID().toString()
            bindings[token] = Binding(interfaceName, interfaceIndex(interfaceName), local, peer, DEFAULT_HTTP_PORT)
            Result.success(
                TransferSession(
                    glassesIpv4 = requireNotNull(peer.hostAddress),
                    port = DEFAULT_HTTP_PORT,
                    bindingId = token,
                ),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            Result.failure(
                if (error is SecurityException) error
                else IllegalStateException(
                    error.message ?: "Unable to acquire the Wi-Fi Direct interface", error,
                ),
            )
        }
    }

    /** Opens one request, bound to the session's P2P interface address only. */
    fun openConnection(session: TransferSession, url: URL): HttpURLConnection {
        check(url.protocol.equals("http", ignoreCase = true)) {
            "Only HTTP media transfers are allowed"
        }
        check(url.host == session.glassesIpv4) { "URL host is not the acquired glasses peer" }
        check((if (url.port == -1) url.defaultPort else url.port) == session.port) {
            "URL port is not the acquired transfer port"
        }
        val token = session.bindingId?.takeIf { it.isNotBlank() }
            ?: error("Transfer session is not bound to a P2P interface")
        val binding = bindings[token] ?: error("Transfer session has been released or is unknown")
        check(session.glassesIpv4 == binding.peer.hostAddress && session.port == binding.port) {
            "Transfer endpoint differs from the acquired peer"
        }
        // A live transfer observed the glasses getting a client address inside the
        // phone's group. Use the acquired peer and recheck the interface and prefix
        // before binding the raw socket. NetworkSecurityPolicy does not constrain
        // this socket, so the kernel interface bind is required.
        // Re-resolved rather than trusted: the group can be torn down, or the
        // interface readdressed, between acquiring the session and this
        // request. Same function as acquire(), so the two cannot drift; the
        // acquired address is passed as `expected`, so a changed interface is a
        // refusal rather than a silent rebind.
        val resolution = resolveInterfaceBinding(
            interfaceName = binding.interfaceName,
            addresses = localAddressesOf(binding.interfaceName),
            peer = binding.peer,
            expected = binding.local,
        )
        val local = when (resolution) {
            is InterfaceResolution.Bound -> resolution.local
            is InterfaceResolution.Unusable ->
                error("Acquired Wi-Fi Direct interface is no longer usable: ${resolution.reason}")
        }
        return BoundHttpConnection(url) { endpoint, connectTimeoutMs ->
            check(bindings[token] == binding) { "Transfer session has been released" }
            InterfaceBoundConnector(addressesOf = ::localAddressesOf).connect(
                binding.interfaceName, binding.interfaceIndex, local, endpoint, connectTimeoutMs,
            )
        }
    }

    /**
     * Releases only this adapter's reference. The adapter never created or
     * owns the P2P group, so it intentionally does not call removeGroup().
     */
    fun release(session: TransferSession) {
        session.bindingId?.let { bindings.remove(it) }
    }

    /** Closes the lazily-created channel; the pre-existing P2P group is untouched. */
    fun close() {
        bindings.clear()
        channel?.close()
        channel = null
    }

    private fun checkPermissions() {
        missingP2pPermission(appContext)?.let { failure -> throw IllegalStateException(failure) }
    }

    private fun localAddressesOf(interfaceName: String): List<InterfaceIpv4> =
        runCatching { interfaceAddresses(interfaceName) }.getOrElse { failure ->
            throw IllegalStateException(
                "Unable to read the addresses of Wi-Fi Direct interface $interfaceName: " +
                    (failure.message ?: failure.javaClass.simpleName),
                failure,
            )
        }

    private suspend fun awaitConnectionInfo(activeChannel: WifiP2pManager.Channel): WifiP2pInfo = try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                p2p.requestConnectionInfo(activeChannel) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }
        }
    } catch (e: TimeoutCancellationException) {
        throw IllegalStateException("Timed out waiting for Wi-Fi Direct connection info", e)
    }

    private suspend fun awaitGroupInfo(activeChannel: WifiP2pManager.Channel): WifiP2pGroup = try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                try {
                    p2p.requestGroupInfo(activeChannel) { value ->
                        if (continuation.isActive) {
                            if (value != null) continuation.resume(value)
                            else continuation.resumeWithException(IllegalStateException("No Wi-Fi Direct group is available"))
                        }
                    }
                } catch (failure: SecurityException) {
                    if (continuation.isActive) continuation.resumeWithException(failure)
                }
            }
        }
    } catch (e: TimeoutCancellationException) {
        throw IllegalStateException("Timed out waiting for Wi-Fi Direct group info", e)
    }

    /**
     * Whether the group interface can carry this transfer, and if not, why not.
     * An [Unusable] reason is shown to the owner: every one of these is a
     * visible failure, never a fall back to the default network.
     */
    internal sealed interface InterfaceResolution {
        data class Bound(val local: InterfaceIpv4) : InterfaceResolution
        data class Unusable(val reason: String) : InterfaceResolution
    }

    /**
     * Whether the P2P group is exposed as an Android [Network].
     *
     * Live checks on one phone found no matching `Network`. [P2pGroupDiagnostic]
     * calls this to record the result consistently across phones and Android
     * versions. The import path relies on interface-bound sockets.
     */
    internal sealed interface Resolution {
        data class Usable(val network: Network, val properties: LinkProperties) : Resolution
        data class Unusable(val reason: String) : Resolution
    }

    companion object {
        /**
         * Finds the one Android [Network] that owns a Wi-Fi Direct group
         * interface. See [Resolution]: this is the diagnostic's instrument, and
         * the import path deliberately does not call it.
         */
        internal fun findGroupNetwork(
            connectivity: ConnectivityManager,
            interfaceName: String,
        ): Resolution {
            val onInterface = connectivity.allNetworks.filter { network ->
                connectivity.getLinkProperties(network)?.interfaceName == interfaceName
            }
            if (onInterface.isEmpty()) {
                return Resolution.Unusable(
                    "No Android Network matches Wi-Fi Direct interface $interfaceName")
            }
            val wifi = onInterface.filter { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            if (wifi.isEmpty()) {
                return Resolution.Unusable(
                    "Network on Wi-Fi Direct interface $interfaceName is not a Wi-Fi transport")
            }
            // Ambiguity is a refusal, not a choice: picking one of two would be
            // guessing which carries the group.
            val network = wifi.singleOrNull()
                ?: return Resolution.Unusable(
                    "${wifi.size} Networks share Wi-Fi Direct interface $interfaceName")
            val properties = connectivity.getLinkProperties(network)
                ?: return Resolution.Unusable("Matched Wi-Fi Direct Network has no LinkProperties")
            return Resolution.Usable(network, properties)
        }

        /**
         * Decides whether a transfer to [peer] may be bound to [interfaceName],
         * and returns the local address to bind it to.
         *
         * One function serves both callers so they cannot drift:
         *
         * - [acquire] passes [groupOwner], so the framework's own view of the
         *   group is cross-checked against the address the interface actually
         *   carries. Two independent sources disagreeing is a refusal.
         * - [openConnection] passes [expected], so an interface that has been
         *   readdressed since the session was acquired is a refusal rather than
         *   a silent rebind to whatever is there now.
         */
        internal fun resolveInterfaceBinding(
            interfaceName: String,
            addresses: List<InterfaceIpv4>,
            peer: Inet4Address,
            groupOwner: GroupOwner? = null,
            expected: InterfaceIpv4? = null,
        ): InterfaceResolution {
            if (addresses.isEmpty()) {
                return InterfaceResolution.Unusable(
                    "Wi-Fi Direct interface $interfaceName has no IPv4 address")
            }
            val local = addresses.singleOrNull()
                ?: return InterfaceResolution.Unusable(
                    "${addresses.size} IPv4 addresses are configured on Wi-Fi Direct interface " +
                        "$interfaceName; refusing to guess which one carries the group")
            // A /31 or /32 has no room for a distinct peer, and /0 would make
            // "inside the prefix" mean nothing at all.
            if (local.prefixLength !in 1..30) {
                return InterfaceResolution.Unusable(
                    "Wi-Fi Direct interface $interfaceName has prefix /${local.prefixLength}, " +
                        "which cannot hold a separate peer address")
            }
            if (expected != null && expected != local) {
                return InterfaceResolution.Unusable(
                    "Wi-Fi Direct interface $interfaceName is now $local, not the acquired $expected")
            }
            groupOwner?.let { owner ->
                val ownerFailure = crossCheckGroupOwner(interfaceName, local, owner)
                if (ownerFailure != null) return InterfaceResolution.Unusable(ownerFailure)
            }
            if (peer == local.address) {
                return InterfaceResolution.Unusable(
                    "Peer IPv4 ${peer.hostAddress} is this phone's own address on $interfaceName")
            }
            if (!inPrefix(local, peer)) {
                return InterfaceResolution.Unusable(
                    "Peer IPv4 ${peer.hostAddress} is outside the Wi-Fi Direct interface " +
                        "prefix $local, so it is not a peer on $interfaceName")
            }
            if (isNetworkOrBroadcast(local, peer)) {
                return InterfaceResolution.Unusable(
                    "Peer IPv4 ${peer.hostAddress} is the network or broadcast address of $local")
            }
            return InterfaceResolution.Bound(local)
        }

        /**
         * The framework's group-owner address must agree with what the
         * interface carries. When this phone is the owner they are the same
         * address; when it is a client, the owner must be a different host
         * inside the same prefix.
         */
        private fun crossCheckGroupOwner(
            interfaceName: String,
            local: InterfaceIpv4,
            owner: GroupOwner,
        ): String? {
            val ownerAddress = owner.address
            if (owner.isThisDevice) {
                // A null address here is the framework declining to report one,
                // not a contradiction: the interface address stands on its own.
                if (ownerAddress != null && ownerAddress != local.address) {
                    return "Wi-Fi Direct reports this phone as group owner at " +
                        "${ownerAddress.hostAddress}, but $interfaceName carries $local"
                }
                return null
            }
            if (ownerAddress == null) {
                return "Wi-Fi Direct reports no group-owner address for $interfaceName " +
                    "while this phone is a client"
            }
            if (ownerAddress == local.address || !inPrefix(local, ownerAddress)) {
                return "Wi-Fi Direct group owner ${ownerAddress.hostAddress} is not a separate " +
                    "host inside $interfaceName's prefix $local"
            }
            return null
        }

        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val DEFAULT_HTTP_PORT = 80

        /**
         * Uses the current BLE report in the guarded flow. When this phone owns the group, its
         * framework owner address names the phone and the caller excludes it. In the client
         * role, disagreement with the framework owner blocks binding. Manual input is a local
         * fallback for callers outside the guarded import.
         */
        internal fun resolvePeerAddress(
            reported: String?,
            groupOwnerAddress: Inet4Address?,
            ownerProvided: String?,
        ): PeerResolution {
            val fromBle = reported?.takeIf { it.isNotBlank() }?.let {
                runCatching { parsePeerIpv4(it) }.getOrElse { failure ->
                    return PeerResolution.Unusable(
                        "BLE-reported peer address is unusable: ${failure.message}")
                }
            }
            if (fromBle != null && groupOwnerAddress != null && fromBle != groupOwnerAddress) {
                return PeerResolution.Unusable(
                    "BLE reports the glasses at ${fromBle.hostAddress} but Wi-Fi Direct reports the " +
                        "group owner at ${groupOwnerAddress.hostAddress}; refusing to guess which " +
                        "describes this session",
                )
            }
            fromBle?.let { return PeerResolution.Resolved(it, PeerSource.BLE_REPORT) }
            groupOwnerAddress?.let { return PeerResolution.Resolved(it, PeerSource.GROUP_OWNER) }

            val manual = ownerProvided?.takeIf { it.isNotBlank() }
                ?: return PeerResolution.Unusable(
                    "No BLE-reported address, no Wi-Fi Direct group-owner address, and no " +
                        "owner-provided address for the glasses")
            val parsed = runCatching { parsePeerIpv4(manual) }.getOrElse { failure ->
                return PeerResolution.Unusable(
                    "Owner-provided peer address is unusable: ${failure.message}")
            }
            return PeerResolution.Resolved(parsed, PeerSource.OWNER_PROVIDED)
        }

        internal fun parsePeerIpv4(value: String): Inet4Address {
            val address = BoundHttpConnection.requireIpv4Literal(value)
            require(isPrivate(address) &&
                !address.isAnyLocalAddress && !address.isLoopbackAddress &&
                !address.isMulticastAddress && !address.isLinkLocalAddress) {
                "Peer address is not a valid glasses endpoint"
            }
            return address
        }

        private fun isPrivate(address: Inet4Address): Boolean {
            val b = address.address.map { it.toInt() and 0xff }
            return b[0] == 10 || (b[0] == 172 && b[1] in 16..31) ||
                (b[0] == 192 && b[1] == 168)
        }

        private fun asInt(address: Inet4Address): Int = ByteBuffer.wrap(address.address).int

        private fun maskOf(prefixLength: Int): Int =
            if (prefixLength == 0) 0 else -1 shl (32 - prefixLength)

        internal fun inPrefix(local: InterfaceIpv4, address: Inet4Address): Boolean {
            val mask = maskOf(local.prefixLength)
            return (asInt(address) and mask) == (asInt(local.address) and mask)
        }

        internal fun isNetworkOrBroadcast(local: InterfaceIpv4, address: Inet4Address): Boolean {
            val mask = maskOf(local.prefixLength)
            val subnet = asInt(local.address) and mask
            val broadcast = subnet or mask.inv()
            val value = asInt(address)
            return value == subnet || value == broadcast
        }
    }
}
