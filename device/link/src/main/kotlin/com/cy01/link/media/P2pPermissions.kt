package com.cy01.link.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * The runtime permission Wi-Fi Direct needs on this platform, or null when it
 * is held. One implementation shared by the import adapter and the P2P
 * diagnostic so the two cannot drift: `AndroidTransferNetwork` previously held
 * this logic privately, and the diagnostic needs exactly the same answer.
 *
 * API 33 split nearby Wi-Fi devices out of location; API 31-32 still gates
 * Wi-Fi Direct scanning/group operations behind fine location.
 */
internal fun missingP2pPermission(context: Context): String? {
    val locationGranted = Build.VERSION.SDK_INT >= 33 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val nearbyGranted = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) ==
        PackageManager.PERMISSION_GRANTED
    return if (locationGranted && nearbyGranted) null else
        "Wi-Fi Direct requires location permission on API 31-32 or Nearby Wi-Fi permission on API 33+"
}
