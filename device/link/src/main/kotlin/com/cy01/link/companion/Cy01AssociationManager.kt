package com.cy01.link.companion

import android.annotation.SuppressLint
import android.bluetooth.le.ScanFilter
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.ParcelUuid
import com.cy01.link.transport.Cy01GattLink
import java.util.regex.Pattern
import java.util.Locale

/**
 * Pairing and presence, via CompanionDeviceManager.
 *
 * Worth using rather than rolling our own scanner for three reasons. The system
 * runs the scan and shows its own picker, so `BLUETOOTH_SCAN` can be dropped
 * entirely. `startObservingDevicePresence` then tells us when the glasses come
 * and go without any scanner of ours running at all, which is the largest
 * battery and reliability win available here. And the association survives
 * restarts, so the owner is not asked to re-pick their glasses on every launch.
 */
@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is declared by this module.
class Cy01AssociationManager(private val context: Context) {

    private val manager: CompanionDeviceManager? =
        context.getSystemService(CompanionDeviceManager::class.java)

    /** Bluetooth addresses already associated with this app. */
    val associations: List<String>
        @Suppress("DEPRECATION")
        get() = if (Build.VERSION.SDK_INT >= 33) {
            // MacAddress.toString() is lowercase, while BluetoothAdapter.getRemoteDevice
            // accepts only uppercase hexadecimal Bluetooth addresses.
            manager?.myAssociations.orEmpty().mapNotNull { it.deviceMacAddress?.toString()?.uppercase(Locale.ROOT) }
        } else manager?.associations.orEmpty()

    val isAssociated: Boolean get() = associations.isNotEmpty()

    /**
     * Builds the request for the system picker.
     *
     * Filters on the CY01 protocol service UUID rather than the advertised name.
     * The name is a reasonable fallback, but a service UUID is the property that
     * actually identifies the protocol we can speak — on white-label hardware
     * the name varies between resellers while the GATT map does not.
     */
    fun buildAssociationRequest(): AssociationRequest {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(Cy01GattLink.PROTOCOL_SERVICE))
                    .build(),
            )
            .build()

        // Separate filters are alternatives. Putting name + UUID in one filter
        // requires BOTH, excluding firmware that omits the service advertisement.
        // The transport still verifies the exact GATT service/properties before any write.
        val nameFallback = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(Pattern.compile(NAME_PATTERN)).build()

        return AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .addDeviceFilter(nameFallback)
            .setSingleDevice(true)
            .apply {
                // DEVICE_PROFILE_GLASSES bundles the companion permissions behind
                // one consent dialog, which is both fewer prompts and a more
                // honest description of what the app is. API 34+ only; on 31-33
                // a profile-less single-device association is the fallback.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setDeviceProfile(AssociationRequest.DEVICE_PROFILE_GLASSES)
                }
            }
            .build()
    }

    /** Uses the system-owned picker; no app scanner or BLUETOOTH_SCAN grant is needed. */
    @Suppress("DEPRECATION")
    fun associate(onPending: (IntentSender) -> Unit, onFailure: (String) -> Unit) {
        val service = manager ?: return onFailure("Companion device setup is unavailable on this phone.")
        service.associate(buildAssociationRequest(), object : CompanionDeviceManager.Callback() {
            override fun onDeviceFound(intentSender: IntentSender) = onPending(intentSender)
            override fun onFailure(error: CharSequence?) = onFailure(error?.toString() ?: "Device selection failed.")
        }, Handler(Looper.getMainLooper()))
    }

    /** Extract only the chosen device and check it against the system association registry. */
    @Suppress("DEPRECATION")
    fun selectedAddress(data: Intent?): String? {
        val address = if (Build.VERSION.SDK_INT >= 33) {
            data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
                ?.deviceMacAddress?.toString()?.uppercase(Locale.ROOT)
        } else {
            data?.getParcelableExtra<ScanResult>(CompanionDeviceManager.EXTRA_DEVICE)?.device?.address
        }
        return address?.takeIf { it in associations }
    }

    /**
     * Asks the system to notify us when an associated device appears or
     * disappears, so no scanner of ours has to run.
     */
    fun startObservingPresence(address: String) {
        manager?.startObservingDevicePresence(address)
    }

    fun stopObservingPresence(address: String) {
        manager?.stopObservingDevicePresence(address)
    }

    /** Forgets an association. The owner has to re-pick through the picker after this. */
    fun disassociate(address: String) {
        manager?.disassociate(address)
    }

    private companion object {
        /**
         * Matches the observed advertising name shape, e.g. `CY 01_0000`. The
         * suffix varies per unit, so it is not anchored to a specific device.
         */
        const val NAME_PATTERN = "^CY ?01[_-].*"
    }
}
