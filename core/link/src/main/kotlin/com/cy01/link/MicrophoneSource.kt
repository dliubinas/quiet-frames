package com.cy01.link

import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow

enum class MicQuality { NARROWBAND_SCO, WIDEBAND_OPUS, FIXTURE }

/**
 * A microphone, normalised to 16 kHz mono PCM regardless of transport.
 *
 * There are two real implementations and they differ in a way that matters more
 * than audio quality:
 *
 *  - The SCO route is an Android microphone. It needs RECORD_AUDIO, forces the
 *    microphone foreground-service type, raises the system privacy indicator,
 *    and (because that type is while-in-use on Android 15+) cannot reliably be
 *    started from a background callback.
 *  - The BLE 0x59 Opus route is *not* an Android microphone. Frames arrive as
 *    GATT notifications: no AudioRecord, no RECORD_AUDIO, no foreground type,
 *    and no system indicator. It can therefore run where SCO cannot.
 *
 * That asymmetry makes the Opus decoder a background-capability decision, not
 * just a fidelity one. It also creates an obligation: because the platform will
 * not show an indicator for BLE audio, the app must show its own.
 */
interface MicrophoneSource {
    fun open(): Flow<PcmChunk>

    val quality: MicQuality

    /** True for the SCO route, false for the BLE Opus route. */
    val requiresForegroundMicType: Boolean
}
