package com.cy01.companion.library

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.cy01.companion.theme.Cy01Theme
import com.cy01.data.db.UtteranceEntity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.*

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h500dp")
class LibraryScreenTest {
    private val compose = createComposeRule()
    private val host = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                name = ComponentActivity::class.java.name
                packageName = app.packageName
            })
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(host).around(compose)
    private fun render(read: LibraryRead) {
        compose.setContent { Cy01Theme { LibraryScreen(LibraryUiState(read), {}, {}, {}, {}, {}, {}) } }
    }

    @Test fun `nothing saved is distinct from no results`() {
        render(LibraryRead.Ready(emptyList(), 0))
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Nothing saved"))
        compose.onNodeWithText("Nothing saved").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No results").assertDoesNotExist()
    }

    @Test fun `filtered existing history shows no results`() {
        render(LibraryRead.Ready(emptyList(), 1))
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("No results"))
        compose.onNodeWithText("No results").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Nothing saved").assertDoesNotExist()
    }

    @Test fun `failed storage shows unavailable without claiming an empty library`() {
        render(LibraryRead.Unavailable)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Storage unavailable"))
        compose.onNodeWithText("Storage unavailable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Nothing saved").assertDoesNotExist()
    }

    @Test fun `read only filters and all older history remain accessible in short viewport`() {
        render(LibraryRead.Ready(emptyList(), 0))
        compose.onNodeWithText("All dates").assertDoesNotExist()
        compose.onNodeWithText("Library options").performClick()
        listOf("Day", "This week", "All dates", "All", "Voice", "Answers", "Files", "Pinned").forEach {
            compose.onNodeWithText(it).performScrollTo().assertIsDisplayed()
        }
        listOf("Pin", "Delete", "Edit title", "Photos on glasses").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test fun `card opens stable identity from real dated transcript`() {
        val day = LocalDate.of(2026, 10, 3)
        val zone = ZoneId.of("Australia/Sydney")
        val at = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val item = LibraryItem.Voice(UtteranceEntity(42, null, at, at + 1, "my actual words",
            captureOrigin = "USER_INITIATED", residency = "ON_DEVICE_ONLY"))
        val filter = LibraryFilter()
        val state = LibraryUiState(LibraryRead.Ready(listOf(item), 1), filter,
            libraryGroups(listOf(item), filter, day, zone), zone, day)
        var opened = ""
        compose.setContent { Cy01Theme { LibraryScreen(state, {}, {}, {}, {}, {}, { opened = it }) } }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription("Open my actual words"))
        compose.onNodeWithContentDescription("Open my actual words").performClick()
        assertEquals("utterance:42", opened)
    }

    @Test fun `source privacy and technical evidence are two deliberate disclosures`() {
        val item = LibraryItem.Voice(UtteranceEntity(42, null, 1, 2, "My saved words",
            captureOrigin = "USER_INITIATED", residency = "ON_DEVICE_ONLY"))
        compose.setContent { Cy01Theme {
            LibraryDetail(item, ZoneId.of("UTC"), LibraryPreviewReader(java.io.File("unused")), {})
        } }
        compose.onNodeWithText("USER_INITIATED", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Upload history not recorded", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Source and privacy").performScrollTo().performClick()
        compose.onNodeWithText("Upload history not recorded").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("USER_INITIATED", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Technical details").performScrollTo().performClick()
        compose.onNodeWithText("USER_INITIATED", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun `pending cleanup remains visible while its raw error is hidden`() {
        val cleanup = com.cy01.data.db.PendingFileDeletionEntity("pending", "photos", "small.jpg",
            queuedAtEpochMs = 1, lastErrorCode = "HASH_MISMATCH", state = "BLOCKED")
        var retried = ""
        compose.setContent { Cy01Theme {
            LibraryScreen(LibraryUiState(LibraryRead.Ready(emptyList(), 0)), {}, {}, {}, {}, {}, {},
                cleanup = listOf(cleanup), onRetry = { retried = it })
        } }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("local file cleanup pending", substring = true))
        compose.onNodeWithText("files may remain", substring = true).assertIsDisplayed()
        compose.onNodeWithText("HASH_MISMATCH").assertDoesNotExist()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Retry local cleanup"))
        compose.onNodeWithText("Retry local cleanup").performClick()
        assertEquals("pending", retried)
        compose.onNodeWithText("Technical details").performScrollTo().performClick()
        compose.onNodeWithText("HASH_MISMATCH").performScrollTo().assertIsDisplayed()
    }
}
