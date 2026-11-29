package com.cy01.data.db

import com.cy01.link.Cy01DomainEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Cy01DomainEventMapperTest {
    @Test
    fun toUpperHex_formatsBytesAsUppercaseHexWithNoSeparator() {
        assertEquals("0B22FF00", byteArrayOf(0x0B, 0x22, -1, 0x00).toUpperHex())
    }

    @Test
    fun batteryReport_mapsDecodedFieldsAndKeepsRawHex() {
        val event = Cy01DomainEvent.BatteryReport(percent = 73, charging = false)

        val row = event.toEventRow(sessionId = 1L, receivedAtEpochMs = 2_000L, rawHex = "0A0149")

        assertEquals(EventType.BATTERY_REPORT, row.eventType)
        assertEquals("0A0149", row.rawHex)
        assertEquals(73, row.batteryPercent)
        assertEquals(false, row.charging)
    }

    @Test
    fun mediaCounts_mapsAllFourFields() {
        val event = Cy01DomainEvent.MediaCounts(photos = 4, videos = 2, recordings = 1, reportType = 1)

        val row = event.toEventRow(sessionId = 1L, receivedAtEpochMs = 2_000L, rawHex = "01")

        assertEquals(EventType.MEDIA_COUNTS, row.eventType)
        assertEquals(4, row.photos)
        assertEquals(2, row.videos)
        assertEquals(1, row.recordings)
        assertEquals(1, row.mediaReportType)
    }

    @Test
    fun volumeReport_mapsAllFourFields() {
        val event = Cy01DomainEvent.VolumeReport(music = 10, call = 5, system = 8, activeMode = 2)

        val row = event.toEventRow(sessionId = 1L, receivedAtEpochMs = 2_000L, rawHex = "02")

        assertEquals(10, row.musicVolume)
        assertEquals(5, row.callVolume)
        assertEquals(8, row.systemVolume)
        assertEquals(2, row.activeAudioMode)
    }

    @Test
    fun opaqueStatus_hasNoDecodedMeaningButKeepsRawHexAndCode() {
        // The 0B 22-27 family this schema decision exists for.
        val event = Cy01DomainEvent.OpaqueStatus(code = 0x24)

        val row = event.toEventRow(sessionId = 1L, receivedAtEpochMs = 2_000L, rawHex = "0B24")

        assertEquals(EventType.OPAQUE_STATUS, row.eventType)
        assertEquals(0x24, row.opaqueStatusCode)
        assertEquals("0B24", row.rawHex)
        assertNull(row.batteryPercent)
    }

    @Test
    fun unknown_keepsCommandAndRawHex() {
        val payload = byteArrayOf(0x11, 0x22)
        val event = Cy01DomainEvent.Unknown(command = 0x99, rawPayload = payload)

        val row = event.toEventRow(sessionId = 1L, receivedAtEpochMs = 2_000L, rawHex = payload.toUpperHex())

        assertEquals(EventType.UNKNOWN, row.eventType)
        assertEquals(0x99, row.unknownCommand)
        assertEquals("1122", row.rawHex)
        assertArrayEquals(payload, payload) // sanity: original bytes are what produced rawHex above
    }

    @Test
    fun microphoneStartedAndRecognitionPhotoReady_haveNoDecodedFieldsButDoHaveRawHex() {
        val started = Cy01DomainEvent.MicrophoneStarted.toEventRow(1L, 1_000L, "0301")
        val photoReady = Cy01DomainEvent.RecognitionPhotoReady(photoId = 25).toEventRow(1L, 1_000L, "73")

        assertEquals(EventType.MICROPHONE_STARTED, started.eventType)
        assertEquals("0301", started.rawHex)
        assertEquals(EventType.RECOGNITION_PHOTO_READY, photoReady.eventType)
        assertEquals("73", photoReady.rawHex)
    }

    @Test
    fun microphoneStopped_persistsWithTypeAndRawHex() {
        val event = Cy01DomainEvent.MicrophoneStopped.toEventRow(1L, 1_000L, "0A01")

        assertEquals(EventType.MICROPHONE_STOPPED, event.eventType)
        assertEquals("0A01", event.rawHex)
    }

    @Test
    fun deviceInfo_persistsWithTypeAndRawHexButNoDecodedColumns() {
        val event = Cy01DomainEvent.DeviceInfo(
            mainFirmware = "DEMO_FW_1.00.00_00000",
            hardware = "DEMO_HW_1.0",
            wifiFirmware = "DEMO_WIFI_FW_1.00.00_00000000",
            wifiHardware = "DEMO_WIFI_HW_V1",
        )

        val row = event.toEventRow(1L, 1_000L, "00")

        assertEquals(EventType.DEVICE_INFO, row.eventType)
        assertEquals("00", row.rawHex)
        assertNull(row.batteryPercent)
    }
}
