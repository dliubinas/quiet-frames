package com.cy01.link.companion

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import com.cy01.link.DisconnectCause
import com.cy01.link.GattLink
import com.cy01.link.session.Cy01LinkException
import com.cy01.link.transport.Cy01GattLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/** Android objects stay in device/link; the app passes only an owner-selected association. */
class AndroidGlassesConnector(private val context: Context) : AutoCloseable {
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cy01-gatt")
    }.asCoroutineDispatcher()

    @SuppressLint("MissingPermission") // Checked on every attempt, including retries.
    suspend fun connect(address: String, autoConnect: Boolean): Result<GattLink> {
        return try {
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                return Result.failure(Cy01LinkException(DisconnectCause.PermissionLost))
            }
            if (address !in Cy01AssociationManager(context).associations) {
                return Result.failure(Cy01LinkException(DisconnectCause.PermissionLost))
            }
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                return Result.failure(Cy01LinkException(DisconnectCause.BluetoothOff))
            }
            Cy01GattLink.connect(context, adapter.getRemoteDevice(address), autoConnect, dispatcher)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SecurityException) {
            Result.failure(Cy01LinkException(DisconnectCause.PermissionLost))
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    override fun close() = dispatcher.close()
}
