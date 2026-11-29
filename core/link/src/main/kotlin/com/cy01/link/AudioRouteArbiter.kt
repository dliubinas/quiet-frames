package com.cy01.link

import kotlinx.coroutines.flow.StateFlow

enum class AudioMode { IDLE, MEDIA_A2DP, COMMUNICATION_SCO }

/**
 * Single owner of the A2DP/SCO conflict.
 *
 * Opening SCO forces the Bluetooth Classic link into HFP, so high-fidelity
 * playback and microphone capture are mutually exclusive on this hardware.
 * Routing every claim through one lease-holder stops the voice and media
 * features fighting over it, and gives exactly one place to implement
 * duck-the-music-capture-restore.
 */
interface AudioRouteArbiter {
    val mode: StateFlow<AudioMode>

    suspend fun <T> withCommunication(reason: String, block: suspend () -> T): T
}
