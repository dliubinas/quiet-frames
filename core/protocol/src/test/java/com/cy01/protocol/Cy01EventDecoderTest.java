package com.cy01.protocol;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class Cy01EventDecoderTest {
    @Test
    public void microphoneStartReportBecomesNamedEvent() {
        Cy01Frame frame = Cy01FrameCodec.decode(hex("BC 73 02 00 C0 80 03 01"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.MICROPHONE_STARTED, event.kind());
        assertEquals("Microphone stream started", event.summary());
    }

    @Test
    public void mediaCountReportUsesUnsignedLittleEndianFields() {
        Cy01Frame frame = Cy01FrameCodec.decode(
                hex("BC 73 08 00 0F C7 01 02 00 01 00 01 00 01"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.MEDIA_COUNTS, event.kind());
        assertEquals(Integer.valueOf(2), event.values().get("photos"));
        assertEquals(Integer.valueOf(1), event.values().get("videos"));
        assertEquals(Integer.valueOf(1), event.values().get("recordings"));
    }

    @Test
    public void recognitionReportCarriesThePhotoIdMeasuredOnHardware() {
        // Captured 28 August 2026: photo id 0F. The id was first read as a
        // constant; the 6 September session disproved that (see below).
        Cy01Frame fifteen = Cy01FrameCodec.decode(
                hex("BC 73 05 00 6C A3 02 00 0F 02 00"));

        Cy01Event first = Cy01EventDecoder.decode(fifteen);

        assertEquals(Cy01Event.Kind.RECOGNITION_PHOTO_READY, first.kind());
        assertEquals(Integer.valueOf(15), first.values().get("photoId"));

        // Captured 6 September 2026: photo id 19 (25), the photo whose
        // thumbnail fragments echo the same id in their 0xFD headers.
        Cy01Frame twentyFive = Cy01FrameCodec.decode(
                hex("BC 73 05 00 8D 67 02 00 19 02 00"));

        Cy01Event second = Cy01EventDecoder.decode(twentyFive);

        assertEquals(Cy01Event.Kind.RECOGNITION_PHOTO_READY, second.kind());
        assertEquals(Integer.valueOf(25), second.values().get("photoId"));
        assertEquals("Recognition photo 25 ready; thumbnail can be requested", second.summary());
    }

    @Test
    public void microphoneStopReportBecomesNamedEvent() {
        // Captured 6 September 2026, when the firmware's silence timeout ended
        // a microphone burst. No earlier capture contained any stop report.
        Cy01Frame frame = Cy01FrameCodec.decode(hex("BC 73 02 00 C6 D0 0A 01"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.MICROPHONE_STOPPED, event.kind());
        assertEquals("Microphone stream stopped", event.summary());
    }

    @Test
    public void solicitedBatteryResponseDecodesToTheSameBatteryEvent() {
        // Captured 6 September 2026: the answer to `BC 42 02 00 01 B0 00 00`.
        // Two payload bytes mirroring the 0x73 05 report's data: percent, then
        // charging, with no echo of the query's own payload.
        Cy01Frame frame = Cy01FrameCodec.decode(hex("BC 42 02 00 2B 70 64 00"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.BATTERY, event.kind());
        assertEquals(Integer.valueOf(100), event.values().get("percent"));
        assertEquals(Integer.valueOf(0), event.values().get("charging"));
        assertEquals("Battery: 100% (not charging)", event.summary());
    }

    @Test
    public void solicitedDeviceInfoResponseDecodesFourVersionStrings() {
        // Generated response with an 85-byte payload: discriminator, four LE16 lengths,
        // then the concatenated ASCII strings.
        Cy01Frame frame = Cy01FrameCodec.decode(hex(
                "BC 43 55 00 0D 9D 00 15 00 0B 00 1D 00 0F 00 44 45 4D 4F 5F 46 57 "
                        + "5F 31 2E 30 30 2E 30 30 5F 30 30 30 30 30 44 45 4D 4F 5F 48 57 5F "
                        + "31 2E 30 44 45 4D 4F 5F 57 49 46 49 5F 46 57 5F 31 2E 30 30 2E 30 "
                        + "30 5F 30 30 30 30 30 30 30 30 44 45 4D 4F 5F 57 49 46 49 5F 48 57 "
                        + "5F 56 31"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.DEVICE_INFO, event.kind());
        assertEquals("DEMO_FW_1.00.00_00000", event.text().get("mainFirmware"));
        assertEquals("DEMO_HW_1.0", event.text().get("hardware"));
        assertEquals("DEMO_WIFI_FW_1.00.00_00000000", event.text().get("wifiFirmware"));
        assertEquals("DEMO_WIFI_HW_V1", event.text().get("wifiHardware"));
    }

    @Test
    public void deviceInfoResponseWithInconsistentLengthsStaysUnknown() {
        // Same discriminator and length prefix shape, but the declared lengths
        // (21 + 11) do not fit the five payload bytes present. Better an
        // honest unknown than a mis-decoded string. The frame is built with
        // the codec rather than by hand so the CRC is valid, isolating the
        // length check from the CRC check.
        Cy01Frame frame = Cy01FrameCodec.decode(
                Cy01FrameCodec.encode(0x43, new byte[]{0x00, 0x15, 0x00, 0x0B, 0x00}));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.UNKNOWN, event.kind());
    }

    @Test
    public void solicitedMediaCountsResponseDecodesAfterItsEcho() {
        // Generated counts in the response layout observed for `BC 41 02 00 01 13 02 04`.
        // Echoes the query payload, then photos/videos/recordings as LE16,
        // then the same trailing type byte the unsolicited report carries.
        Cy01Frame frame = Cy01FrameCodec.decode(
                hex("BC 41 0B 00 E9 79 02 04 07 00 02 00 04 00 01 00 00"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.MEDIA_COUNTS, event.kind());
        assertEquals(Integer.valueOf(7), event.values().get("photos"));
        assertEquals(Integer.valueOf(2), event.values().get("videos"));
        assertEquals(Integer.valueOf(4), event.values().get("recordings"));
        assertEquals(Integer.valueOf(1), event.values().get("reportType"));
    }

    @Test
    public void solicitedVolumeResponseDecodesAllThreeLevels() {
        // Captured 6 September 2026: the answer to `BC 51 01 00 7E 80 01`.
        // Echo of the query payload, then the 0x73 12 report body minus its
        // discriminator, zero-padded to 20 bytes. The volume fields therefore
        // sit at exactly the offsets the unsolicited form uses.
        Cy01Frame frame = Cy01FrameCodec.decode(hex(
                "BC 51 14 00 9D 25 01 01 00 10 0B 02 00 0F 0F 03 00 10 0A 03 00 00 00 00 00 00"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.VOLUME, event.kind());
        assertEquals(Integer.valueOf(11), event.values().get("music"));
        assertEquals(Integer.valueOf(15), event.values().get("call"));
        assertEquals(Integer.valueOf(10), event.values().get("system"));
        assertEquals(Integer.valueOf(3), event.values().get("activeMode"));
    }

    @Test
    public void generatedFortyByteMicrophonePayloadBecomesOpusEvent() {
        Cy01Frame frame = Cy01FrameCodec.decode(GeneratedOpusFrame.packet());

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.OPUS_AUDIO, event.kind());
        assertEquals(Integer.valueOf(40), event.values().get("bytes"));
    }

    @Test
    public void capturedBatteryReportShowsPercentageAndChargingState() {
        Cy01Frame frame = Cy01FrameCodec.decode(hex("BC 73 03 00 74 A1 05 32 00"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.BATTERY, event.kind());
        assertEquals(Integer.valueOf(50), event.values().get("percent"));
        assertEquals(Integer.valueOf(0), event.values().get("charging"));
    }

    @Test
    public void unknownTouchStatusKeepsItsCodeOpaque() {
        Cy01Frame frame = Cy01FrameCodec.decode(hex("BC 73 02 00 06 9B 0B 24"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.DEVICE_STATUS, event.kind());
        assertEquals("Device status report: code 0x24", event.summary());
        assertEquals(Integer.valueOf(0x24), event.values().get("code"));
    }

    @Test
    public void capturedVolumeReportDecodesAllThreeCurrentLevels() {
        Cy01Frame frame = Cy01FrameCodec.decode(hex(
                "BC 73 0E 00 7B 4C 12 01 00 10 0B 02 00 0F 0F 03 00 10 0A 03"));

        Cy01Event event = Cy01EventDecoder.decode(frame);

        assertEquals(Cy01Event.Kind.VOLUME, event.kind());
        assertEquals(Integer.valueOf(11), event.values().get("music"));
        assertEquals(Integer.valueOf(15), event.values().get("call"));
        assertEquals(Integer.valueOf(10), event.values().get("system"));
        assertEquals(Integer.valueOf(3), event.values().get("activeMode"));
    }

    private static byte[] hex(String value) {
        String compact = value.replace(" ", "");
        byte[] bytes = new byte[compact.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(compact.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
