package com.cy01.companion.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Check that capture indicators use the semantic palette tokens. ThemeContrastTest checks
 * the capture foreground/container contrast in light and dark.
 */
class VoiceCapturePaletteTest {
    private val source = File("src/main/kotlin/com/cy01/companion/voice/VoiceScreen.kt").readText()

    @Test fun `capture card uses the red pair and dot`() {
        val card = composableBody("CaptureIndicatorCard")
        assertAssignment(card, "containerColor", "captureContainer")
        assertAssignment(card, "contentColor", "capture")
        assertAssignment(card, "dotColor", "capture")
        assertTrue("The capture dot must draw with its semantic color",
            Regex("drawCircle\\(color\\s*=\\s*dotColor\\)").containsMatchIn(card))
        assertFalse("Capture must not share upload or primary colors",
            Regex("colors\\.upload|colorScheme\\.(?:on)?[Pp]rimary").containsMatchIn(card))
    }

    @Test fun `checked microphone switch uses the red pair`() {
        val mode = composableBody("VoiceModeCard")
        assertTrue("The checked switch represents capture state",
            Regex("checked\\s*=\\s*uiState\\.capturing").containsMatchIn(mode))
        assertAssignment(mode, "checkedThumbColor", "capture")
        assertAssignment(mode, "checkedTrackColor", "captureContainer")
        assertAssignment(mode, "checkedBorderColor", "capture")
    }

    private fun composableBody(name: String): String {
        val signature = "private fun $name("
        assertTrue("Missing capture indicator $name", source.contains(signature))
        return source.substringAfter(signature).substringBefore("@Composable")
    }

    private fun assertAssignment(body: String, parameter: String, token: String) {
        assertTrue("$parameter must use GlassesTheme.colors.$token",
            Regex("\\b$parameter\\s*=\\s*GlassesTheme\\.colors\\.$token\\b")
                .containsMatchIn(body))
    }
}
