package com.cy01.companion.connection

import com.cy01.companion.Cy01Application
import com.cy01.companion.voice.VoiceEngine
import com.cy01.companion.trace.LiveSessionNotes
import com.cy01.fixtures.FixtureGattLink
import com.cy01.fixtures.RecordedSession
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.session.Cy01SessionImpl
import com.cy01.data.settings.EncryptedApiKeyStore
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantState
import kotlinx.coroutines.flow.MutableStateFlow
import android.os.Looper
import org.robolectric.Shadows
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import java.io.File

/** Real Application composition with an empty key-store shadow; no physical Bluetooth, crypto or ASR claim. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Cy01Application::class, sdk = [35],
    shadows = [EmptyApiKeysShadow::class], instrumentedPackages = ["com.cy01.data.settings"])
class ProductionConnectionWiringTest {
    @Test
    fun `default Parakeet without a model blocks both capture entrypoints without storing a choice`() {
        val app = RuntimeEnvironment.getApplication() as Cy01Application
        val preferences = app.getSharedPreferences("voice-engine", android.content.Context.MODE_PRIVATE)
        assertNull(preferences.getString("active", null))
        assertEquals(VoiceEngine.PARAKEET, app.activeVoiceEngine.value)
        assertFalse(java.io.File(app.filesDir, "parakeet-model").exists())

        // Isolate the existing missing-model guard from unrelated encrypted-storage and
        // asynchronous startup checks; Robolectric does not validate native ASR or SQLCipher.
        Cy01Application::class.java.getDeclaredField("storageFailure").apply { isAccessible = true }.set(app, null)
        Cy01Application::class.java.getDeclaredField("modelsChecked").apply { isAccessible = true }.setBoolean(app, true)
        val guidance = "Import a Parakeet 110M model ZIP before recording"
        val preflight = Cy01Application::class.java.getDeclaredMethod("voiceStartupFailure").apply { isAccessible = true }
        assertEquals(guidance, preflight.invoke(app))

        app.requestVoiceMode(true)
        assertFalse(app.voiceMode.uiState.value.capturing)
        assertEquals(guidance, app.voiceMode.uiState.value.failure)
        app.voiceMode.setVoiceMode(true)
        assertFalse(app.voiceMode.uiState.value.capturing)
        assertEquals(guidance, app.voiceMode.uiState.value.failure)
        assertEquals(VoiceEngine.PARAKEET, app.activeVoiceEngine.value)
        assertNull(preferences.getString("active", null))
        assertNull(Shadows.shadowOf(app).nextStartedService)
    }

    @Test
    fun `application owns real idle session and hardware trace notes without auto connecting`() {
        val app = RuntimeEnvironment.getApplication() as Cy01Application
        assertTrue(app.session is Cy01SessionImpl)
        assertSame(app.session, app.connection.session)
        assertTrue(app.notes is LiveSessionNotes)
        assertFalse(app.connection.controls.value.requested)
        assertEquals(Cy01ConnectionState.Idle, app.session.state.value)
        assertNull(app.session.telemetry.value.batteryPercent)
        assertFalse(app.visionSettings.enabled.value)
        app.visionPipeline.handlePhotoCaptureIntent(25)
        assertTrue(app.visionPipeline.state.value is com.cy01.companion.vision.VisionNarrationState.Failed)
    }

    @Test
    fun `new hardware trace records the installed app version`() {
        val app = RuntimeEnvironment.getApplication() as Cy01Application
        val packageInfo = Shadows.shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName)
        packageInfo.versionName = "9.8.7"
        val file = File(app.cacheDir, "version-trace.ndjson")
        val transport = FixtureGattLink.fromResource("fixtures/safe-query-responses.ndjson")
        (app.notes as LiveSessionNotes).record(transport, file, app.hardwareTraceInfo("version-test")).close()

        assertEquals("9.8.7", RecordedSession.parse(file.readText()).meta.app)
    }

    @Test
    fun `application pipeline observes assistant settings consent withdrawal`() {
        val app = RuntimeEnvironment.getApplication() as Cy01Application
        assertTrue(app.assistantSettings.enable("test-key", "test-model").isSuccess)
        val stateField = AssistantPipeline::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = stateField.get(app.assistantPipeline) as MutableStateFlow<AssistantState>
        state.value = AssistantState.Thinking("private prompt")

        app.assistantSettings.disable()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(app.assistantPipeline.state.value is AssistantState.Failed)
        assertTrue((app.assistantPipeline.state.value as AssistantState.Failed).reason.contains("turned off"))
    }
}

/** Robolectric has no AndroidKeyStore provider. Keep this substitution confined to the test. */
@Implements(value = EncryptedApiKeyStore::class, isInAndroidSdk = false)
class EmptyApiKeysShadow {
    companion object { private val keys = mutableMapOf<String, String>() }
    @Implementation fun get(provider: String): String? = keys[provider]
    @Implementation fun put(provider: String, key: String) { keys[provider] = key }
}
