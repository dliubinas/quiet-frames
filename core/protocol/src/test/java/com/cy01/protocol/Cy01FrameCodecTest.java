package com.cy01.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class Cy01FrameCodecTest {
    @Test
    public void capturedMicrophoneStartFrameDecodes() {
        byte[] packet = hex("BC 73 02 00 C0 80 03 01");

        Cy01Frame frame = Cy01FrameCodec.decode(packet);

        assertEquals(0x73, frame.command());
        assertArrayEquals(hex("03 01"), frame.payload());
    }

    @Test
    public void microphoneStartPayloadEncodesToCapturedFrame() {
        byte[] packet = Cy01FrameCodec.encode(0x73, hex("03 01"));

        assertArrayEquals(hex("BC 73 02 00 C0 80 03 01"), packet);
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
