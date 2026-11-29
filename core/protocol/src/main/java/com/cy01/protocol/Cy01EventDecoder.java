package com.cy01.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * Decodes one CY01 frame into a typed event.
 *
 * <p>The device carries the same data in two framings, a split measured on the
 * hardware on 6 September 2026: unsolicited {@code 0x73} reports, and
 * solicited responses that come back on the opcode of the query itself. Both
 * are handled below, and both framings of the same fact produce the same
 * event. Anything else — or anything in a shape this decoder has not observed
 * — decodes as {@link Cy01Event.Kind#UNKNOWN} rather than being guessed at: an
 * unknown log line is evidence, a mis-decoded one is not.
 *
 * <p>The decoder recognizes captured packet shapes and preserves unfamiliar reports as unknown.
 */
public final class Cy01EventDecoder {
    private Cy01EventDecoder() {}

    public static Cy01Event decode(Cy01Frame frame) {
        byte[] payload = frame.payload();
        if (frame.command() == 0x59) {
            return new Cy01Event(Cy01Event.Kind.OPUS_AUDIO,
                    String.format(Locale.ROOT, "Microphone Opus packet: %d bytes", payload.length),
                    Map.of("bytes", payload.length));
        }
        if (frame.command() == 0x73) {
            Cy01Event report = unsolicitedReport(payload);
            if (report != null) {
                return report;
            }
        } else {
            Cy01Event response = solicitedResponse(frame.command(), payload);
            if (response != null) {
                return response;
            }
        }
        return new Cy01Event(Cy01Event.Kind.UNKNOWN,
                String.format(Locale.ROOT, "Unknown command 0x%02X (%d payload bytes)",
                        frame.command(), payload.length));
    }

    /**
     * Unsolicited reports, all on opcode {@code 0x73}, discriminated by the
     * first payload byte.
     */
    private static Cy01Event unsolicitedReport(byte[] payload) {
        if (payload.length == 2
                && (payload[0] & 0xff) == 0x03
                && (payload[1] & 0xff) == 0x01) {
            return new Cy01Event(Cy01Event.Kind.MICROPHONE_STARTED, "Microphone stream started");
        }
        // A stop report followed the final captured audio frame.
        if (payload.length == 2
                && (payload[0] & 0xff) == 0x0a
                && (payload[1] & 0xff) == 0x01) {
            return new Cy01Event(Cy01Event.Kind.MICROPHONE_STOPPED, "Microphone stream stopped");
        }
        if (payload.length == 8
                && (payload[0] & 0xff) == 0x01) {
            return mediaCountsEvent(
                    Cy01FrameCodec.littleEndianUnsignedShort(payload, 1),
                    Cy01FrameCodec.littleEndianUnsignedShort(payload, 3),
                    Cy01FrameCodec.littleEndianUnsignedShort(payload, 5),
                    payload[7] & 0xff);
        }
        // Byte 2 is the photo id, not the constant 0F this was first read as:
        // ids 0F, 14 and 19 have been captured, and the same id returns in the
        // 0xFD fragment header, which is how a thumbnail fetch is tied to its
        // photo. Captured 6 September 2026.
        if (payload.length == 5
                && (payload[0] & 0xff) == 0x02
                && (payload[1] & 0xff) == 0x00
                && (payload[3] & 0xff) == 0x02
                && (payload[4] & 0xff) == 0x00) {
            int photoId = payload[2] & 0xff;
            return new Cy01Event(Cy01Event.Kind.RECOGNITION_PHOTO_READY,
                    String.format(Locale.ROOT,
                            "Recognition photo %d ready; thumbnail can be requested", photoId),
                    Map.of("photoId", photoId));
        }
        if (payload.length == 3
                && (payload[0] & 0xff) == 0x05) {
            return batteryEvent(payload[1] & 0xff, payload[2] & 0xff);
        }
        // This report appeared during both control use and Wi-Fi transfer. Keep its status code opaque.
        if (payload.length == 2
                && (payload[0] & 0xff) == 0x0b) {
            int code = payload[1] & 0xff;
            return new Cy01Event(Cy01Event.Kind.DEVICE_STATUS,
                    String.format(Locale.ROOT, "Device status report: code 0x%02X", code),
                    Map.of("code", code));
        }
        if (payload.length == 14
                && (payload[0] & 0xff) == 0x12
                && (payload[1] & 0xff) == 0x01
                && (payload[5] & 0xff) == 0x02
                && (payload[9] & 0xff) == 0x03) {
            return volumeEvent(payload[4] & 0xff, payload[8] & 0xff,
                    payload[12] & 0xff, payload[13] & 0xff);
        }
        return null;
    }

    /**
     * Responses to the four allow-listed read queries, every layout captured
     * in {@code fixtures/safe-query-responses.ndjson} on 6 September 2026.
     *
     * <p>Each response comes back on the opcode of its query and, except
     * battery, leads with the query's payload echoed back. Battery mirrors the
     * two data bytes of the unsolicited {@code 0x73 05} report; the volume
     * response body is byte-identical to that report's payload minus its
     * {@code 0x12} discriminator, then zero-padded; media counts echo
     * {@code 02 04} and carry the counts at the same offsets, then a byte
     * matching the unsolicited report's type followed by two zero bytes whose
     * meaning is unconfirmed; device info is a nine-byte header of
     * discriminator plus four little-endian 16-bit lengths, followed by the
     * concatenated ASCII strings. Shapes are matched exactly as captured —
     * one sample of each exists, so a future variation logs as UNKNOWN and
     * gets investigated rather than mis-decoded.
     */
    private static Cy01Event solicitedResponse(int command, byte[] payload) {
        if (command == 0x42 && payload.length == 2) {
            return batteryEvent(payload[0] & 0xff, payload[1] & 0xff);
        }
        if (command == 0x43 && payload.length >= 9 && (payload[0] & 0xff) == 0x00) {
            int firmwareLength = Cy01FrameCodec.littleEndianUnsignedShort(payload, 1);
            int hardwareLength = Cy01FrameCodec.littleEndianUnsignedShort(payload, 3);
            int wifiFirmwareLength = Cy01FrameCodec.littleEndianUnsignedShort(payload, 5);
            int wifiHardwareLength = Cy01FrameCodec.littleEndianUnsignedShort(payload, 7);
            int expectedLength = 9 + firmwareLength + hardwareLength
                    + wifiFirmwareLength + wifiHardwareLength;
            if (expectedLength != payload.length) {
                return null;
            }
            int offset = 9;
            String firmware = ascii(payload, offset, firmwareLength);
            offset += firmwareLength;
            String hardware = ascii(payload, offset, hardwareLength);
            offset += hardwareLength;
            String wifiFirmware = ascii(payload, offset, wifiFirmwareLength);
            offset += wifiFirmwareLength;
            String wifiHardware = ascii(payload, offset, wifiHardwareLength);
            return new Cy01Event(Cy01Event.Kind.DEVICE_INFO,
                    String.format(Locale.ROOT, "Device info: %s / %s / %s / %s",
                            firmware, hardware, wifiFirmware, wifiHardware),
                    Map.of(),
                    Map.of("mainFirmware", firmware, "hardware", hardware,
                            "wifiFirmware", wifiFirmware, "wifiHardware", wifiHardware));
        }
        if (command == 0x41 && payload.length == 11
                && (payload[0] & 0xff) == 0x02
                && (payload[1] & 0xff) == 0x04) {
            // Byte 8 is read as the report type because its value matched the
            // unsolicited report's type byte in the one capture; the two
            // trailing zero bytes are recorded in rawHex but not interpreted.
            return mediaCountsEvent(
                    Cy01FrameCodec.littleEndianUnsignedShort(payload, 2),
                    Cy01FrameCodec.littleEndianUnsignedShort(payload, 4),
                    Cy01FrameCodec.littleEndianUnsignedShort(payload, 6),
                    payload[8] & 0xff);
        }
        if (command == 0x51 && payload.length == 20
                && (payload[0] & 0xff) == 0x01
                && (payload[1] & 0xff) == 0x01
                && (payload[5] & 0xff) == 0x02
                && (payload[9] & 0xff) == 0x03) {
            return volumeEvent(payload[4] & 0xff, payload[8] & 0xff,
                    payload[12] & 0xff, payload[13] & 0xff);
        }
        return null;
    }

    private static Cy01Event batteryEvent(int percent, int charging) {
        return new Cy01Event(Cy01Event.Kind.BATTERY,
                String.format(Locale.ROOT, "Battery: %d%% (%s)", percent,
                        charging == 1 ? "charging" : "not charging"),
                Map.of("percent", percent, "charging", charging));
    }

    private static Cy01Event mediaCountsEvent(int photos, int videos, int recordings, int reportType) {
        return new Cy01Event(Cy01Event.Kind.MEDIA_COUNTS,
                String.format(Locale.ROOT, "Media counts: photos=%d, videos=%d, recordings=%d",
                        photos, videos, recordings),
                Map.of("photos", photos, "videos", videos, "recordings", recordings,
                        "reportType", reportType));
    }

    private static Cy01Event volumeEvent(int music, int call, int system, int activeMode) {
        return new Cy01Event(Cy01Event.Kind.VOLUME,
                String.format(Locale.ROOT, "Volume: music=%d, call=%d, system=%d, active mode=%d",
                        music, call, system, activeMode),
                Map.of("music", music, "call", call, "system", system,
                        "activeMode", activeMode));
    }

    private static String ascii(byte[] bytes, int offset, int length) {
        return new String(bytes, offset, length, StandardCharsets.US_ASCII);
    }
}
