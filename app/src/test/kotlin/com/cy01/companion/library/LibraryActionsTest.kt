package com.cy01.companion.library

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import com.cy01.companion.theme.Cy01Theme
import com.cy01.data.db.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flowOf
import org.junit.*
import org.junit.rules.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h500dp", sdk = [33])
class LibraryActionsTest {
    private val compose = createComposeRule()
    private val temp = TemporaryFolder()
    private lateinit var db: Cy01Database
    private lateinit var raw: UtteranceEntity
    private lateinit var repository: LibraryRepository
    private val host = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                name = ComponentActivity::class.java.name; packageName = app.packageName
            })
            db = Room.inMemoryDatabaseBuilder(app, Cy01Database::class.java).build()
            runBlocking {
                val input = UtteranceEntity(sessionId = null, startedAtEpochMs = 1, endedAtEpochMs = 2,
                    text = "recognizer original", captureOrigin = "USER_INITIATED", residency = "ON_DEVICE_ONLY")
                raw = input.copy(id = db.utteranceDao().insert(input))
            }
            val assets = LibraryAssetStore(temp.root, durability = ProcessTestDurability)
            val cleanup = LocalFileDeletionReconciler({ db }, assets)
            repository = LibraryRepository(flowOf(LibrarySources.from(db)), flowOf(emptyList()), temp.root,
                mutations = LibraryMutationRepository({ db }, assets, cleanup))
        }
        override fun after() { db.close() }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(temp).around(host).around(compose)
    private fun render(repo: LibraryRepository = repository) {
        compose.setContent { Cy01Theme { Column { LibraryActions(LibraryItem.Voice(raw), repo) } } }
    }

    @Test fun `unavailable DB disables every write with a reason`() {
        val assets = LibraryAssetStore(temp.root, durability = ProcessTestDurability)
        val repo = LibraryRepository(flowOf(null), flowOf(emptyList()), temp.root,
            mutations = LibraryMutationRepository({ null }, assets, LocalFileDeletionReconciler({ null }, assets)))
        render(repo)
        listOf("Edit title", "Pin", "Correct words", "Delete from phone").forEach {
            compose.onNodeWithText(it).assertIsNotEnabled()
        }
        compose.onNodeWithText("Encrypted storage unavailable; changes are disabled.").assertIsDisplayed()
    }

    @Test fun `delete preview states final scope and retained prompt limits before confirmation`() {
        render()
        compose.onNodeWithText("Delete from phone").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Delete permanently").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("This item only. Delete is final: no trash or undo. Linked items and full-resolution originals stay.").assertExists()
        compose.onNodeWithText("The raw recognition and all its corrections will be removed. Retained answers may still contain these words in their prompts.").assertExists()
        compose.onNodeWithText("This cannot recall cloud uploads or touch the glasses.").assertExists()
        org.junit.Assert.assertNotNull(runBlocking { db.utteranceDao().getById(raw.id) })
        compose.onNodeWithText("Cancel").performClick()
        org.junit.Assert.assertNotNull(runBlocking { db.utteranceDao().getById(raw.id) })
    }

    @Test fun `correction editor saves owner revision while original recognition stays intact`() {
        render()
        compose.onNodeWithText("Correct words").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("checked owner words")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5000) { runBlocking { db.utteranceCorrectionDao().history(raw.id, 1).isNotEmpty() } }
        val correction = runBlocking { db.utteranceCorrectionDao().history(raw.id, 1).single() }
        org.junit.Assert.assertEquals("checked owner words", correction.correctedText)
        org.junit.Assert.assertEquals("recognizer original", correction.rawText)
        org.junit.Assert.assertEquals(raw, runBlocking { db.utteranceDao().getById(raw.id) })
    }
}
