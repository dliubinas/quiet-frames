package com.cy01.companion.ui.components

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.cy01.companion.theme.Cy01Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Offline real Compose layout/semantics, no controller or device dependencies. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w411dp-h914dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComponentsTest {
    private val compose = createComposeRule()
    private val hostActivity = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                name = ComponentActivity::class.java.name
                packageName = app.packageName
            })
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(hostActivity).around(compose)

    private val facts = StatusFacts(
        "Controls connected", "Microphone unknown", "Output stopping", "Battery unknown",
        "Battery freshness unknown", "Text cloud off", "Photo cloud allowed",
    )

    private fun render(dark: Boolean = false, scale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent {
            Cy01Theme(darkTheme = dark) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Column(
                            Modifier.width(320.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) { content() }
                    }
                }
            }
        }
    }

    @Test fun everyVariantRendersInLightTheme() = checkGallery(false)
    @Test fun everyVariantRendersInDarkTheme() = checkGallery(true)

    private fun checkGallery(dark: Boolean) {
        render(dark) {
            StatusCard(facts, "Full status", {})
            StatusCard(facts, "Compact status", {}, compact = true, enabled = false)
            MomentCard(MomentKey(MomentType.Photo, "p1"), "Yesterday · recorded time",
                "Moment title", "Excerpt", "Save failed", "Processing unknown", "Open photo", {},
                image = { SmallPhotoBadge("Known small source") })
            ProvenanceBadge("Storage unknown", "Recorded recognizer: Vosk")
            SmallPhotoBadge("Verified original · 1920 × 1080")
            StopFooter("Idle", "Idle Stop", "Idle stopping", false, false, {})
            StopFooter("Capturing", "Active Stop", "Active stopping", true, false, {},
                actionLabel = "Finish")
            StopFooter("Cleanup pending", "Cleanup Stop", "Cleanup stopping", true, true, {},
                actionLabel = "Start")
            NoticeKind.entries.forEach { kind ->
                Notice(kind, "$kind title", "$kind body", actionLabel = "$kind details",
                    actionEnabled = kind != NoticeKind.Error)
            }
            Notice(NoticeKind.Info, "No action", "Only information")
            SegmentedControl(listOf(SegmentOption("d", "Day"), SegmentOption("w", "This week")), "d", {})
            TypeChip("Conversations", true, {})
            TypeChip("Unavailable type", false, {}, enabled = false)
            ConversationTurn(TurnSpeaker.Owner, "Checked words", "Question", "Raw source retained",
                originalText = "Original words", disclosure = "Text only to OpenAI", actionLabel = "Ask")
            ConversationTurn(TurnSpeaker.Answer, "Answer", "Answer text", "Not saved")
            SettingsRow("Recognizer", "Parakeet", "On this phone", "Choose model", {})
            PrimaryAction("Disabled primary", {}, enabled = false)
        }
        listOf("Moment title", "Save failed", "Processing unknown", "Known small source",
            "Storage unknown", "Recorded recognizer: Vosk", "Verified original · 1920 × 1080",
            "Idle", "Capturing", "Cleanup pending", "Cleanup stopping", "Original words",
            "Text only to OpenAI", "Answer text", "Not saved", "Parakeet", "Only information",
        ).forEach { compose.onNodeWithText(it).assertExists() }
        NoticeKind.entries.forEach { kind ->
            compose.onNodeWithText("$kind title").assertExists()
            compose.onNodeWithText("$kind body").assertExists()
            compose.onNodeWithContentDescription("$kind details")
                .assert(if (kind == NoticeKind.Error) SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled)
                    else SemanticsMatcher.keyNotDefined(SemanticsProperties.Disabled))
        }
        compose.onNodeWithContentDescription("Compact status").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Day").assertIsSelected()
        compose.onNodeWithContentDescription("This week").assertIsNotSelected()
        compose.onNodeWithContentDescription("Conversations").assertIsSelected()
        compose.onNodeWithContentDescription("Unavailable type").assertIsNotSelected().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Disabled primary").assertIsNotEnabled()
    }

    @Test fun provenanceAndPhotoTextAreVerbatimWithoutInferredLabels() {
        render {
            ProvenanceBadge("Save FAILED · not persisted", "Historical origin UNKNOWN · model unavailable")
            SmallPhotoBadge("Source size unverified · not an original")
        }
        compose.onNodeWithText("Save FAILED · not persisted").assertTextEquals("Save FAILED · not persisted")
        compose.onNodeWithText("Historical origin UNKNOWN · model unavailable")
            .assertTextEquals("Historical origin UNKNOWN · model unavailable")
        compose.onNodeWithText("Source size unverified · not an original")
            .assertTextEquals("Source size unverified · not an original")
        compose.onAllNodesWithText("Saved on phone").assertCountEquals(0)
        compose.onAllNodesWithText("Small photo · 384 × 288").assertCountEquals(0)
        compose.onAllNodesWithText("Ready").assertCountEquals(0)
    }

    @Test fun statusAndMomentCallbacksKeepIndependentFactsAndTypedIdentity() {
        var expands = 0
        var opened: MomentKey? = null
        val key = MomentKey(MomentType.Photo, "photo-19")
        render {
            StatusCard(facts, "Expand facts", { expands++ })
            MomentCard(key, "Recorded at 10:12", "Photo", "Unverified source", "Storage unknown",
                "Imported photo", "Open photo", { opened = it })
        }
        compose.onNodeWithText("Microphone unknown").assertExists()
        compose.onNodeWithText("Output stopping").assertExists()
        compose.onNodeWithContentDescription("Expand facts").performClick()
        compose.onNodeWithContentDescription("Open photo").performScrollTo().performClick()
        assertEquals(1, expands)
        assertEquals(key, opened)
    }

    @Test fun disabledCardsNeverInvokeCallbacks() {
        var calls = 0
        render {
            StatusCard(facts, "Disabled status", { calls++ }, enabled = false)
            MomentCard(MomentKey(MomentType.Transcript, "t1"), "Timestamp", "Title", "Words",
                "Unknown storage", "Unknown origin", "Disabled moment", { calls++ }, enabled = false)
            SettingsRow("Provider", "OpenAI", "Key retained", "Disabled settings", { calls++ }, enabled = false)
        }
        listOf("Disabled status", "Disabled moment", "Disabled settings").forEach {
            compose.onNodeWithContentDescription(it).assertIsNotEnabled().performClick()
        }
        assertEquals(0, calls)
    }

    @Test fun disabledStopAndStoppingHaveExplicitSemanticsAndPreventRestarts() {
        var calls = 0
        render {
            StopFooter("Idle", "Idle Stop", "Idle stopping", false, false, { calls++ })
            StopFooter("Waiting for cleanup", "Stop", "Stopping…", true, true, { calls++ },
                actionLabel = "Start", onAction = { calls++ })
        }
        compose.onNodeWithContentDescription("Idle Stop").assertIsNotEnabled().performClick()
        compose.onNodeWithContentDescription("Stopping…").assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Waiting for cleanup"))
            .performClick()
        compose.onNodeWithContentDescription("Start").assertIsNotEnabled().performClick()
        assertEquals(0, calls)
    }

    @Test fun activeStopAndFinishCallOnlyTheirOwnCallbacks() {
        var stops = 0
        var finishes = 0
        render {
            StopFooter("Listening", "Stop", "Stopping…", true, false, { stops++ },
                actionLabel = "Finish", onAction = { finishes++ })
        }
        compose.onNodeWithContentDescription("Stop").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Finish").assertIsEnabled().performClick()
        assertEquals(1, stops)
        assertEquals(1, finishes)
    }

    @Test fun selectionIsCallerOwnedAndTargetsAreAtLeast48dp() {
        var chosen: String? = null
        var chipClicks = 0
        render {
            SegmentedControl(listOf(SegmentOption("day", "Day"), SegmentOption("week", "This week"),
                SegmentOption("other", "Unavailable", false)), "day", { chosen = it })
            TypeChip("Photos", false, { chipClicks++ })
        }
        listOf("Day", "This week", "Unavailable", "Photos").forEach {
            compose.onNodeWithContentDescription(it).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        compose.onNodeWithContentDescription("Day")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).assertIsSelected()
        compose.onNodeWithContentDescription("This week").performClick().assertIsNotSelected()
        assertEquals("week", chosen)
        compose.onNodeWithContentDescription("Unavailable").assertIsNotEnabled().performClick()
        assertEquals("week", chosen)
        compose.onNodeWithContentDescription("Photos").performClick().assertIsNotSelected()
        assertEquals(1, chipClicks)
    }

    @Test fun noticeConversationSettingsAndPrimaryActionsAreAccessible() {
        var clicks = 0
        render {
            PrimaryAction("Start", { clicks++ })
            Notice(NoticeKind.Warning, "Cloud off", "No request yet", actionLabel = "Privacy",
                onAction = { clicks++ })
            ConversationTurn(TurnSpeaker.Owner, "You", "Checked question", "On phone",
                disclosure = "Send text to Anthropic", actionLabel = "Ask Anthropic", onAction = { clicks++ })
            SettingsRow("Model", "Parakeet", "Local model", "Choose recognizer", { clicks++ })
        }
        listOf("Start", "Privacy", "Ask Anthropic", "Choose recognizer").forEach {
            compose.onNodeWithContentDescription(it).performScrollTo()
                .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        }
        assertEquals(4, clicks)
    }

    @Test fun longLabelsWrapAtDoubleFontScaleInLightTheme() = checkLargeText(false)
    @Test fun longLabelsWrapAtDoubleFontScaleInDarkTheme() = checkLargeText(true)

    private fun checkLargeText(dark: Boolean) {
        val label = "Ask a question with a long description that must wrap without truncating"
        val source = "Small photo source · 384 × 288 · original resolution remains unknown"
        render(dark, scale = 2f) {
            StatusCard(facts, "Show complete status facts", {}, compact = true)
            PrimaryAction(label, {}, modifier = Modifier.fillMaxWidth())
            SmallPhotoBadge(source, Modifier.testTag("photo"))
            Notice(NoticeKind.Warning, "Cloud upload disclosure", "Only the checked words will be sent.")
        }
        compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val textBounds = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val actionBounds = compose.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue("Long label wraps into multiple lines", layouts.single().lineCount > 1)
        assertTrue("Long label has no horizontal overflow", !layouts.single().didOverflowWidth)
        assertTrue("Long label has no vertical overflow", !layouts.single().didOverflowHeight)
        assertTrue(textBounds.left >= actionBounds.left && textBounds.right <= actionBounds.right)
        assertTrue(textBounds.top >= actionBounds.top && textBounds.bottom <= actionBounds.bottom)
        compose.onNodeWithText(source).performScrollTo().assertIsDisplayed().assertTextEquals(source)
        val sourceBounds = compose.onNodeWithText(source).fetchSemanticsNode().boundsInRoot
        val badgeBounds = compose.onNodeWithTag("photo").fetchSemanticsNode().boundsInRoot
        assertTrue(sourceBounds.left >= badgeBounds.left && sourceBounds.right <= badgeBounds.right)
        assertTrue(sourceBounds.top >= badgeBounds.top && sourceBounds.bottom <= badgeBounds.bottom)
    }
}
