package com.cy01.link.companion

import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.os.Build
import android.bluetooth.le.ScanFilter
import org.robolectric.util.ReflectionHelpers.callInstanceMethod
import java.util.regex.Pattern
import com.cy01.link.transport.Cy01GattLink
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 33, 34])
class Cy01AssociationManagerTest {
    @Test
    @Config(sdk = [33, 34])
    fun `MacAddress associations and picker results are valid Bluetooth addresses`() {
        val context = RuntimeEnvironment.getApplication()
        val system = context.getSystemService(android.companion.CompanionDeviceManager::class.java)
        val info = org.robolectric.shadows.AssociationInfoBuilder.newBuilder()
            .setId(1).setUserId(0).setPackageName(context.packageName)
            .setDeviceMacAddress("AA:BB:CC:DD:EE:FF").build()
        org.robolectric.Shadows.shadowOf(system).addAssociation(info)
        val manager = Cy01AssociationManager(context)
        assertEquals("aa:bb:cc:dd:ee:ff", info.deviceMacAddress.toString())
        assertTrue(android.bluetooth.BluetoothAdapter.checkBluetoothAddress(manager.associations.single()))
        val result = android.content.Intent().putExtra(android.companion.CompanionDeviceManager.EXTRA_ASSOCIATION, info)
        assertEquals("AA:BB:CC:DD:EE:FF", manager.selectedAddress(result))
    }

    @Test
    fun `picker permits service or observed name and gates glasses profile to API34`() {
        val request = Cy01AssociationManager(RuntimeEnvironment.getApplication()).buildAssociationRequest()
        assertTrue(request.isSingleDevice)
        // Framework filter inspection is hidden from the public SDK; test-only reflection.
        val filters = callInstanceMethod<List<BluetoothLeDeviceFilter>>(request, "getDeviceFilters")
        assertEquals(2, filters.size)
        assertEquals(Cy01GattLink.PROTOCOL_SERVICE, callInstanceMethod<ScanFilter>(filters[0], "getScanFilter").serviceUuid?.uuid)
        assertNull(callInstanceMethod<Pattern?>(filters[0], "getNamePattern"))
        assertTrue(callInstanceMethod<Pattern>(filters[1], "getNamePattern").matcher("CY 01_0000").matches())
        assertNull(callInstanceMethod<ScanFilter>(filters[1], "getScanFilter").serviceUuid)
        if (Build.VERSION.SDK_INT >= 34) assertEquals(AssociationRequest.DEVICE_PROFILE_GLASSES, request.deviceProfile)
        else assertNull(request.deviceProfile)
    }
}
