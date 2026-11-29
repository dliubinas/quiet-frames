package com.cy01.protocol;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class Cy01NotificationDecoderTest {
    @Test
    public void invalidCrcBecomesMalformedResultWithoutThrowing() {
        Cy01NotificationDecoder.Result result = Cy01NotificationDecoder.decode(
                hex("BC 73 02 00 C1 80 03 01"));

        assertFalse(result.valid());
        assertTrue(result.summary().contains("CRC"));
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
