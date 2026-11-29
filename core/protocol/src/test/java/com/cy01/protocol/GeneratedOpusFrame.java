package com.cy01.protocol;

import java.util.Arrays;
import java.util.HexFormat;

/** The first generated microphone notification, including its wire header and Opus padding. */
final class GeneratedOpusFrame {
    private GeneratedOpusFrame() {}

    static byte[] packet() {
        byte[] unpadded = HexFormat.ofDelimiter(" ").parseHex(
                "BC 59 28 00 3F 4A 4B 41 14 01 12 05 9D 7C 16 07 6C 7C 85 83 89 80 51 B9 0C 94");
        return Arrays.copyOf(unpadded, 46);
    }
}
