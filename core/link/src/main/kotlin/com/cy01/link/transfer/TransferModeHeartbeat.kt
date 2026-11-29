package com.cy01.link.transfer

import com.cy01.link.Cy01Session
import com.cy01.link.Cy01TransferCapability
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory

/**
 * Sends one awaited heartbeat after accepted entry. The live runs recorded one heartbeat and
 * its echo. A send failure stops the transfer.
 */
class TransferModeHeartbeat(
    private val session: Cy01Session,
    private val capability: Cy01TransferCapability,
) {
    suspend fun beat(): SendResult =
        session.send(Cy01CommandFactory.transferHeartbeatCommand(), capability)
}
