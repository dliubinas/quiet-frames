package com.cy01.companion.library

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import com.cy01.companion.media.OnePhotoImportState
import com.cy01.companion.theme.Cy01Theme
import com.cy01.data.db.*
import com.cy01.link.MediaSyncState
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h640dp", sdk = [33])
class OriginalDeletionActionsTest {
    private val compose = createComposeRule()
    private val temp = TemporaryFolder()
    private lateinit var db: Cy01Database
    private lateinit var file: File
    private lateinit var row: MediaItemEntity
    private lateinit var repository: LibraryRepository
    private var storageAvailable = true
    private val activity = MutableStateFlow(OriginalImportActivity(MediaSyncState.Idle, OnePhotoImportState.Ready))
    private val host = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                name = ComponentActivity::class.java.name; packageName = app.packageName
            })
            db = Room.inMemoryDatabaseBuilder(app, Cy01Database::class.java).build()
            val assets = LibraryAssetStore(temp.root, ProcessTestDurability)
            val originals = ImportedOriginalStore(temp.root, assets.coordinator, { activity.value }, ProcessTestDurability)
            originals.originals.mkdir()
            file = File(originals.originals, "only-owner-copy.jpg").apply { writeText("owner bytes") }
            runBlocking {
                val input = MediaItemEntity(localUri = file.toURI().toString(), mimeType = "image/jpeg", capturedAtEpochMs = 1,
                    captureOrigin = "CAPTURED_PHOTO", residency = "ON_DEVICE_ONLY", mediaKind = "ORIGINAL", sizeBytes = file.length())
                row = input.copy(id = db.mediaItemDao().insert(input))
            }
            val provider = { db.takeIf { storageAvailable } }
            val cleanup = LocalFileDeletionReconciler(provider, assets, originals = originals)
            repository = LibraryRepository(flowOf(LibrarySources.from(db)), flowOf(emptyList()), originals.originals,
                mutations = LibraryMutationRepository(provider, assets, cleanup),
                originalDeletions = OriginalDeletionRepository(provider, originals, cleanup, importChanges = activity.map { }))
        }
        override fun after() { db.close() }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(temp).around(host).around(compose)
    private fun render(indexed: Boolean = true) {
        val item = LibraryItem.Asset(if (indexed) "media:${row.id}" else "file:${file.path}", 1, file,
            file.name, file.length(), true, !indexed, if (indexed) listOf(row) else emptyList())
        compose.setContent { Cy01Theme { Column(Modifier.verticalScroll(rememberScrollState())) { LibraryActions(item, repository) } } }
    }
    private fun enabled() {
        compose.waitUntil(10000) { compose.onAllNodes(hasText("Delete original from phone…") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun preview() {
        enabled()
        compose.onNodeWithText("Delete original from phone…").performScrollTo().performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithText("Delete original permanently").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `confirmation names file and size and warns final phone-copy loss and retained answers`() {
        render(); preview()
        compose.onNodeWithText("only-owner-copy.jpg · 11 bytes").assertExists()
        compose.onNodeWithText("This permanently deletes this phone's copy. It can't be undone: no trash or undo. The glasses may no longer have this photo.").assertExists()
        compose.onNodeWithText("Linked answers and their small photos stay. 0 directly linked answers retained.").assertExists()
        compose.onNodeWithText("Deleting a saved record keeps its file.").assertExists()
        assertEquals("owner bytes", file.readText())
        compose.onNodeWithText("Cancel").performClick()
        assertNotNull(runBlocking { db.mediaItemDao().getById(row.id) }); assertTrue(file.isFile)
    }

    @Test fun `active import and newly shared reference disable action with visible reason`() {
        activity.value = activity.value.copy(sync = MediaSyncState.Cancelling)
        render()
        compose.waitUntil(10000) { compose.onAllNodesWithText("Importing; wait until all imports and cleanup finish.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Delete original from phone…").assertIsNotEnabled()
        activity.value = activity.value.copy(sync = MediaSyncState.Idle); enabled()
        runBlocking { db.mediaItemDao().insert(row.copy(id = 0, localUri = file.path)) }
        compose.waitUntil(10000) { compose.onAllNodesWithText("Shared file; another saved item references this original.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Delete original from phone…").assertIsNotEnabled()
        assertEquals("owner bytes", file.readText())
    }

    @Test fun `storage unavailable disables original action with explicit reason`() {
        storageAvailable = false; render()
        compose.waitUntil(10000) { compose.onAllNodesWithText("Encrypted storage unavailable; original deletion is disabled.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Delete original from phone…").assertIsNotEnabled()
        assertEquals("owner bytes", file.readText())
    }

    @Test fun `changed bytes since displayed confirmation refuse and require new preview`() {
        render(); preview()
        file.writeText("replacement")
        compose.onNodeWithText("Delete original permanently").performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithText("Item changed; confirm a new preview").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("replacement", file.readText()); assertNotNull(runBlocking { db.mediaItemDao().getById(row.id) })
    }

    @Test fun `unindexed card exposes original action while record actions remain disabled`() {
        runBlocking { db.mediaItemDao().deleteLibraryItem(row.id) }
        render(indexed = false); preview()
        compose.onNodeWithText("Delete from phone").assertIsNotEnabled()
        compose.onNodeWithText("Delete original permanently").performClick()
        compose.waitUntil(10000) { !file.exists() }
        assertTrue(runBlocking { db.mediaItemDao().references().isEmpty() })
    }
}
