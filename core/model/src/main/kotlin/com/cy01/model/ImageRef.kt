package com.cy01.model

/** A still image captured on the glasses, with the tag that governs where it may go. */
data class ImageRef(
    val bytes: ByteArray,
    val mimeType: String = "image/jpeg",
    val provenance: Provenance,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImageRef) return false
        return bytes.contentEquals(other.bytes) &&
            mimeType == other.mimeType &&
            provenance == other.provenance
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + provenance.hashCode()
        return result
    }
}
