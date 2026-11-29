package com.cy01.link

import java.net.URI
import kotlinx.coroutines.flow.Flow

data class TransferSession(val glassesIpv4: String, val port: Int = 80, val bindingId: String? = null)

data class RemoteMediaItem(val filename: String, val sizeBytes: Long?)

/**
 * Full-resolution media import over Wi-Fi Direct plus the local HTTP server on
 * the glasses. Entirely unverified on this unit: every method here is a
 * hypothesis until a device session says otherwise.
 *
 * Two implementation constraints worth settling before the first request is
 * made. Cleartext must be scoped to the P2P subnet in the network security
 * config rather than enabled globally, because it cannot be clawed back later.
 * And the transfer must bind per-request through a dedicated client socket
 * factory: calling bindProcessToNetwork instead would break concurrent cloud
 * calls and is unpleasant to diagnose.
 */
interface MediaSyncService {
    suspend fun enterTransferMode(): Result<TransferSession>

    fun listRemote(session: TransferSession): Flow<RemoteMediaItem>

    suspend fun fetch(session: TransferSession, item: RemoteMediaItem): Result<URI>

    fun releaseTransfer(session: TransferSession) = Unit
}
