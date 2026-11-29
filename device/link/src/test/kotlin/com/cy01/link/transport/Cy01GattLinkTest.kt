package com.cy01.link.transport

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.content.Context
import com.cy01.link.DisconnectCause
import com.cy01.link.WriteResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RejectingDescriptorShadow::class])
class Cy01GattLinkTest {

    @Test
    fun `real adapter drains canceled stack write and ignores a foreign characteristic callback`() = runTest {
        RejectingDescriptorShadow.rejectDescriptor = false
        try {
            val device = org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:11:22:33:44:60")
            val connection = async { Cy01GattLink.connect(RuntimeEnvironment.getApplication(), device, false,
                kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)) }
            runCurrent()
            val gatt = shadowOf(device).bluetoothGatts.single()
            val shadow = shadowOf(gatt) as RejectingDescriptorShadow
            val write = installWriteService(gatt, shadow)
            val link = connection.await().getOrThrow()
            val entry = com.cy01.protocol.Cy01CommandFactory.transferModeEnterCommand().frame()
            val exit = com.cy01.protocol.Cy01CommandFactory.transferModeExitCommand().frame()
            var cleanup: WriteResult? = null
            val caller = launch {
                try { link.write(entry) }
                finally { withContext(NonCancellable) { cleanup = link.write(exit) } }
            }
            runCurrent()
            caller.cancel()
            runCurrent()
            assertEquals(1, shadow.acceptedWrites.size)
            assertTrue(!caller.isCompleted)
            // Same UUID but not this connection's discovered characteristic.
            shadow.gattCallback.onCharacteristicWrite(gatt,
                BluetoothGattCharacteristic(Cy01GattLink.PROTOCOL_WRITE,
                    BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE), 0)
            runCurrent()
            assertEquals(1, shadow.acceptedWrites.size)
            shadow.gattCallback.onCharacteristicWrite(gatt, write, 0)
            runCurrent()
            assertEquals(2, shadow.acceptedWrites.size)
            assertEquals(null, cleanup)
            org.junit.Assert.assertArrayEquals(entry, shadow.acceptedWrites[0])
            org.junit.Assert.assertArrayEquals(exit, shadow.acceptedWrites[1])
            shadow.gattCallback.onCharacteristicWrite(gatt, write, 0)
            caller.join()
            assertEquals(WriteResult.Success, cleanup)
            assertTrue(!shadow.isClosed)
            link.close()
        } finally { RejectingDescriptorShadow.rejectDescriptor = true }
    }

    @Test
    fun `real adapter timeout bars every later write and logs its late callback`() = runTest {
        RejectingDescriptorShadow.rejectDescriptor = false
        try {
            val device = org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:11:22:33:44:61")
            val connection = async { Cy01GattLink.connect(RuntimeEnvironment.getApplication(), device, false,
                kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)) }
            runCurrent()
            val gatt = shadowOf(device).bluetoothGatts.single()
            val shadow = shadowOf(gatt) as RejectingDescriptorShadow
            val write = installWriteService(gatt, shadow)
            val link = connection.await().getOrThrow()
            val count = com.cy01.protocol.Cy01CommandFactory.mediaCountsQuery()
            val request = async { link.write(count) }
            runCurrent()
            advanceTimeBy(GattWriteQueue.DEFAULT_TIMEOUT_MS + 1)
            runCurrent()
            assertEquals(WriteResult.TimedOut, request.await())
            assertTrue(link.writeCallbackTimedOut)
            assertEquals(WriteResult.NotConnected, link.write(count))
            shadow.gattCallback.onCharacteristicWrite(gatt, write, 0)
            assertEquals(WriteResult.NotConnected, link.write(count))
            assertEquals(1, shadow.acceptedWrites.size)
            val logs = org.robolectric.shadows.ShadowLog.getLogsForTag("Cy01GattLink").map { it.msg }
            assertTrue(logs.contains(GattWriteQueue.TIMEOUT_TRACE))
            assertTrue(logs.contains("Ignored late GATT write callback: status=0; connection writes barred"))
            assertTrue("timeout alone must not disconnect before caller cleanup", !shadow.isClosed)
            link.close()
        } finally { RejectingDescriptorShadow.rejectDescriptor = true }
    }

    private fun installWriteService(gatt: BluetoothGatt, shadow: RejectingDescriptorShadow): BluetoothGattCharacteristic {
        val service = BluetoothGattService(Cy01GattLink.PROTOCOL_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val notify = BluetoothGattCharacteristic(Cy01GattLink.PROTOCOL_NOTIFY,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        val descriptor = BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
            BluetoothGattDescriptor.PERMISSION_WRITE)
        notify.addDescriptor(descriptor)
        service.addCharacteristic(notify)
        val write = BluetoothGattCharacteristic(Cy01GattLink.PROTOCOL_WRITE,
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        service.addCharacteristic(write)
        shadow.addDiscoverableService(service)
        shadow.allowCharacteristicNotification(notify)
        shadow.gattCallback.onMtuChanged(gatt, 517, 0)
        shadow.gattCallback.onServicesDiscovered(gatt, 0)
        shadow.gattCallback.onDescriptorWrite(gatt, descriptor, 0)
        return write
    }

    @Test
    fun `cancellation during successful result delivery closes undelivered client`() = runTest {
        RejectingDescriptorShadow.rejectDescriptor = false
        val caller = QueuedDispatcher()
        val gattThread = QueuedDispatcher()
        val bluetoothDevice = org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:11:22:33:44:58")
        val connection = async(caller) {
            Cy01GattLink.connect(RuntimeEnvironment.getApplication(), bluetoothDevice, false, gattThread)
        }
        try {
            caller.next()
            gattThread.next()
            val gatt = shadowOf(bluetoothDevice).bluetoothGatts.single()
            val shadowGatt = shadowOf(gatt)
            // Deliver a successful descriptor callback after installing the already-discovered write characteristic.
            val service = BluetoothGattService(Cy01GattLink.PROTOCOL_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val notify = BluetoothGattCharacteristic(Cy01GattLink.PROTOCOL_NOTIFY,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
            val descriptor = BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
                BluetoothGattDescriptor.PERMISSION_WRITE)
            notify.addDescriptor(descriptor)
            service.addCharacteristic(notify)
            service.addCharacteristic(BluetoothGattCharacteristic(Cy01GattLink.PROTOCOL_WRITE,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
            shadowGatt.addDiscoverableService(service)
            shadowGatt.allowCharacteristicNotification(notify)
            // Populate the framework's discovered-service list without invoking the normal subscription path.
            gatt.discoverServices()
            shadowGatt.gattCallback.onDescriptorWrite(gatt,
                BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
                    BluetoothGattDescriptor.PERMISSION_WRITE), BluetoothGatt.GATT_SUCCESS)
            gattThread.next() // Successful result queued for delivery to caller.
            assertTrue(!shadowGatt.isClosed)
            connection.cancel()
            caller.next() // withContext rejects delivery to the cancelled caller.
            assertTrue("an undelivered successful result must not leak its client", shadowGatt.isClosed)
            assertTrue(connection.isCancelled)
        } finally {
            connection.cancel()
            repeat(3) { gattThread.drain(); caller.drain() }
            RejectingDescriptorShadow.rejectDescriptor = true
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        fun next() { check(queue.isNotEmpty()); queue.removeFirst().run() }
        fun drain() { while (queue.isNotEmpty()) next() }
    }

    @Test
    fun `successful setup keeps GATT open until link close`() = runTest {
        RejectingDescriptorShadow.rejectDescriptor = false
        try {
            val bluetoothDevice = org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:11:22:33:44:57")
            val connection = async(Dispatchers.Unconfined) {
                Cy01GattLink.connect(
                    context = RuntimeEnvironment.getApplication() as Context,
                    device = bluetoothDevice,
                    autoConnect = false,
                    gattDispatcher = Dispatchers.Unconfined,
                )
            }
            runCurrent()
            val gatt = shadowOf(bluetoothDevice).bluetoothGatts.single()
            val shadowGatt = shadowOf(gatt)
            val service = BluetoothGattService(
                Cy01GattLink.PROTOCOL_SERVICE,
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            )
            val notify = BluetoothGattCharacteristic(
                Cy01GattLink.PROTOCOL_NOTIFY,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            val descriptor = BluetoothGattDescriptor(
                UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
                BluetoothGattDescriptor.PERMISSION_WRITE,
            )
            notify.addDescriptor(descriptor)
            val write = BluetoothGattCharacteristic(
                Cy01GattLink.PROTOCOL_WRITE,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            service.addCharacteristic(notify)
            service.addCharacteristic(write)
            shadowGatt.addDiscoverableService(service)
            shadowGatt.allowCharacteristicNotification(notify)

            val callback = shadowGatt.gattCallback
            callback.onMtuChanged(gatt, 23, BluetoothGatt.GATT_SUCCESS)
            callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
            callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)

            val result = connection.await()
            assertTrue(result.isSuccess)
            assertTrue("setup success transfers GATT ownership to the link", !shadowGatt.isClosed)
            result.getOrThrow().close()
            assertTrue(shadowGatt.isClosed)
        } finally {
            RejectingDescriptorShadow.rejectDescriptor = true
        }
    }

    @Test
    fun `cancelling setup closes the acquired GATT client`() = runTest {
        val bluetoothDevice = org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:11:22:33:44:56")
        val connection = async(Dispatchers.Unconfined) {
            Cy01GattLink.connect(
                context = RuntimeEnvironment.getApplication() as Context,
                device = bluetoothDevice,
                autoConnect = false,
                gattDispatcher = Dispatchers.Unconfined,
            )
        }
        runCurrent()
        val gatt = shadowOf(bluetoothDevice).bluetoothGatts.single()
        connection.cancel()
        runCurrent()

        assertTrue("cancellation must release the acquired GATT client", shadowOf(gatt).isClosed)
    }

    @Test
    fun `synchronous CCCD enqueue failure closes the GATT client`() = runTest {
        val bluetoothDevice = org.robolectric.shadows.ShadowBluetoothDevice.newInstance("00:11:22:33:44:55")
        val gattResult = async(Dispatchers.Unconfined) {
            Cy01GattLink.connect(
                context = RuntimeEnvironment.getApplication() as Context,
                device = bluetoothDevice,
                autoConnect = false,
                gattDispatcher = Dispatchers.Unconfined,
            )
        }
        runCurrent()

        val gatt = shadowOf(bluetoothDevice).bluetoothGatts.single()
        val shadowGatt = shadowOf(gatt)
        val service = BluetoothGattService(
            Cy01GattLink.PROTOCOL_SERVICE,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val notify = BluetoothGattCharacteristic(
            Cy01GattLink.PROTOCOL_NOTIFY,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        notify.addDescriptor(
            BluetoothGattDescriptor(
                UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
                BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        val write = BluetoothGattCharacteristic(
            Cy01GattLink.PROTOCOL_WRITE,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        service.addCharacteristic(notify)
        service.addCharacteristic(write)
        shadowGatt.addDiscoverableService(service)
        shadowGatt.allowCharacteristicNotification(notify)

        val callback = shadowGatt.gattCallback
        callback.onMtuChanged(gatt, 23, BluetoothGatt.GATT_SUCCESS)
        callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)

        assertTrue("synchronous setup failure must close before connect returns", shadowGatt.isClosed)
        val result = gattResult.await()
        assertTrue(result.isFailure)
        assertEquals(
            DisconnectCause.SubscriptionFailed,
            (result.exceptionOrNull() as com.cy01.link.session.Cy01LinkException).disconnectCause,
        )
        assertTrue("a setup failure must release its GATT client", shadowGatt.isClosed)
    }
}

@org.robolectric.annotation.Implements(BluetoothGatt::class)
class RejectingDescriptorShadow : org.robolectric.shadows.ShadowBluetoothGatt() {
    val acceptedWrites = mutableListOf<ByteArray>()
    companion object {
        var rejectDescriptor = true
    }

    @org.robolectric.annotation.Implementation
    override fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray): Int =
        if (rejectDescriptor) {
            android.bluetooth.BluetoothStatusCodes.ERROR_UNKNOWN
        } else {
            android.bluetooth.BluetoothStatusCodes.SUCCESS
        }

    @org.robolectric.annotation.Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int {
        acceptedWrites += value.copyOf()
        return android.bluetooth.BluetoothStatusCodes.SUCCESS
    }
}
