package com.cy01.link

import java.util.HexFormat

// The first two generated payloads in fixtures/microphone-burst-start-to-stop.ndjson.
internal val GENERATED_OPUS_PACKET: ByteArray = HexFormat.ofDelimiter(" ").parseHex(
    "4B 41 14 01 12 05 9D 7C 16 07 6C 7C 85 83 89 80 51 B9 0C 94",
) + ByteArray(20)

internal val SECOND_GENERATED_OPUS_PACKET: ByteArray = HexFormat.ofDelimiter(" ").parseHex(
    "4B 41 0A 0C 06 9E A6 70 26 A2 EA E9 42 30 3F 06 33 6C D2 66 E6 23 B1 F9 33 E8 C6 E1 E8 60",
) + ByteArray(10)
