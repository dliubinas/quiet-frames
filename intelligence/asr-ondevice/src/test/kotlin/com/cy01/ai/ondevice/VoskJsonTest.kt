package com.cy01.ai.ondevice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoskJsonTest {

    @Test
    fun `extracts text field from a full result`() {
        val json = """{
  "result" : [{"conf": 1.0, "start": 0.0, "end": 0.5, "word": "hello"}],
  "text" : "hello world"
}"""
        assertEquals("hello world", extractVoskText(json))
    }

    @Test
    fun `extracts partial field`() {
        assertEquals("hel", extractVoskPartial("""{"partial" : "hel"}"""))
    }

    @Test
    fun `missing field yields empty string`() {
        assertEquals("", extractVoskText("""{"partial" : "hel"}"""))
        assertEquals("", extractVoskPartial("""{"text" : "hello"}"""))
    }

    @Test
    fun `empty text field yields empty string, not a crash`() {
        assertEquals("", extractVoskText("""{"text" : ""}"""))
    }

    @Test
    fun `unescapes quotes and backslashes inside the value`() {
        assertEquals(
            """say "hi" \ ok""",
            extractVoskText("""{"text" : "say \"hi\" \\ ok"}"""),
        )
    }

    @Test
    fun `tolerates compact json with no spaces`() {
        assertEquals("hi", extractVoskText("""{"text":"hi"}"""))
    }
}
