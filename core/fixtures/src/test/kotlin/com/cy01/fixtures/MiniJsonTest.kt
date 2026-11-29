package com.cy01.fixtures

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MiniJsonTest {
    @Test
    fun parsesFlatObjectWithMixedTypes() {
        val result = MiniJson.parseObject(
            """{"t":1234,"kind":"notify","valid":true,"note":null}"""
        )

        assertEquals(1234L, result["t"])
        assertEquals("notify", result["kind"])
        assertEquals(true, result["valid"])
        assertNull(result["note"])
    }

    @Test
    fun parsesOneLevelNestedObjects() {
        val result = MiniJson.parseObject(
            """{"device":{"name":"CY 01_0000","fw":"1.00.00_00000"}}"""
        )

        @Suppress("UNCHECKED_CAST")
        val device = result["device"] as Map<String, Any?>
        assertEquals("CY 01_0000", device["name"])
        assertEquals("1.00.00_00000", device["fw"])
    }

    @Test
    fun parsesEscapedCharactersInStrings() {
        val result = MiniJson.parseObject(""" {"text":"line one\nline \"two\""} """)

        assertEquals("line one\nline \"two\"", result["text"])
    }

    @Test
    fun parsesNegativeAndDecimalNumbers() {
        val result = MiniJson.parseObject("""{"a":-5,"b":2.5}""")

        assertEquals(-5L, result["a"])
        assertEquals(2.5, result["b"])
    }

    @Test
    fun escapeRoundTripsThroughParseString() {
        val original = "line one\nline \"two\"\twith\\backslash"

        val escaped = MiniJson.escape(original)
        val result = MiniJson.parseObject("""{"text":"$escaped"}""")

        assertEquals(original, result["text"])
    }

    @Test
    fun escapePassesThroughOrdinaryText() {
        assertEquals("pressed top button once", MiniJson.escape("pressed top button once"))
    }

    @Test
    fun rejectsTrailingContentAfterTheObject() {
        assertThrows(IllegalArgumentException::class.java) {
            MiniJson.parseObject("""{"a":1} garbage""")
        }
    }

    @Test
    fun rejectsMalformedObjects() {
        assertThrows(IllegalArgumentException::class.java) {
            MiniJson.parseObject("""{"a":1,}""")
        }
    }
}
