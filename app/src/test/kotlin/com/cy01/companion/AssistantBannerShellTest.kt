package com.cy01.companion

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.OnBackPressedDispatcher
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.protocol.Cy01FrameCodec
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.cy01.ai.ImageUnderstanding
import com.cy01.ai.LlmCapabilities
import com.cy01.ai.LlmDelta
import com.cy01.ai.LlmRequest
import com.cy01.ai.LlmResponse
import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.TextGenerator
import com.cy01.ai.VisionResponse
import com.cy01.ai.VoiceSpec
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantState
import com.cy01.companion.connection.GlassesConnectionController
import com.cy01.companion.fake.FakeCy01Session
import com.cy01.companion.fake.FakeMicrophoneSource
import com.cy01.companion.fake.FakeSpeechRecognizer
import com.cy01.companion.media.DeletionResultStore
import com.cy01.companion.media.DeletionTestController
import com.cy01.companion.media.OnePhotoImportController
import com.cy01.companion.trace.LiveSessionNotes
import com.cy01.companion.vision.VisionNarrationPipeline
import com.cy01.companion.vision.VisionSettings
import com.cy01.companion.voice.VoiceModeController
import com.cy01.data.settings.ApiKeyStore
import com.cy01.link.GattLink
import com.cy01.link.WriteResult
import com.cy01.link.Cy01Telemetry
import com.cy01.link.DefaultGestureRouter
import com.cy01.link.MediaSyncCoordinator
import com.cy01.link.MediaSyncService
import com.cy01.link.RemoteMediaItem
import com.cy01.link.SpeakerSink
import com.cy01.link.TransferSession
import com.cy01.link.media.P2pDiagnosticProgress
import com.cy01.link.media.P2pDiagnosticReport
import com.cy01.link.media.P2pNetworkCheck
import com.cy01.link.transfer.DeletionTriggerResult
import com.cy01.model.ImageRef
import com.cy01.model.PcmChunk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.URI

/**
 * Checks that the assistant upload banner is displayed on every destination while
 * a transcript is with the provider.
 *
 * This composes the real [Cy01App] shell under Robolectric, with the real [Cy01NavHost] and the
 * real screens for all four tabs, then walks the bottom bar. Every collaborator is an offline
 * fake: no Bluetooth, no microphone, no provider call. The pipeline is held in
 * [AssistantState.Thinking] by a provider that never answers.
 *
 * What it does not cover: pixels. Robolectric lays out and reports the semantics tree, so
 * "displayed" means the banner node is laid out, attached and inside the window bounds; it says
 * nothing about colour, GPU z-order or clipping on a physical device.
 *
 * The screen is phone-sized (411x914 dp). Robolectric's default is small enough that the shell's
 * header leaves a lazy screen room for only its first item, and each destination is identified
 * by a heading from its first section.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w411dp-h914dp")
class AssistantBannerShellTest {

    private val compose = createComposeRule()

    /**
     * The compose rule launches an empty [ComponentActivity]. `ui-test-manifest` would declare it,
     * but as a `testImplementation` its manifest is not merged into the one Robolectric reads,
     * and as a `debugImplementation` it would add a test-only activity to the debug APK the owner
     * installs. Registering it with Robolectric's package manager keeps it out of every APK.
     */
    private val hostActivity = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(
                ActivityInfo().apply {
                    name = ComponentActivity::class.java.name
                    packageName = app.packageName
                },
            )
        }
    }

    @get:Rule val rules: RuleChain = RuleChain.outerRule(hostActivity).around(compose)
    @get:Rule val storage = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After fun tearDown() = scope.cancel()

    @Test
    fun `assistant upload banner renders on every destination while thinking`() {
        val pipeline = AssistantPipeline(textGenerator = NeverAnswers, scope = scope)
        pipeline.ask("a question that is still with the provider")
        assertEquals(AssistantState.Thinking("a question that is still with the provider"), pipeline.state.value)

        compose.setContent(shell(pipeline))

        val indicator = string(R.string.assistant_cloud_indicator)
        for ((tab, screenMarker) in destinations) {
            val label = string(tab)
            compose.onNode(hasText(label) and isSelectable()).performClick()
            compose.waitForIdle()

            compose.onNode(hasText(label) and isSelectable()).assertIsSelected()
            // The destination's own screen is composed under the banner, not just the tab selected.
            assertTrue(
                "Expected the ${label} screen to be showing",
                compose.onAllNodesWithText(screenMarker).fetchSemanticsNodes().isNotEmpty(),
            )
            // Exactly one: the shell's banner, not some screen's own copy of the text.
            compose.onAllNodesWithText(indicator).assertCountEquals(1)
            compose.onNodeWithText(indicator).assertIsDisplayed()
            assertChrome()
        }
    }

    /** The control for the test above: the same walk with no upload in flight finds no banner. */
    @Test
    fun `no assistant banner on any destination while idle`() {
        val pipeline = AssistantPipeline(textGenerator = NeverAnswers, scope = scope)

        compose.setContent(shell(pipeline))

        val indicator = string(R.string.assistant_cloud_indicator)
        for ((tab, _) in destinations) {
            compose.onNode(hasText(string(tab)) and isSelectable()).performClick()
            compose.waitForIdle()
            compose.onAllNodesWithText(indicator).assertCountEquals(0)
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h500dp")
    fun `scrolled Ask content stays below the assistant banner`() {
        val pipeline = AssistantPipeline(textGenerator = NeverAnswers, scope = scope)
        pipeline.ask("a question that is still with the provider")
        compose.setContent(shell(pipeline))
        compose.onNode(hasText(string(R.string.nav_ask)) and isSelectable()).performClick()
        compose.waitForIdle()

        val banner = compose.onNodeWithText(string(R.string.assistant_cloud_indicator))
        banner.assertIsDisplayed()
        val bannerBottom = banner.fetchSemanticsNode().boundsInRoot.bottom
        val navHost = compose.onNodeWithTag("shellNavHost")
        val hostBounds = navHost.fetchSemanticsNode().boundsInRoot
        assertTrue("NavHost begins below the cloud banner: $hostBounds vs $bannerBottom",
            hostBounds.top >= bannerBottom)
        assertTrue("NavHost has room for the scrollable Voice screen: $hostBounds",
            hostBounds.height > 0f)

        val voiceList = compose.onNode(hasScrollAction())
        val scrollBefore = voiceList.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        voiceList.performTouchInput { swipeUp() }
        compose.waitForIdle()
        val scrollAfter = voiceList.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue("The Voice list should scroll on a short screen: $scrollBefore -> $scrollAfter",
            scrollAfter > scrollBefore)
        banner.assertIsDisplayed()
        val scrolledHostBounds = navHost.fetchSemanticsNode().boundsInRoot
        val scrolledVoiceBounds = voiceList.fetchSemanticsNode().boundsInRoot
        assertTrue("Scrolling must leave the host below the banner: $scrolledHostBounds vs $bannerBottom",
            scrolledHostBounds.top >= bannerBottom)
        assertTrue("Scrolled Voice viewport starts below the banner: $scrolledVoiceBounds vs $bannerBottom",
            scrolledVoiceBounds.top >= bannerBottom)
        assertTrue("Scrolled Voice viewport stays inside the NavHost: $scrolledVoiceBounds vs $scrolledHostBounds",
            scrolledVoiceBounds.bottom <= scrolledHostBounds.bottom)
    }

    private lateinit var shellConnection: GlassesConnectionController
    private var linkClosed = false
    private var syntheticWrites = 0
    private lateinit var shellSession: FakeCy01Session
    private lateinit var shellVision: VisionNarrationPipeline
    private lateinit var shellAsk: com.cy01.companion.ask.AskController
    private lateinit var shellAssistantSettings: AssistantSettings
    private lateinit var shellVisionSettings: VisionSettings
    private lateinit var shellView: android.view.View
    private var shellDensity = 1f
    private var back: OnBackPressedDispatcher? = null

    private fun assertChrome() {
        compose.onNodeWithTag("shellStatus").assertIsDisplayed()
        compose.onNode(hasText("Stop") and hasAnyAncestor(hasTestTag("shellStop"))).assertIsDisplayed()
        val host = compose.onNodeWithTag("shellNavHost").fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithTag("shellStatus").fetchSemanticsNode().boundsInRoot
        val footer = compose.onNodeWithTag("shellStop").fetchSemanticsNode().boundsInRoot
        assertTrue(host.top >= status.bottom)
        assertTrue(host.bottom <= footer.top)
    }

    private fun assertSheetBounds() {
        assertChrome()
        val sheet = compose.onNodeWithTag("contentSheet").fetchSemanticsNode().boundsInRoot
        val host = compose.onNodeWithTag("shellNavHost").fetchSemanticsNode().boundsInRoot
        assertTrue("Sheet is inside viewport: $sheet vs $host", sheet.top >= host.top && sheet.bottom <= host.bottom)
    }

    private fun openLab() {
        compose.onNode(hasText(string(R.string.nav_glasses)) and isSelectable()).performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("App settings"))
        compose.onNodeWithText("App settings").performClick()
        compose.onNodeWithText("Open Lab").assertDoesNotExist()
        compose.onNodeWithText("Developer tools").performClick()
        compose.onNodeWithText("Enable developer tools").performClick()
        compose.onNodeWithText("Back to App settings").performClick()
        compose.onNodeWithText("Open Lab").performClick()
    }

    @Test @Config(qualifiers = "w411dp-h500dp")
    fun `Glasses inventory and voice details remain reachable at large text with phone Stop visible`() {
        compose.setContent(shell(AssistantPipeline(NeverAnswers, scope), fontScale = 1.5f))
        compose.onNode(hasText(string(R.string.nav_glasses)) and isSelectable()).performClick()
        for (text in listOf("Choose glasses", "Microphone: Not checked", "Sound: Not checked",
            "Photos: Unknown", "Videos: Unknown", "Audio recordings: Unknown", "Voice setup")) {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
            compose.onNodeWithText(text).assertExists()
            assertChrome()
        }
        compose.onNodeWithText("Voice setup").performClick()
        for (text in listOf("Active engine: Parakeet 110M", "Import Parakeet 110M model ZIP", "Recognition details")) {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
            compose.onNodeWithText(text).assertExists()
            assertChrome()
        }
        compose.onNodeWithText("Recognition details").performClick()
        assertSheetBounds()
        compose.onNodeWithText("Parakeet uses Silero VAD:", substring = true).assertExists()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Back to Glasses").performScrollTo().performClick()
        for (text in listOf("Privacy and settings", "Play a test answer", "Short mic test", "Help", "App settings")) {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
            compose.onNodeWithText(text).assertExists()
            assertChrome()
        }
        assertEquals(0, syntheticWrites)
    }

    @Test fun `text and image sheets mask discard and never prefill stored keys with independent consent`() {
        val savedKeys = object : ApiKeyStore {
            private val values = mutableMapOf<String, String>()
            override fun get(provider: String) = values[provider]
            override fun put(provider: String, key: String) { values[provider] = key }
            override fun remove(provider: String) { values.remove(provider) }
        }
        compose.setContent(shell(AssistantPipeline(NeverAnswers, scope), keys = savedKeys))
        compose.runOnIdle {
            assertTrue(!shellAssistantSettings.enabled.value)
            assertTrue(!shellVisionSettings.enabled.value)
            assertTrue(shellAssistantSettings.enable("saved-text-key", "text-model").isSuccess)
        }
        assertTrue(!shellVisionSettings.enabled.value)
        compose.onNodeWithText("Settings").performClick()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Allow automatic photo description")).performClick()
        assertTrue(!shellVisionSettings.enabled.value)
        assertTrue(shellAssistantSettings.enabled.value)
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Assistant: enabled", substring = true).performClick()
        compose.onAllNodesWithText("saved-text-key").assertCountEquals(0)
        compose.onNodeWithText("Anthropic API key (blank keeps saved key)").performTextInput("draft-text-key")
        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertExists()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Vision: off", substring = true).performClick()
        compose.onNodeWithText("Anthropic API key (blank keeps saved key)").performTextInput("draft-image-key")
        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertExists()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Vision: off", substring = true).performClick()
        compose.onAllNodesWithText("draft-image-key").assertCountEquals(0)
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Assistant: enabled", substring = true).performClick()
        compose.onAllNodesWithText("draft-text-key").assertCountEquals(0)
        compose.onNodeWithText("Close").performClick()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Allow text asks")).performClick()
        assertTrue(!shellAssistantSettings.enabled.value)
        assertTrue(!shellVisionSettings.enabled.value)
    }

    @Test fun `status capture upload and Stop persist in Lab and all old surfaces`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("explicit pending question")
        compose.setContent(shell(pipeline, capture = true))
        for ((tab, _) in destinations) {
            compose.onNode(hasText(string(tab)) and isSelectable()).performClick()
            assertChrome()
            compose.onNodeWithText("Microphone active · on-phone recognition").assertIsDisplayed()
            compose.onNodeWithText(string(R.string.assistant_cloud_indicator)).assertIsDisplayed()
        }
        openLab()
        for (label in listOf("Device hub detail", "Voice and transcription", "Media and session experiments", "Diagnostics and P2P check")) {
            compose.onNodeWithText(label).performScrollTo().performClick()
            assertChrome()
            compose.onNode(hasText(string(R.string.nav_glasses)) and isSelectable()).assertIsSelected()
            compose.onNodeWithText("Microphone active · on-phone recognition").assertIsDisplayed()
            compose.onNodeWithText(string(R.string.assistant_cloud_indicator)).assertIsDisplayed()
            if (label == "Media and session experiments") {
                compose.onNode(hasScrollAction()).performScrollToNode(hasText("Early feature"))
                compose.onNodeWithText("Early feature").assertIsDisplayed()
                compose.onNodeWithText("Any media on the glasses may be cleared.", substring = true).assertIsDisplayed()
            }
            compose.onNodeWithText("Back to Lab").performClick()
        }
    }

    @Test fun `provider dialogs and picker stay between status and Stop and discard key drafts`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("explicit pending question")
        compose.setContent(shell(pipeline, capture = true))
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Assistant: off", substring = true).performClick()
        assertSheetBounds()
        compose.onNodeWithText("Anthropic").assertIsDisplayed()
        compose.onNodeWithText("OpenAI").assertIsDisplayed()
        compose.onNodeWithText("OpenRouter").assertIsDisplayed()
        compose.onNodeWithText("Privacy and providers").assertDoesNotExist()
        repeat(16) {
            compose.onNodeWithTag("contentSheet").performKeyInput { pressKey(Key.Tab) }
            compose.onNode(isFocused() and hasAnyAncestor(hasTestTag("contentSheet"))).assertExists()
        }
        compose.onNodeWithText("Anthropic API key (blank keeps saved key)").performTextInput("transient-test-key")
        compose.runOnIdle { back!!.onBackPressed() }
        compose.onNodeWithTag("contentSheet").assertDoesNotExist()
        compose.onNodeWithText("Assistant: off", substring = true).performClick()
        compose.onAllNodesWithText("transient-test-key").assertCountEquals(0)
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Vision: off", substring = true).performClick()
        assertSheetBounds()
        compose.onNodeWithText("Close").performClick()
        assertChrome()
        assertTrue(pipeline.state.value is AssistantState.Thinking)
    }

    @Test fun `preview is a card on Ask and a bounded sheet on other tabs`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("explicit pending question")
        compose.setContent(shell(pipeline, capture = true))
        compose.runOnIdle {
            shellVision.armLocalPreview()
            shellVision.handlePhotoCaptureIntent(4)
            assertTrue(shellSession.tryEmitThumbnailFrame(fragment(4)))
        }
        for ((tab, _) in destinations) {
            compose.onNode(hasText(string(tab)) and isSelectable()).performClick()
            if (tab == R.string.nav_ask) {
                compose.onNodeWithTag("contentSheet").assertDoesNotExist()
                compose.onNodeWithTag("askScreen").performScrollToNode(hasText("Local photo preview"))
                compose.onNodeWithText("Local photo preview").assertIsDisplayed()
                assertChrome()
            } else assertSheetBounds()
        }
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithTag("contentSheet").assertDoesNotExist()
        assertChrome()
    }

    @Test @Config(qualifiers = "w411dp-h500dp")
    fun `large text leaves a clipped scrolling viewport and visible Stop`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("explicit pending question")
        compose.setContent(shell(pipeline, fontScale = 1.5f))
        assertChrome()
        val host = compose.onNodeWithTag("shellNavHost").fetchSemanticsNode().boundsInRoot
        assertTrue(host.height > 0f)
        compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        assertChrome()
    }

    @Test @Config(qualifiers = "w411dp-h500dp")
    fun `IME with large font keeps capture upload Stop and settings sheet bounded`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("explicit pending question")
        compose.setContent(shell(pipeline, capture = true, fontScale = 1.5f))
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Assistant: off", substring = true).performClick()
        compose.runOnIdle {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(),
                    androidx.core.graphics.Insets.of(0, 0, 0, (200 * shellDensity).toInt()))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true).build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(shellView, insets)
        }
        assertSheetBounds()
        compose.onNodeWithText("Microphone active · on-phone recognition").assertIsDisplayed()
        compose.onNodeWithText(string(R.string.assistant_cloud_indicator)).assertIsDisplayed()
        val host = compose.onNodeWithTag("shellNavHost").fetchSemanticsNode().boundsInRoot
        assertTrue("IME leaves content space: $host", host.height > 0)
        compose.onNodeWithText("Close").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        assertChrome()
    }

    @Test fun `concurrent image and text uploads retain their providers across tabs Lab and a sheet`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.providerName = { "OpenRouter" }
        pipeline.ask("explicit pending question")
        pipeline.providerName = { "new text provider" }
        compose.setContent(shell(pipeline, capture = true, cloudVision = true))
        compose.runOnIdle {
            shellVision.providerName = { "OpenAI" }
            shellVision.handlePhotoCaptureIntent(7)
            assertTrue(shellSession.tryEmitThumbnailFrame(fragment(7)))
            shellVision.providerName = { "new image provider" }
        }
        fun assertUploads() {
            assertChrome()
            compose.onNodeWithText(string(R.string.assistant_cloud_indicator)).assertIsDisplayed()
            compose.onNodeWithText(string(R.string.vision_cloud_indicator)).assertIsDisplayed()
            compose.onNodeWithText("OpenRouter").assertIsDisplayed()
            compose.onNodeWithText("OpenAI").assertIsDisplayed()
        }
        for ((tab, _) in destinations) {
            compose.onNode(hasText(string(tab)) and isSelectable()).performClick()
            assertUploads()
        }
        openLab()
        assertUploads()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Assistant: off", substring = true).performClick()
        assertSheetBounds()
        compose.onNodeWithText(string(R.string.assistant_cloud_indicator)).assertIsDisplayed()
        compose.onNodeWithText(string(R.string.vision_cloud_indicator)).assertIsDisplayed()
    }

    @Test fun `Stop leaves BLE microphone reception connected until explicit Disconnect`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        compose.setContent(shell(pipeline, capture = true, ble = true))
        compose.onNodeWithText("Glasses microphone active").assertIsDisplayed()
        compose.onNodeWithText("Microphone active · on-phone recognition").assertIsDisplayed()
        compose.onNode(hasText("Stop") and hasAnyAncestor(hasTestTag("shellStop"))).performClick()
        compose.waitForIdle()
        assertTrue(shellConnection.controls.value.bleCapturing)
        assertTrue(shellConnection.controls.value.requested)
        assertTrue(!linkClosed)
        assertEquals(0, syntheticWrites)
        compose.onNodeWithText("Disconnect to stop receiving").performClick()
        compose.waitForIdle()
        assertTrue(linkClosed)
        assertTrue(!shellConnection.controls.value.bleCapturing)
        assertEquals(0, syntheticWrites)
    }

    @Test fun `settings Back returns to Glasses without stopping active work`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("explicit pending question")
        compose.setContent(shell(pipeline))
        compose.onNodeWithText("Settings").performClick()
        compose.runOnIdle { back!!.onBackPressed() }
        compose.onNodeWithText("Choose glasses").assertIsDisplayed()
        compose.onNode(hasText(string(R.string.nav_glasses)) and isSelectable()).assertIsSelected()
        assertTrue(pipeline.state.value is AssistantState.Thinking)
        assertChrome()
    }

    @Test fun `Ask review navigation and replay only send on the explicit Ask tap`() {
        var requests = 0
        val pipeline = AssistantPipeline(object : TextGenerator {
            override val capabilities = LlmCapabilities(false, false, 1024)
            override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
            override suspend fun complete(request: LlmRequest): LlmResponse {
                requests++
                assertEquals("checked question", request.messages.last().content)
                return LlmResponse("readable answer", com.cy01.ai.AiProvenance("offline-provider", "offline-model", 0,
                    com.cy01.model.Residency.CLOUD_ALLOWED))
            }
        }, scope)
        compose.setContent(shell(pipeline))
        compose.onNodeWithText("Start listening").performClick()
        assertEquals(0, requests)
        compose.onNodeWithText("Finish and check words").performClick()
        compose.onNodeWithTag("askScreen").performScrollToNode(hasTestTag("checkedQuestion"))
        compose.onNodeWithTag("checkedQuestion").performTextInput("checked question")
        assertEquals(0, requests)
        for (tab in listOf(R.string.nav_library, R.string.nav_glasses, R.string.nav_ask)) {
            compose.onNode(hasText(string(tab)) and isSelectable()).performClick()
            assertEquals(0, requests)
        }
        compose.onNodeWithTag("askAction").assertIsDisplayed()
        // The dock is independent of the scrolling conversation.
        compose.onNode(hasText("Ask") and androidx.compose.ui.test.hasClickAction() and !isSelectable()).performClick()
        compose.waitForIdle()
        assertEquals(1, requests)
        compose.onNodeWithTag("askScreen").performScrollToNode(hasText("Replay locally"))
        compose.onNodeWithText("Replay locally").performClick()
        compose.waitForIdle()
        assertEquals(1, requests)
        assertEquals(1, shellAsk.state.value.turns.size)
        assertEquals(com.cy01.companion.assistant.AnswerSave.NotSaved, shellAsk.state.value.turns.single().answer!!.save)
        compose.onNodeWithText("Not saved", substring = true).assertExists()
    }

    @Test fun `leaving Lab and pressing Stop do not cancel its P2P check`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        var running = false
        var canceled = false
        val diagnostic = object : P2pNetworkCheck {
            override suspend fun run(onProgress: (P2pDiagnosticProgress) -> Unit): P2pDiagnosticReport {
                running = true
                try { awaitCancellation() } finally { canceled = true }
            }
            override fun releaseDwell() = Unit
        }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        compose.setContent(shell(pipeline, p2p = diagnostic))
        openLab()
        compose.onNodeWithText("Diagnostics and P2P check").performScrollTo().performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(string(R.string.diag_p2p_run)))
        compose.onNodeWithText(string(R.string.diag_p2p_run)).performClick()
        compose.waitForIdle()
        assertTrue(running)
        compose.onNodeWithText("Back to Lab").performClick()
        compose.onNode(hasText(string(R.string.nav_ask)) and isSelectable()).performClick()
        compose.waitForIdle()
        assertTrue(!canceled)
        compose.onNodeWithText("Stop can't interrupt it safely", substring = true).assertIsDisplayed()
        compose.onNode(hasText("Stop") and hasAnyAncestor(hasTestTag("shellStop"))).assertIsNotEnabled()
    }

    @Test @Config(qualifiers = "w320dp-h568dp")
    fun `fixed action remains reachable through listening review IME sending and Stop`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        compose.setContent(shell(pipeline))
        fun assertDock() {
            compose.onNodeWithTag("askAction").assertIsDisplayed()
            val action = compose.onNodeWithTag("askAction").fetchSemanticsNode().boundsInRoot
            val footer = compose.onNodeWithTag("shellStop").fetchSemanticsNode().boundsInRoot
            val host = compose.onNodeWithTag("shellNavHost").fetchSemanticsNode().boundsInRoot
            assertTrue("Action above Stop: $action vs $footer", action.bottom <= footer.top)
            assertTrue("Action outside scrolling content: $action vs $host", action.top >= host.bottom)
            assertTrue(action.height >= 48 * shellDensity)
        }
        assertDock()
        compose.onNodeWithTag("askAction").performClick()
        compose.onNodeWithText("Finish and check words").assertIsDisplayed()
        compose.onNodeWithTag("askScreen").performScrollToNode(hasText(string(R.string.ux_photo)))
        assertDock()
        compose.onNodeWithTag("askAction").performClick()
        compose.onNodeWithTag("askAction").assertIsNotEnabled()
        compose.onNodeWithTag("askScreen").performScrollToNode(hasTestTag("checkedQuestion"))
        compose.onNodeWithTag("checkedQuestion").performTextInput("a checked question")
        compose.runOnIdle {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(),
                    androidx.core.graphics.Insets.of(0, 0, 0, (180 * shellDensity).toInt()))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true).build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(shellView, insets)
        }
        assertDock()
        compose.onNodeWithTag("askAction").performClick()
        compose.onNodeWithText("Waiting for answer…").assertIsDisplayed()
        compose.onNodeWithTag("askAction").assertIsNotEnabled()
        assertDock()
        compose.onNode(hasText("Stop") and hasAnyAncestor(hasTestTag("shellStop"))).performClick()
        compose.waitForIdle()
        assertTrue(pipeline.state.value !is AssistantState.Thinking)
        assertDock()
        assertEquals(0, syntheticWrites)
    }

    @Test fun `developer mode hides Lab and disabling only changes visibility during work`() {
        val pipeline = AssistantPipeline(NeverAnswers, scope)
        pipeline.ask("kept pending question")
        compose.setContent(shell(pipeline))
        openLab()
        compose.onNodeWithText("Lab").assertIsDisplayed()
        compose.onNodeWithText("Back to App settings").performClick()
        compose.onNodeWithText("Developer tools").performClick()
        compose.onNodeWithText("Turn developer tools off").performClick()
        compose.onNodeWithText("Back to App settings").performClick()
        compose.onNodeWithText("Open Lab").assertDoesNotExist()
        assertTrue(pipeline.state.value is AssistantState.Thinking)
        compose.onNodeWithText(string(R.string.assistant_cloud_indicator)).assertIsDisplayed()
        assertChrome()
        assertEquals(0, syntheticWrites)
    }

    private fun fragment(id: Int): com.cy01.protocol.Cy01Frame {
        val output = java.io.ByteArrayOutputStream()
        android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            .compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, output)
        val jpeg = output.toByteArray()
        val payload = java.nio.ByteBuffer.allocate(5 + jpeg.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put(1.toByte()).putShort(id.toShort()).putShort(0).put(jpeg).array()
        return Cy01FrameCodec.decode(Cy01FrameCodec.encode(0xFD, payload))
    }

    /** Builds every collaborator once, outside composition, and returns the shell to compose. */
    private fun shell(pipeline: AssistantPipeline, capture: Boolean = false, fontScale: Float = 1f, cloudVision: Boolean = false, ble: Boolean = false, p2p: P2pNetworkCheck = NoP2pCheck, keys: ApiKeyStore = NoKeys): @Composable () -> Unit {
        val session = FakeCy01Session(com.cy01.link.Cy01ConnectionState.Ready(517, 0))
        shellSession = session
        val notifications = kotlinx.coroutines.flow.MutableSharedFlow<ByteArray>(extraBufferCapacity = 1)
        val link = object : GattLink {
            override val notifications = notifications
            override val mtu = MutableStateFlow(517)
            override suspend fun write(bytes: ByteArray): WriteResult { syntheticWrites++; return WriteResult.Success }
            override fun close() { linkClosed = true }
        }
        val connection = GlassesConnectionController(
            scope = scope,
            connect = { _, _ -> if (ble) Result.success(link) else Result.failure(IllegalStateException("no glasses in a unit test")) },
            startService = {},
            stopService = {},
        )
        shellConnection = connection
        if (ble) {
            connection.connectTo("synthetic-glasses")
            connection.serviceReady()
            notifications.tryEmit(Cy01FrameCodec.encode(0x73, byteArrayOf(3, 1)))
        }
        val visionSettings = VisionSettings(keys) { _, _ -> NeverDescribes }
        shellVisionSettings = visionSettings
        val voiceMode = VoiceModeController(FakeMicrophoneSource(), FakeSpeechRecognizer(), scope = scope)
        if (capture) voiceMode.setVoiceMode(true)
        val mediaCoordinator = MediaSyncCoordinator(
            mediaSyncService = NoMediaSync,
            storageDir = storage.root,
            telemetry = MutableStateFlow(Cy01Telemetry.Empty),
            scope = scope,
        )
        val deletionTest = DeletionTestController(scope, { null }, NoResults) { error("unused") }
        val onePhotoImport = OnePhotoImportController(scope, { null }, NoResults, session, MutableStateFlow("synthetic-glasses")) { error("unused") }
        val visionPipeline = VisionNarrationPipeline(
            gestureRouter = DefaultGestureRouter(),
            session = session,
            imageUnderstanding = if (cloudVision) NeverDescribes else visionSettings,
            speechPreflight = { Result.success(Unit) },
            speechSynthesizer = Silent,
            speakerSink = Silent,
            scope = scope,
            captureAllowed = { cloudVision },
        )
        shellVision = visionPipeline
        val assistantSettings = AssistantSettings(keys) { _, _ -> NeverAnswers }
        shellAssistantSettings = assistantSettings
        val replay = com.cy01.companion.ask.LocalReplayController(scope, Silent, Silent)
        val ask = com.cy01.companion.ask.AskController(voiceMode, pipeline, replay, scope, voiceMode::stopAndJoin)
        shellAsk = ask
        val notes = LiveSessionNotes()
        val setupStatus = MutableStateFlow("")
        return {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            shellView = androidx.compose.ui.platform.LocalView.current
            val density = LocalDensity.current
            shellDensity = density.density
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
            Cy01App(
                session = session,
                voiceMode = voiceMode,
                notes = notes,
                mediaCoordinator = mediaCoordinator,
                deletionTest = deletionTest,
                onRunDeletionTest = {},
                onePhotoImport = onePhotoImport,
                onRunPhotoImport = {},
                p2pCheck = p2p,
                connection = connection,
                visionSettings = visionSettings,
                visionPipeline = visionPipeline,
                assistantPipeline = pipeline,
                assistantSettings = assistantSettings,
                askController = ask,
                onConnect = {},
                onPair = {},
                onVoiceModeChange = voiceMode::setVoiceMode,
                onImportVoiceModel = {},
                voiceSetupStatus = setupStatus,
            )
            }
        }
    }

    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    /** Each bottom-bar tab, with a section heading only that destination's screen shows. */
    private val destinations = listOf(
        R.string.nav_ask to "Listen, check the words, then ask.",
        // This shell fixture has a plain Application, so no encrypted Library store is configured.
        R.string.nav_library to "Storage unavailable",
        R.string.nav_glasses to "Choose glasses",
    )

    private object NeverAnswers : TextGenerator {
        override suspend fun complete(request: LlmRequest): LlmResponse = awaitCancellation()
        override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
        override val capabilities = LlmCapabilities(streaming = false, onDevice = false, maxContextTokens = 1024)
    }

    private object NeverDescribes : ImageUnderstanding {
        override suspend fun describe(image: ImageRef, prompt: String): VisionResponse = awaitCancellation()
    }

    private object Silent : SpeechSynthesizer, SpeakerSink {
        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = emptyFlow()
        override suspend fun play(audio: Flow<PcmChunk>) = Unit
    }

    private object NoKeys : ApiKeyStore {
        override fun get(provider: String): String? = null
        override fun put(provider: String, key: String) = Unit
        override fun remove(provider: String) = Unit
    }

    private object NoResults : DeletionResultStore {
        override fun read(): DeletionTriggerResult? = null
        override fun save(result: DeletionTriggerResult?) = false
        override fun claimProbeRun() = false
        override fun consumeImportPermit(): DeletionTriggerResult? = null
    }

    private object NoMediaSync : MediaSyncService {
        override suspend fun enterTransferMode(): Result<TransferSession> = Result.failure(IllegalStateException("offline"))
        override fun listRemote(session: TransferSession): Flow<RemoteMediaItem> = emptyFlow()
        override suspend fun fetch(session: TransferSession, item: RemoteMediaItem): Result<URI> =
            Result.failure(IllegalStateException("offline"))
    }

    private object NoP2pCheck : P2pNetworkCheck {
        override suspend fun run(onProgress: (P2pDiagnosticProgress) -> Unit): P2pDiagnosticReport = error("unused")
        override fun releaseDwell() = Unit
    }
}
