package com.cy01.link.gesture

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import com.cy01.link.DefaultGestureRouter
import com.cy01.link.GlassesGesture

/**
 * Bridges Android's active [MediaSession] to [DefaultGestureRouter].
 *
 * Touch gestures on the CY01 glasses arrive over Classic Bluetooth / AVRCP as standard
 * headset media keys. By owning an active MediaSession when enabled, the companion app
 * receives these transport events and translates them into semantic control intents.
 */
class AndroidMediaSessionGestureBridge(
    context: Context,
    private val router: DefaultGestureRouter,
    tag: String = "CY01-MediaGestureBridge",
) {
    internal var isArmed: Boolean = false
        private set
    internal var isReleased: Boolean = false
        private set

    private val mediaSession: MediaSession = MediaSession(context, tag).apply {
        setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }

                if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                    return router.routeMediaKey(keyEvent.keyCode)
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }

            override fun onPlay() {
                router.routeGesture(GlassesGesture.PlayPause)
            }

            override fun onPause() {
                router.routeGesture(GlassesGesture.PlayPause)
            }

            override fun onSkipToNext() {
                router.routeGesture(GlassesGesture.MediaKeyNext)
            }

            override fun onSkipToPrevious() {
                router.routeGesture(GlassesGesture.MediaKeyPrevious)
            }
        })
    }

    fun arm() {
        check(!isReleased) { "MediaSession gesture bridge has been released" }
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP

        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(PlaybackState.STATE_PLAYING, 0, 1.0f)
                .build(),
        )
        mediaSession.isActive = true
        isArmed = true
    }

    fun disarm() {
        if (isReleased) return
        mediaSession.isActive = false
        isArmed = false
    }

    fun release() {
        if (isReleased) return
        disarm()
        mediaSession.release()
        isReleased = true
    }
}
