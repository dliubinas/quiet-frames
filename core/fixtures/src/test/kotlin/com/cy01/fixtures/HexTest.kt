package com.cy01.fixtures

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HexTest {
    @Test
    fun decodesSpaceSeparatedUppercaseHex() {
        assertArrayEquals(
            byteArrayOf(0xBC.toByte(), 0x73, 0x02, 0x00, 0xC0.toByte(), 0x80.toByte(), 0x03, 0x01),
            Hex.decode("BC 73 02 00 C0 80 03 01"),
        )
    }

    @Test
    fun encodeIsTheInverseOfDecode() {
        val original = "BC 73 03 00 74 A1 05 32 00"
        assertEquals(original, Hex.encode(Hex.decode(original)))
    }

    @Test
    fun rejectsOddLengthInput() {
        assertThrows(IllegalArgumentException::class.java) { Hex.decode("BC7") }
    }
}
