package com.cy01.protocol;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public final class Cy01ReplayTest {
    @Test
    public void replaysSampleEventsAndAggregatesOpusFrames() {
        List<String> summaries = Cy01Replay.summarize(List.of(
                hex("BC 73 03 00 74 A1 05 32 00"),
                GeneratedOpusFrame.packet(),
                GeneratedOpusFrame.packet(),
                hex("BC 73 02 00 C1 80 03 01")));

        assertEquals(List.of(
                "Battery: 50% (not charging)",
                "Malformed CY01 packet: CRC mismatch",
                "Microphone Opus stream: frames=2, bytes=80"), summaries);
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
