package com.cy01.model

/**
 * Where a piece of captured data is allowed to be processed.
 *
 * This is tagged at the moment of capture and travels with the data. It is the
 * mechanism behind the product's central privacy claim, and it is deliberately
 * introduced before any cloud provider exists — retrofitting it would mean
 * auditing every call site that ever touched audio, and the guarantee would only
 * be as good as that audit.
 */
enum class Residency {
    /** Must never cross a network boundary. All ambient audio is this. */
    ON_DEVICE_ONLY,

    /** May be sent to a remote provider, because the user explicitly asked for it. */
    CLOUD_ALLOWED,
}

/** How the data came to exist, which is what determines its [Residency]. */
enum class CaptureOrigin {
    /** Continuous listening the user did not individually authorise. Always on-device. */
    AMBIENT,

    /** The user pressed a button or tapped record for this specific utterance. */
    USER_INITIATED,

    /** A photo the user deliberately captured on the glasses. */
    CAPTURED_PHOTO,

    /** Media imported from the glasses' storage. */
    IMPORTED,
}

/**
 * Travels with every [PcmChunk] and [ImageRef].
 *
 * The policy this encodes: audio never leaves the phone; transcripts may, after
 * an explicit user act; images leave only when deliberately captured.
 */
data class Provenance(
    val origin: CaptureOrigin,
    val capturedAtEpochMs: Long,
) {
    val residency: Residency
        get() = when (origin) {
            CaptureOrigin.AMBIENT -> Residency.ON_DEVICE_ONLY
            CaptureOrigin.USER_INITIATED -> Residency.ON_DEVICE_ONLY
            CaptureOrigin.CAPTURED_PHOTO -> Residency.CLOUD_ALLOWED
            CaptureOrigin.IMPORTED -> Residency.CLOUD_ALLOWED
        }
}
