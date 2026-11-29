package com.cy01.fixtures

import com.cy01.protocol.Cy01Event
import com.cy01.protocol.Cy01NotificationDecoder
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replay-fidelity test for `fixtures/top-button-single-press-mic-start.ndjson`.
 *
 * The generated fixture keeps the original example's authored 40 ms spacing.
 * `microphone-burst-start-to-stop.ndjson` is a generated stand-in for the
 * burst captured live on one unit, preserving its 19.95 ms average and 2–59 ms gaps.
 *
 * So what is under test below is the replay engine and the decoder, not the
 * device: that a `03 01` status report decodes to a microphone start, that the
 * 40-byte payloads after it decode as Opus, and that REAL_TIME replay
 * reproduces this file's own recorded gaps exactly, whatever they are. The
 * timings asserted here are illustrative spacing and must not be cited as a
 * measurement of firmware behaviour.
 */
class TopButtonSinglePressFixtureTest {
    @Test
    fun decodesToMicrophoneStartedFollowedByOpusFrames() = runTest {
        val link = FixtureGattLink.fromResource("fixtures/top-button-single-press-mic-start.ndjson")

        val results = link.notifications.toList().map { Cy01NotificationDecoder.decode(it) }

        assertEquals(6, results.size)
        assertEquals(Cy01Event.Kind.MICROPHONE_STARTED, results[0].event().kind())
        for (i in 1..5) {
            assertTrue(results[i].valid())
            assertEquals(Cy01Event.Kind.OPUS_AUDIO, results[i].event().kind())
            assertEquals(40, results[i].event().values()["bytes"])
        }
    }

    @Test
    fun realTimeReplayReproducesTheDocumentedButtonToStreamDelay() = runTest {
        val link = FixtureGattLink.fromResource(
            "fixtures/top-button-single-press-mic-start.ndjson",
            ReplayTiming.REAL_TIME,
        )

        // Read the virtual clock off the scheduler directly: `currentTime` is an
        // extension on TestScope, and inside collect {} the receiver is a
        // FlowCollector, so it is not in scope there.
        val scheduler = testScheduler
        val timestamps = mutableListOf<Long>()
        link.notifications.collect { timestamps.add(scheduler.currentTime) }

        assertEquals(0L, timestamps[0]) // microphone-started report
        assertEquals(226L, timestamps[1]) // first Opus frame, 226ms after the button press
        // The file's own authored spacing, asserted because REAL_TIME replay must
        // reproduce recorded gaps exactly - not because the device does this.
        for (i in 2..5) {
            assertEquals(40L, timestamps[i] - timestamps[i - 1])
        }
    }

    @Test
    fun noteDescribesTheAuthoredButtonPress() {
        val session = RecordedSession.loadResource("fixtures/top-button-single-press-mic-start.ndjson")

        val note = session.entries.filterIsInstance<RecordedEntry.Note>().single()
        assertEquals("pressed top button once", note.text)
    }
}
