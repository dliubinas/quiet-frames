package com.cy01.link.transfer

/**
 * The Wi-Fi Direct peer name in the passive capture ended in the bonded BLE address without
 * separators. Match that suffix case-insensitively and refuse blank names or unusable addresses.
 */
object GlassesPeerMatch {
    private const val STRIPPED_MAC_LENGTH = 12

    fun matches(deviceName: String?, bleMacAddress: String?): Boolean {
        val suffix = strippedMac(bleMacAddress) ?: return false
        return deviceName?.trim()?.endsWith(suffix, ignoreCase = true) == true
    }

    /** Returns a twelve-digit hexadecimal suffix for a usable BLE address. */
    fun strippedMac(bleMacAddress: String?): String? {
        val stripped = bleMacAddress?.replace(":", "")?.replace("-", "")?.trim().orEmpty()
        if (stripped.length != STRIPPED_MAC_LENGTH) return null
        if (!stripped.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return stripped
    }
}
