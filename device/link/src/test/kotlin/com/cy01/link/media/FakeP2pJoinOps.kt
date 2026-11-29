package com.cy01.link.media

/** Records fake platform callbacks and calls for Wi-Fi Direct tests. */
internal class FakeP2pJoinOps(
    private var connection: P2pConnectionSnapshot = P2pConnectionSnapshot(
        groupFormed = false,
        groupOwnerAddress = null,
    ),
    private val group: P2pGroupSnapshot? = P2pGroupSnapshot(
        interfaceName = "p2p0",
        isGroupOwner = false,
        networkName = "DIRECT-cy",
        clientCount = 1,
    ),
    /** When set, records each framework call as `p2p:<call>` so tests can check ordering. */
    private val timeline: MutableList<String>? = null,
) : P2pJoinOps {

    /** Every framework call this join made, in order. */
    val calls = mutableListOf<String>()

    private fun record(call: String) {
        calls += call
        timeline?.add("p2p:$call")
    }

    /** Peers returned by the next [peers] call. A test may change it mid-run. */
    var visiblePeers: List<P2pPeer> = emptyList()

    /** Device addresses passed to [connect]. */
    val connectedTo = mutableListOf<String>()

    var discoveryFailure: Exception? = null
    var cancelFailure: Exception? = null
    var connectFailures = 0

    /** Flips [connection] to a formed group once [connect] has been called. */
    var formGroupOnConnect: P2pConnectionSnapshot? = P2pConnectionSnapshot(
        groupFormed = true,
        groupOwnerAddress = "192.168.49.1",
        isGroupOwner = false,
    )

    override fun initialize(): P2pChannel {
        record("initialize")
        return P2pChannel(null)
    }

    override suspend fun startPeerDiscovery(channel: P2pChannel) {
        record("startPeerDiscovery")
        discoveryFailure?.let { throw it }
    }

    override suspend fun stopPeerDiscovery(channel: P2pChannel) {
        record("stopPeerDiscovery")
    }

    override suspend fun peers(channel: P2pChannel): List<P2pPeer> {
        record("peers")
        return visiblePeers
    }

    override suspend fun connect(channel: P2pChannel, deviceAddress: String) {
        record("connect")
        connectedTo += deviceAddress
        if (connectFailures > 0) {
            connectFailures--
            throw IllegalStateException("Wi-Fi Direct request failed (reason 0)")
        }
        formGroupOnConnect?.let { connection = it }
    }

    override suspend fun cancelConnect(channel: P2pChannel) {
        record("cancelConnect")
        cancelFailure?.let { throw it }
    }

    override suspend fun connectionInfo(channel: P2pChannel): P2pConnectionSnapshot {
        record("connectionInfo")
        return connection
    }

    override suspend fun groupInfo(channel: P2pChannel): P2pGroupSnapshot? {
        record("groupInfo")
        return group
    }

    override fun closeChannel(channel: P2pChannel) {
        record("closeChannel")
    }
}
