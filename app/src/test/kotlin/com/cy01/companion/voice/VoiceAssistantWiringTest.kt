package com.cy01.companion.voice

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source-level UI guards until the app has a Compose UI test runner. */
class VoiceAssistantWiringTest {
    private fun source(name: String) = File("src/main/kotlin/com/cy01/companion/$name").readText()

    @Test fun `voice settings disclose transcript upload and enable assistant consent`() {
        val controls = source("assistant/AssistantControls.kt")
        // The disclosure names the selected vendor. CloudProviderSettingsTest pins
        // its text for each one. Here, only that the dialog renders it.
        assertTrue(controls.contains("transcripts are sent to \${provider.displayName}"))
        assertTrue(controls.contains("Text(assistantDisclosure(provider))"))
        assertTrue(controls.contains("settings.enable(key, model)"))
        assertTrue(controls.contains("settings.disable()"))
        assertTrue(source("voice/VoiceScreen.kt").contains("AssistantControls(assistantSettings)"))
        assertTrue(source("voice/VoiceRoute.kt").contains("assistantSettings = settings"))
        assertTrue(source("navigation/Cy01NavHost.kt").contains("settings = assistantSettings"))
        assertTrue(source("Cy01App.kt").contains("assistantSettings = assistantSettings"))
        assertTrue(source("MainActivity.kt").contains("assistantSettings = app.assistantSettings"))
    }

    @Test fun `voice screen renders persisted prompts and replies`() {
        val screen = source("voice/VoiceScreen.kt")
        assertTrue(screen.contains("items(assistantTurns"))
        assertTrue(screen.contains("turn.prompt"))
        assertTrue(screen.contains("turn.responseText"))
        assertTrue(source("Cy01Application.kt").contains("assistantTurnDao().observeAll().collect"))
        assertTrue(source("voice/VoiceRoute.kt").contains("assistantTurns = turns"))
        assertTrue(source("navigation/Cy01NavHost.kt").contains("assistantTurns = assistantTurns"))
        assertTrue(source("Cy01App.kt").contains("assistantTurns = assistantTurns"))
        assertTrue(source("MainActivity.kt").contains("assistantTurns = app.assistantTurns"))
    }

    @Test fun `application sends disconnect to assistant cancellation`() {
        val application = source("Cy01Application.kt")
        assertTrue(application.contains("assistantPipeline.cancel(\"Glasses disconnected\")"))
    }
}
