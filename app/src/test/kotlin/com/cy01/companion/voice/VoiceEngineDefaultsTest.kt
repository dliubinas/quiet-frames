package com.cy01.companion.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceEngineDefaultsTest {
    @Test fun `missing preference defaults to Parakeet`() {
        assertEquals(VoiceEngine.PARAKEET, resolveDefaultVoiceEngine(null))
    }

    @Test fun `stored Vosk choice is preserved`() {
        assertEquals(VoiceEngine.VOSK, resolveDefaultVoiceEngine("VOSK"))
    }

    @Test fun `stored Parakeet choice is preserved`() {
        assertEquals(VoiceEngine.PARAKEET, resolveDefaultVoiceEngine("PARAKEET"))
    }

    @Test fun `unrecognised preference defaults to Parakeet`() {
        assertEquals(VoiceEngine.PARAKEET, resolveDefaultVoiceEngine("bogus"))
    }
}
