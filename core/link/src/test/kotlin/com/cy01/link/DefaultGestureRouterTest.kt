package com.cy01.link

import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultGestureRouterTest {

    @Test
    fun `BLE MicrophoneStarted translates to TopButtonSinglePress and TriggerVoiceCapture`() = runTest {
        val bleEvents = flowOf(Cy01DomainEvent.MicrophoneStarted)
        val router = DefaultGestureRouter(bleEvents = bleEvents)

        val gesture = router.gestures.first()
        val intent = router.intents.first()

        assertEquals(GlassesGesture.TopButtonSinglePress, gesture)
        assertEquals(MediaControlIntent.TriggerVoiceCapture, intent)
    }

    @Test
    fun `BLE RecognitionPhotoReady translates to TopButtonDoublePress and TriggerPhotoCapture`() = runTest {
        val bleEvents = flowOf(Cy01DomainEvent.RecognitionPhotoReady(photoId = 42))
        val router = DefaultGestureRouter(bleEvents = bleEvents)

        val gesture = router.gestures.first()
        val intent = router.intents.first()

        assertEquals(GlassesGesture.TopButtonDoublePress(42), gesture)
        assertEquals(MediaControlIntent.TriggerPhotoCapture(42), intent)
    }

    @Test
    fun `BLE VolumeReport is telemetry and does not invent a gesture`() = runTest {
        val bleEvents = flowOf(Cy01DomainEvent.VolumeReport(music = 12, call = 8, system = 5, activeMode = 2))
        val router = DefaultGestureRouter(bleEvents = bleEvents)

        assertEquals(null, withTimeoutOrNull(1) { router.gestures.first() })
        assertEquals(null, withTimeoutOrNull(1) { router.intents.first() })
    }

    @Test
    fun `manual one-shot gesture is not replayed to a later collector`() = runTest {
        val router = DefaultGestureRouter()

        router.routeGesture(GlassesGesture.PlayPause)

        val replayed = withTimeoutOrNull(1) { router.gestures.first() }
        assertEquals(null, replayed)
    }

    @Test
    fun `media key routeMediaKey translates play pause next and previous`() = runTest {
        val router = DefaultGestureRouter()

        val playPause = async { router.gestures.first() }
        runCurrent()
        assertTrue(router.routeMediaKey(DefaultGestureRouter.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(GlassesGesture.PlayPause, playPause.await())

        val next = async { router.intents.first() }
        runCurrent()
        assertTrue(router.routeMediaKey(DefaultGestureRouter.KEYCODE_MEDIA_NEXT))
        assertEquals(MediaControlIntent.SkipNext, next.await())

        val previous = async { router.intents.first() }
        runCurrent()
        assertTrue(router.routeMediaKey(DefaultGestureRouter.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(MediaControlIntent.SkipPrevious, previous.await())

        assertFalse(router.routeMediaKey(999))
    }
}
