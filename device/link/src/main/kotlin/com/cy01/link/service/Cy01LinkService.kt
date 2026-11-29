package com.cy01.link.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while the glasses link is held.
 *
 * Deliberately does *not* own the session. That lives as a process-scoped
 * singleton on the Application, and this service only pins the process and
 * declares foreground types. Putting the session inside the service would make
 * every rebind a lifecycle hazard and would mean nothing could be tested
 * without starting a service.
 *
 * ### Why the type changes at runtime
 *
 * The manifest declares `connectedDevice|microphone`, but only the currently
 * justified subset is passed to `startForeground`. Holding a BLE connection is
 * `connectedDevice`; the app is promoted to include `microphone` only while
 * `AudioRecord` is actually reading, and narrowed again when it stops. Android
 * 14 requires each type be declared and justified, and permanently claiming
 * microphone would be both untrue and a likely policy problem.
 *
 * ### The constraint this imposes on the product
 *
 * Android 15+ treats `microphone` as a while-in-use type: it cannot reliably be
 * started from a background callback. So "press the glasses button while the
 * phone is in a pocket and start recording over SCO" is not something the
 * platform will honour. The workable shape is a user-visible Voice mode switch
 * that starts this service with the microphone type from the foreground, after
 * which capture is merely gated. That is a UX consequence of a platform rule,
 * not a preference.
 *
 * Note the asymmetry: the BLE Opus microphone path is not an Android microphone
 * at all — frames arrive as GATT notifications, so no `AudioRecord` is open, no
 * `microphone` type is needed, and the system shows no privacy indicator. It
 * can therefore run where SCO cannot, which is why the app must show its own
 * indicator for it.
 */
class Cy01LinkService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var transitions: LinkServiceTransitionCoordinator

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        transitions = LinkServiceTransitionCoordinator(
            promote = { capturing, bleCapturing -> promote(capturing, bleCapturing) },
            owner = application as? LinkServiceOwner,
            stopService = { stopSelf() },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val capturing = intent?.getBooleanExtra(EXTRA_CAPTURING, false) ?: false
        val bleCapturing = intent?.getBooleanExtra(EXTRA_BLE_CAPTURING, false) ?: false
        serviceScope.launch {
            transitions.onStart(capturing, bleCapturing)
        }
        // START_STICKY would have the system restart us with a null intent after
        // a kill, which would silently drop the capturing flag and reattach with
        // the wrong foreground type. The app restarts the service explicitly.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (::transitions.isInitialized) transitions.onDestroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    /** Narrows or widens the declared foreground type to match what is actually running. */
    private fun promote(capturing: Boolean, bleCapturing: Boolean = false) {
        val types = if (capturing) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(capturing || bleCapturing),
                types,
            )
        } catch (e: SecurityException) {
            // The coordinator handles this terminally. In particular, it must
            // await capture shutdown before attempting a connectedDevice-only
            // promotion; never leave capture running under the wrong type.
            throw e
        }
    }

    private fun buildNotification(capturing: Boolean): Notification {
        val text = if (capturing) {
            // Stated plainly because the platform indicator does not cover the BLE
            // audio path, and the owner should never have to guess whether the
            // glasses are listening.
            "Connected — microphone active"
        } else {
            "Connected"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("CY01 glasses")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Glasses connection",
            // Low: this is a persistent status notification, not something to
            // interrupt for.
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "cy01_link"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_CAPTURING = "capturing"
        private const val EXTRA_BLE_CAPTURING = "ble_capturing"

        /**
         * @param capturing must be true only while audio capture is genuinely
         *   running, and this must be called from the foreground the first time
         *   it is true — see the class KDoc on the Android 15 while-in-use rule.
         */
        fun intent(context: Context, capturing: Boolean, bleCapturing: Boolean = false): Intent =
            Intent(context, Cy01LinkService::class.java)
                .putExtra(EXTRA_CAPTURING, capturing)
                .putExtra(EXTRA_BLE_CAPTURING, bleCapturing)
    }
}
