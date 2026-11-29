package com.cy01.link.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import com.cy01.link.DisconnectCause
import com.cy01.link.GattLink
import com.cy01.link.WriteResult
import com.cy01.link.session.Cy01LinkException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * The real GATT transport for the CY01.
 *
 * Kept deliberately thin. Everything with interesting logic — reassembly,
 * decoding, the state machine, backoff — lives above `GattLink` so it can be
 * tested on a bare JVM against recorded traces. What is left here is the part
 * that genuinely cannot be tested without hardware, and it is small on purpose.
 *
 * Three properties are load-bearing:
 *
 * **Every GATT write and connect call runs on one dedicated single-threaded dispatcher.**
 * Multi-threaded access to a `BluetoothGatt` is a well-known generator of status 133,
 * and the probe's plain cross-thread fields were the same class of defect.
 *
 * **`close()` happens on every terminal path.** Android has a bounded
 * per-process pool of GATT client interfaces; failing to release one leaks a
 * slot, and exhausting the pool produces 133 — so the leak manufactures the
 * error it is usually mistaken for.
 *
 * **MTU is negotiated before service discovery.** Doing it the other way round
 * provokes a mid-discovery renegotiation on some stacks, and the negotiated
 * value has to be known anyway: `0xFD` thumbnail throughput is a direct
 * function of it, and a recorded session without it is not reproducible.
 */
@SuppressLint("MissingPermission") // Callers hold BLUETOOTH_CONNECT; see Cy01LinkService.
class Cy01GattLink private constructor(
    private val gatt: BluetoothGatt,
    private val writeCharacteristic: BluetoothGattCharacteristic,
    private val gattDispatcher: CoroutineDispatcher,
    private val writeQueue: GattWriteQueue,
    private val notificationChannel: Channel<ByteArray>,
    private val mtuState: MutableStateFlow<Int>,
) : GattLink {

    override val notifications: Flow<ByteArray> = notificationChannel.receiveAsFlow()

    override val mtu: StateFlow<Int> = mtuState.asStateFlow()

    override val writeCallbackTimedOut: Boolean get() = writeQueue.callbackTimedOut

    override suspend fun write(bytes: ByteArray): WriteResult = withContext(gattDispatcher) {
        writeQueue.write {
            writeCharacteristicCompat(gatt, writeCharacteristic, bytes)
        }
    }

    override fun close() {
        writeQueue.cancelAll()
        notificationChannel.close()
        runCatching { gatt.disconnect() }
        // Non-negotiable, and the probe's central omission: releases the client
        // interface back to the per-process pool.
        runCatching { gatt.close() }
    }

    companion object {
        val PROTOCOL_SERVICE: UUID = UUID.fromString("de5bf728-d711-4e47-af26-65e3012a5dc7")
        val PROTOCOL_NOTIFY: UUID = UUID.fromString("de5bf729-d711-4e47-af26-65e3012a5dc7")
        val PROTOCOL_WRITE: UUID = UUID.fromString("de5bf72a-d711-4e47-af26-65e3012a5dc7")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val REQUESTED_MTU = 517
        private const val CONNECT_TIMEOUT_MS = 20_000L

        /**
         * Connects and brings the link all the way to usable, or fails with a
         * typed [DisconnectCause].
         *
         * Sequence: connect, negotiate MTU, discover services, verify the exact
         * CY01 characteristics and their properties, then subscribe. Gating on
         * the exact UUIDs *and* properties rather than assuming them matters on
         * white-label hardware, where a firmware revision may present a similar
         * but not identical map.
         */
        suspend fun connect(
            context: Context,
            device: BluetoothDevice,
            autoConnect: Boolean,
            gattDispatcher: CoroutineDispatcher,
        ): Result<Cy01GattLink> {
            val ready = CompletableDeferred<Result<Cy01GattLink>>()
            val notificationChannel = Channel<ByteArray>(
                capacity = NOTIFICATION_BUFFER,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val mtuState = MutableStateFlow(DEFAULT_MTU)
            val writeQueue = GattWriteQueue(observe = { Log.w("Cy01GattLink", it) })
            val candidateLink = AtomicReference<Cy01GattLink?>(null)

            fun failSetup(gatt: BluetoothGatt, cause: DisconnectCause) {
                writeQueue.cancelAll()
                notificationChannel.close(Cy01LinkException(cause))
                ready.completeIfActive(Result.failure(Cy01LinkException(cause)))
                runCatching { gatt.close() }
            }

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(
                    gatt: BluetoothGatt,
                    status: Int,
                    newState: Int,
                ) {
                    if (status != BluetoothGatt.GATT_SUCCESS ||
                        newState == BluetoothProfile.STATE_DISCONNECTED
                    ) {
                        writeQueue.cancelAll()
                        notificationChannel.close(Cy01LinkException(status.toCause()))
                        ready.completeIfActive(
                            Result.failure(Cy01LinkException(status.toCause())),
                        )
                        runCatching { gatt.close() }
                        return
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        // MTU first, then discovery — see the class KDoc.
                        // If MTU negotiation fails to initiate, fall back to discovery
                        // immediately so the connection is not stranded waiting on a timeout.
                        if (!gatt.requestMtu(REQUESTED_MTU)) {
                            gatt.discoverServices()
                        }
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    // A refused MTU is survivable: the default still carries every
                    // control frame, only bulk transfer gets slower.
                    if (status == BluetoothGatt.GATT_SUCCESS) mtuState.value = mtu
                    gatt.discoverServices()
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failSetup(gatt, DisconnectCause.SubscriptionFailed)
                        return
                    }
                    val service = gatt.getService(PROTOCOL_SERVICE)
                    val notify = service?.getCharacteristic(PROTOCOL_NOTIFY)
                    val write = service?.getCharacteristic(PROTOCOL_WRITE)

                    val usable = notify != null && write != null &&
                        notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 &&
                        write.properties and (
                            BluetoothGattCharacteristic.PROPERTY_WRITE or
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                            ) != 0

                    if (!usable) {
                        failSetup(gatt, DisconnectCause.SubscriptionFailed)
                        return
                    }

                    if (!gatt.setCharacteristicNotification(notify, true)) {
                        failSetup(gatt, DisconnectCause.SubscriptionFailed)
                        return
                    }
                    val descriptor = notify.getDescriptor(CCCD)
                    if (descriptor == null) {
                        failSetup(gatt, DisconnectCause.SubscriptionFailed)
                        return
                    }
                    if (!writeDescriptorCompat(gatt, descriptor)) {
                        failSetup(gatt, DisconnectCause.SubscriptionFailed)
                    }
                }

                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int,
                ) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failSetup(gatt, DisconnectCause.SubscriptionFailed)
                        return
                    }
                    val write = gatt.getService(PROTOCOL_SERVICE)
                        ?.getCharacteristic(PROTOCOL_WRITE)
                        ?: return failSetup(gatt, DisconnectCause.SubscriptionFailed)
                    val link = Cy01GattLink(
                        gatt = gatt,
                        writeCharacteristic = write,
                        gattDispatcher = gattDispatcher,
                        writeQueue = writeQueue,
                        notificationChannel = notificationChannel,
                        mtuState = mtuState,
                    )
                    candidateLink.set(link)
                    ready.completeIfActive(Result.success(link))
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    val link = candidateLink.get()
                    if (link != null && gatt === link.gatt && characteristic === link.writeCharacteristic)
                        writeQueue.onWriteComplete(status)
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                ) {
                    if (characteristic.uuid == PROTOCOL_NOTIFY) notificationChannel.trySend(value)
                }

                @Deprecated("Superseded by the value-carrying overload on API 33+")
                @Suppress("DEPRECATION")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                ) {
                    if (characteristic.uuid == PROTOCOL_NOTIFY) {
                        characteristic.value?.let { notificationChannel.trySend(it) }
                    }
                }
            }

            return try {
                withContext(gattDispatcher) {
                    var setupSucceeded = false
                    var client: BluetoothGatt? = null
                    try {
                        runCatching {
                            device.connectGatt(
                                context,
                                autoConnect,
                                callback,
                                BluetoothDevice.TRANSPORT_LE,
                            )
                        }.fold(
                            onSuccess = { gatt ->
                                client = gatt
                                if (gatt == null) {
                                    Result.failure(Cy01LinkException(DisconnectCause.GattError(0)))
                                } else {
                                    val result = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.await() }
                                        ?: Result.failure(Cy01LinkException(DisconnectCause.Timeout))
                                    if (result.isSuccess) setupSucceeded = true
                                    result
                                }
                            },
                            onFailure = { Result.failure(Cy01LinkException(DisconnectCause.PermissionLost)) },
                        )
                    } finally {
                        if (!setupSucceeded) {
                            // Covers timeout, caller cancellation, and synchronous setup
                            // failures that happen before a callback can close the client.
                            // Closing twice is harmless on Android and keeps this terminal
                            // invariant local to the owner of the client.
                            runCatching { client?.close() }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                // A successful result may be queued for delivery to the caller
                // after the GATT dispatcher has already marked setup complete.
                // Cancellation at that handoff transfers ownership nowhere.
                candidateLink.get()?.close()
                throw cancelled
            }
        }

        /** ~5 s of Opus at the measured 50 fps, so a brief consumer stall does not lose speech. */
        private const val NOTIFICATION_BUFFER = 256

        /** ATT default before negotiation: 23 minus the 3-byte header. */
        private const val DEFAULT_MTU = 23

        private const val STATUS_GATT_133 = 133

        /** Remote terminated the connection — a clean cause, not a fault. */
        private const val STATUS_REMOTE_TERMINATED = 19

        /** Local host terminated the connection — also clean. */
        private const val STATUS_LOCAL_TERMINATED = 22

        private fun Int.toCause(): DisconnectCause = when (this) {
            BluetoothGatt.GATT_SUCCESS -> DisconnectCause.RemoteDisconnect
            STATUS_GATT_133 -> DisconnectCause.Gatt133
            STATUS_REMOTE_TERMINATED -> DisconnectCause.RemoteDisconnect
            STATUS_LOCAL_TERMINATED -> DisconnectCause.LocalRequest
            else -> DisconnectCause.GattError(this)
        }

        private fun <T> CompletableDeferred<T>.completeIfActive(value: T) {
            if (isActive) complete(value)
        }

        /** API 33 replaced the setter-plus-write pattern; minSdk 31 keeps both. */
        @Suppress("DEPRECATION")
        private fun writeDescriptorCompat(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
        ): Boolean {
            val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = enable
                gatt.writeDescriptor(descriptor)
            }
        }

        @Suppress("DEPRECATION")
        private fun writeCharacteristicCompat(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            bytes: ByteArray,
        ): Boolean {
            val writeType =
                if (characteristic.properties and
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                ) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }

            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // The API-33 overload reports a BluetoothStatusCodes value, not a
                // BluetoothGatt.GATT_* one. Both spell success as 0, so comparing
                // against the wrong family happens to work and is still wrong.
                gatt.writeCharacteristic(characteristic, bytes, writeType) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = writeType
                characteristic.value = bytes
                gatt.writeCharacteristic(characteristic)
            }
        }
    }
}
