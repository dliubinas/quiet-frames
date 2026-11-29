package com.cy01.data.settings

import com.cy01.model.Residency

/**
 * Everything the app remembers between launches, other than captured data.
 *
 * Deliberately a flat value type rather than a bag of loose keys: a single
 * snapshot is what screens observe, and it makes the residency-relevant flags
 * visible together rather than scattered.
 */
data class Cy01Settings(
    /**
     * Bluetooth address of the associated glasses, or null before pairing.
     *
     * Stored rather than rediscovered because CompanionDeviceManager association
     * survives restarts, and re-running the system picker on every launch would
     * be user-hostile.
     */
    val associatedDeviceAddress: String? = null,

    /**
     * Whether the owner has turned voice capture on.
     *
     * This is a user-visible switch rather than an implicit mode because Android
     * 15+ treats the microphone foreground-service type as while-in-use: it
     * cannot reliably be started from a background callback, so "press the
     * glasses button while the phone is in a pocket and start recording" is not
     * something the platform will honour. The switch starts the service from the
     * foreground, after which capture is merely gated.
     */
    val voiceModeEnabled: Boolean = false,

    /**
     * Whether derived transcript text may be sent to a cloud provider.
     *
     * Defaults to false, and governs *text only*. Audio is never covered by this
     * flag: ambient audio is tagged [Residency.ON_DEVICE_ONLY] at capture and
     * there is no cloud speech recogniser for it to reach. This setting is the
     * "explicit user act" the residency policy refers to.
     */
    val allowCloudForTranscripts: Boolean = false,

    /** Provider ids for the AI routing policy. Null means "use the default". */
    val speechRecognizerProviderId: String? = null,
    val textGeneratorProviderId: String? = null,
    val visionProviderId: String? = null,
) {
    /**
     * The strongest residency a *transcript* may be given right now.
     *
     * Audio is not covered — see [allowCloudForTranscripts].
     */
    val transcriptResidency: Residency
        get() = if (allowCloudForTranscripts) Residency.CLOUD_ALLOWED else Residency.ON_DEVICE_ONLY

    companion object {
        val Defaults = Cy01Settings()
    }
}
