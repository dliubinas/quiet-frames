package com.cy01.fixtures

/**
 * Codec for the space-separated uppercase hex byte strings used throughout the
 * NDJSON fixture format.
 *
 * Fixtures store bytes as hex, not base64, because the whole protocol is
 * discussed in hex throughout `docs/` — a fixture line must be readable as
 * `BC 73 02 00 ... 03 01` on sight, not decoded first.
 */
object Hex {
    fun decode(spaced: String): ByteArray {
        val compact = spaced.filterNot { it.isWhitespace() }
        require(compact.length % 2 == 0) {
            "Hex string must have an even number of digits: \"$spaced\""
        }
        return ByteArray(compact.length / 2) { i ->
            compact.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun encode(bytes: ByteArray): String =
        bytes.joinToString(" ") { byte -> "%02X".format(byte.toInt() and 0xFF) }
}
