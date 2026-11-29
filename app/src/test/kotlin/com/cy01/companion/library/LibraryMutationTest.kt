package com.cy01.companion.library

import android.app.Application
import android.graphics.Bitmap
import androidx.room.Room
import androidx.room.withTransaction
import com.cy01.ai.*
import com.cy01.data.db.*
import com.cy01.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

/** Synthetic, unencrypted Room only. No real database, capture, provider or transport capability. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class LibraryMutationTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: Cy01Database
    private lateinit var assets: LibraryAssetStore
    private lateinit var cleanup: LocalFileDeletionReconciler
    private lateinit var mutations: LibraryMutationRepository
    private val provenance = AiProvenance("actual-provider", "actual-model", 42, Residency.CLOUD_ALLOWED, 7)
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), Cy01Database::class.java).build()
        runBlocking { db.utteranceDao().getById(1) } // Verify the synthetic open, like production openVerified.
        assets = LibraryAssetStore(temp.newFolder(), durability = ProcessTestDurability)
        cleanup = LocalFileDeletionReconciler({ db }, assets, { 10 })
        mutations = LibraryMutationRepository({ db }, assets, cleanup, { 10 })
    }
    @After fun close() { db.close() }
    private suspend fun raw(text: String = "original coffee", known: Boolean = true) = db.utteranceDao().insert(
        UtteranceEntity(sessionId = null, startedAtEpochMs = 1, endedAtEpochMs = 2, text = text,
            captureOrigin = "USER_INITIATED", residency = "ON_DEVICE_ONLY", embedding = byteArrayOf(3, 4),
            asrProviderId = "recognizer".takeIf { known }, asrModelId = "model".takeIf { known }))
    private suspend fun turn(source: Long?, prompt: String = "original coffee", correction: Long? = null) = db.assistantTurnDao().insert(
        AssistantTurnEntity.of(source, 3, prompt, "kept answer", provenance).copy(correctionId = correction))
    private fun photo() = ByteArrayOutputStream().use { out ->
        Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
            .compress(Bitmap.CompressFormat.JPEG, 80, out)
        ImageRef(out.toByteArray(), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 5))
    }
    private suspend fun vision(): VisionTurnEntity {
        val id = mutations.saveVision(17, photo(), "actual prompt", VisionResponse("photo answer", provenance), 6, 7)
        return db.visionTurnDao().getById(id)!!
    }
    private suspend fun pending() = db.pendingFileDeletionDao().observeAll().first()
    private suspend fun refusal(block: suspend () -> Unit) {
        var refused = false
        try { block() } catch (_: Exception) { refused = true }
        assertTrue("operation must refuse", refused)
    }

    @Test fun `concurrent and repeated corrections keep raw attribution embedding FTS and sent prompt`() = runBlocking {
        val id = raw()
        val historical = turn(id)
        val baseline = db.utteranceDao().getById(id)!!
        coroutineScope { (1..12).map { async(Dispatchers.IO) { mutations.correct(id, "edit") } }.awaitAll() }
        val revisions = db.utteranceCorrectionDao().history(id, 500)
        assertEquals((1..12).toList(), revisions.map { it.revision }.reversed())
        assertTrue(revisions.all { it.rawText == baseline.text && it.authorKind == "OWNER" })
        assertEquals(baseline, db.utteranceDao().getById(id))
        assertArrayEquals(baseline.embedding, db.utteranceDao().getById(id)!!.embedding)
        assertEquals("original coffee", db.assistantTurnDao().getById(historical)!!.prompt)
        assertEquals(listOf(id), db.utteranceDao().searchSanitized("original").first().map { it.id })
        assertTrue(db.utteranceDao().searchSanitized("edit").first().isEmpty())
    }

    @Test fun `exact reviewed prompt links corrections and refuses wrong or missing source`() = runBlocking {
        val a = raw(); val b = raw("different", false)
        val correction = mutations.preparePrompt(a, "checked words")!!
        val answer = turn(a, "checked words", correction)
        refusal { turn(b, "checked words", correction) }
        refusal { mutations.correct(999999, "bad") }
        assertNull(mutations.preparePrompt(null, "typed words"))
        assertNull(mutations.preparePrompt(a, "original coffee"))
        val typed = turn(null, "typed words")
        mutations.correct(a, "later edit")
        assertEquals("checked words", db.assistantTurnDao().getById(answer)!!.prompt)
        assertEquals(correction, db.assistantTurnDao().getById(answer)!!.correctionId)
        assertNull(db.assistantTurnDao().getById(typed)!!.utteranceId)
        assertNull(db.utteranceDao().getById(b)!!.asrProviderId)
        mutations.correct(b, "new words")
        assertNull(db.utteranceDao().getById(b)!!.asrProviderId)
    }

    @Test fun `title and pin survive repository recreation without touching source and use unicode code points`() = runBlocking {
        val id = raw(); val answer = turn(id); val baseline = db.utteranceDao().getById(id)
        mutations.title("u:$id", "  owner title  "); mutations.pin("u:$id", true)
        val restarted = LibraryMutationRepository({ db }, assets, cleanup, { 11 })
        restarted.title("t:$answer", "😀".repeat(100))
        refusal { restarted.title("t:$answer", "😀".repeat(101)) }
        assertEquals("owner title", db.momentMetadataDao().getByKey("u:$id")!!.title)
        assertTrue(db.momentMetadataDao().getByKey("u:$id")!!.pinned)
        assertFalse(db.momentMetadataDao().getByKey("t:$answer")!!.pinned)
        restarted.title("u:$id", "  ")
        assertNull(db.momentMetadataDao().getByKey("u:$id")!!.title)
        assertEquals(baseline, db.utteranceDao().getById(id))
        assertEquals("original coffee", db.assistantTurnDao().getById(answer)!!.prompt)
    }

    @Test fun `utterance delete removes FTS corrections metadata but preserves siblings answers and null historical links`() = runBlocking {
        val a = raw(); val b = raw("sibling")
        val edit = mutations.correct(a, "corrected")
        val answer = turn(a, "corrected", edit); val historical = turn(null)
        mutations.pin("u:$a", true)
        mutations.delete(mutations.preview("u:$a"))
        assertNull(db.utteranceDao().getById(a)); assertNotNull(db.utteranceDao().getById(b))
        assertTrue(db.utteranceDao().searchSanitized("original").first().isEmpty())
        assertTrue(db.utteranceCorrectionDao().history(a, 500).isEmpty())
        assertNull(db.momentMetadataDao().getByKey("u:$a"))
        assertNull(db.assistantTurnDao().getById(answer)!!.utteranceId)
        assertNull(db.assistantTurnDao().getById(answer)!!.correctionId)
        assertEquals("corrected", db.assistantTurnDao().getById(answer)!!.prompt)
        assertNull(db.assistantTurnDao().getById(historical)!!.utteranceId)
    }

    @Test fun `text answer delete keeps raw corrections and sibling answers`() = runBlocking {
        val id = raw(); val edit = mutations.correct(id, "corrected")
        val selected = turn(id, "corrected", edit); val sibling = turn(id)
        mutations.delete(mutations.preview("t:$selected"))
        assertNull(db.assistantTurnDao().getById(selected)); assertNotNull(db.assistantTurnDao().getById(sibling))
        assertNotNull(db.utteranceDao().getById(id)); assertNotNull(db.utteranceCorrectionDao().getById(edit))
    }

    @Test fun `saved vision carries actual frozen payload and provenance with separate original and answer deletion keeps thumbnail`() = runBlocking {
        val v = vision(); val media = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        assertEquals("actual-provider", v.providerId); assertEquals("actual-model", v.modelId)
        assertEquals(6L, v.requestedAtEpochMs); assertEquals(7L, v.createdAtEpochMs)
        assertEquals("actual prompt", v.prompt); assertEquals(media.sha256, v.thumbnailSha256)
        assertEquals(3, v.thumbnailWidthPx); assertEquals(2, v.thumbnailHeightPx)
        assertTrue(pending().isEmpty())
        val original = File(temp.root, "original.jpg").apply { writeText("untouched original") }
        val originalId = db.mediaItemDao().insert(media.copy(id = 0, localUri = original.toURI().toString(), mediaKind = "ORIGINAL"))
        mutations.delete(mutations.preview("v:${v.id}"))
        assertNull(db.visionTurnDao().getById(v.id)); assertNotNull(db.mediaItemDao().getById(media.id))
        assertNotNull(db.mediaItemDao().getById(originalId)); assertEquals("untouched original", original.readText())
        assertTrue(File(java.net.URI(media.localUri)).isFile)
    }

    @Test fun `thumbnail deletion keeps frozen answer and original and eliminates file without scan resurrection`() = runBlocking {
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val original = File(temp.root, "original.jpg").apply { writeText("original") }
        val originalId = db.mediaItemDao().insert(m.copy(id = 0, localUri = original.toURI().toString(), mediaKind = "ORIGINAL"))
        mutations.delete(mutations.preview("m:${m.id}"))
        assertNull(db.mediaItemDao().getById(m.id)); assertNotNull(db.mediaItemDao().getById(originalId))
        val kept = db.visionTurnDao().getById(v.id)!!
        assertNull(kept.thumbnailMediaId); assertEquals(v.thumbnailSha256, kept.thumbnailSha256)
        assertEquals("photo answer", kept.responseText); assertEquals("actual prompt", kept.prompt)
        assertTrue(pending().isEmpty()); assertTrue(LibraryFiles.scan(assets.photos).isEmpty())
        assertEquals("original", original.readText())
    }

    @Test fun `duplicate URI references retain shared bytes until final source removed`() = runBlocking {
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val file = File(java.net.URI(m.localUri))
        val duplicate = db.mediaItemDao().insert(m.copy(id = 0, localUri = file.path))
        assertTrue(mutations.preview("m:${m.id}").shared)
        mutations.delete(mutations.preview("m:${m.id}")); assertTrue(file.isFile)
        mutations.delete(mutations.preview("m:$duplicate")); assertFalse(file.exists())
    }

    @Test fun `stale preview from new answer correction title or new shared reference refuses without touching files`() = runBlocking {
        val raw = raw(); var preview = mutations.preview("u:$raw")
        turn(raw); refusal { mutations.delete(preview) }; assertNotNull(db.utteranceDao().getById(raw))
        preview = mutations.preview("u:$raw"); mutations.correct(raw, "new")
        refusal { mutations.delete(preview) }
        preview = mutations.preview("u:$raw"); mutations.title("u:$raw", "new")
        refusal { mutations.delete(preview) }
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        preview = mutations.preview("m:${m.id}"); db.mediaItemDao().insert(m.copy(id = 0))
        refusal { mutations.delete(preview) }; assertTrue(File(java.net.URI(m.localUri)).exists())
    }

    private class Crash : Error()
    @Test fun `crashes before commit after commit rename and unlink reconcile deterministically`() = runBlocking {
        for (point in listOf("BEFORE_COMMIT", "AFTER_COMMIT", "AFTER_RENAME", "AFTER_UNLINK")) {
            val v = vision(); val id = v.thumbnailMediaId!!; val m = db.mediaItemDao().getById(id)!!
            val injectedCleanup = LocalFileDeletionReconciler({ db }, assets, checkpoint = { if (it == point) throw Crash() })
            val injected = LibraryMutationRepository({ db }, assets, injectedCleanup, checkpoint = { if (it == point) throw Crash() })
            try { injected.delete(injected.preview("m:$id")); fail("expected crash") } catch (_: Crash) { }
            if (point == "BEFORE_COMMIT") {
                assertNotNull(db.mediaItemDao().getById(id)); assertTrue(File(java.net.URI(m.localUri)).exists())
                assertTrue(pending().isEmpty()); mutations.delete(mutations.preview("m:$id"))
            } else {
                assertNull(db.mediaItemDao().getById(id)); assertEquals(1, pending().size)
                cleanup.reconcile(); cleanup.reconcile()
                assertFalse(File(java.net.URI(m.localUri)).exists()); assertTrue(pending().isEmpty())
            }
        }
    }

    @Test fun `missing file deletes idempotently but replacement after missing preflight is blocked`() = runBlocking {
        val name = "${UUID.randomUUID()}.jpg"
        val file = assets.resolve(name)
        val ledger = PendingFileDeletionEntity(UUID.randomUUID().toString(), LibraryAssetStore.ROOT, name, queuedAtEpochMs = 1)
        db.pendingFileDeletionDao().enqueue(ledger)
        cleanup.reconcile(); assertTrue(pending().isEmpty())
        db.pendingFileDeletionDao().enqueue(ledger.copy(id = UUID.randomUUID().toString()))
        assets.photos.mkdir()
        file.writeText("replacement")
        cleanup.reconcile(); assertEquals("replacement", file.readText()); assertEquals("BLOCKED", pending().single().state)
    }

    @Test fun `identity mismatch and both-path ambiguity keep bytes and blocked ledger`() = runBlocking {
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val injected = LibraryMutationRepository({ db }, assets, cleanup, checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { injected.delete(injected.preview("m:${m.id}")) } catch (_: Crash) { }
        val row = pending().single(); val file = File(java.net.URI(m.localUri))
        file.writeText("replacement")
        cleanup.reconcile(); assertEquals("replacement", file.readText()); assertEquals("BLOCKED", pending().single().state)
        db.pendingFileDeletionDao().retryBlocked(row.id)
        assets.cleanupFile(row.id).writeText("also replacement")
        cleanup.reconcile(); assertTrue(file.exists()); assertEquals("also replacement", assets.cleanupFile(row.id).readText())
    }

    @Test fun `IO refusal retries at most three times and retains ledger without exception paths`() = runBlocking {
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val injected = LibraryMutationRepository({ db }, assets, cleanup, checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { injected.delete(injected.preview("m:${m.id}")) } catch (_: Crash) { }
        val unavailable = LibraryAssetStore(assets.photos.parentFile, durability = ProcessTestDurability) { throw IOException("secret/path") }
        val reconciler = LocalFileDeletionReconciler({ db }, unavailable)
        repeat(9) { reconciler.reconcile() }
        assertEquals(3, pending().single().attemptCount); assertEquals("BLOCKED", pending().single().state)
        assertEquals("IO_REFUSED", pending().single().lastErrorCode)
        assertTrue(File(java.net.URI(m.localUri)).isFile)
        cleanup.retry(pending().single().id) // The explicit owner retry succeeds after the fault disappears.
        assertTrue(pending().isEmpty()); assertFalse(File(java.net.URI(m.localUri)).exists())
    }

    @Test fun `null or closed DB permits zero cleanup and mutation fails closed`() = runBlocking {
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val injected = LibraryMutationRepository({ db }, assets, cleanup, checkpoint = { if (it == "AFTER_COMMIT") throw Crash() })
        try { injected.delete(injected.preview("m:${m.id}")) } catch (_: Crash) { }
        var fileCalls = 0
        val guarded = LibraryAssetStore(assets.photos.parentFile, durability = ProcessTestDurability) { fileCalls++; error("must not touch files") }
        LocalFileDeletionReconciler({ null }, guarded).reconcile()
        assertEquals(0, fileCalls); assertTrue(File(java.net.URI(m.localUri)).exists())
        val unavailable = LibraryMutationRepository({ null }, guarded, LocalFileDeletionReconciler({ null }, guarded))
        assertNotNull(unavailable.unavailableReason()); refusal { unavailable.title("m:${m.id}", "no") }
        db.close(); refusal { LocalFileDeletionReconciler({ db }, guarded).reconcile() }
        assertEquals(0, fileCalls); assertTrue(File(java.net.URI(m.localUri)).exists())
    }

    @Test fun `replacement at destructive boundary refuses TOCTOU before rename`() = runBlocking {
        val v = vision(); val m = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val file = File(java.net.URI(m.localUri))
        val guarded = LibraryAssetStore(assets.photos.parentFile, durability = ProcessTestDurability) { if (it == "RENAME") file.writeText("new bytes") }
        val reconciler = LocalFileDeletionReconciler({ db }, guarded)
        val repo = LibraryMutationRepository({ db }, guarded, reconciler)
        repo.delete(repo.preview("m:${m.id}"))
        assertEquals("new bytes", file.readText()); assertEquals("BLOCKED", pending().single().state)
    }

    @Test fun `asset coordinator serializes active save and deletion`() = runBlocking {
        val v = vision()
        val preview = mutations.preview("m:${v.thumbnailMediaId}")
        assets.coordinator.lock()
        val deleting = async(Dispatchers.IO) { mutations.delete(preview) }
        delay(50)
        assertFalse(deleting.isCompleted); assertNotNull(db.mediaItemDao().getById(v.thumbnailMediaId!!))
        assets.coordinator.unlock(); deleting.await(); assertNull(db.mediaItemDao().getById(v.thumbnailMediaId!!))
    }

    @Test fun `mixed search title correction historical edit and raw hits deduplicate without FTS rewrite`() = runBlocking {
        val id = raw("raw coffee")
        mutations.correct(id, "100%_coffee!"); mutations.correct(id, "latest words")
        mutations.title("u:$id", "owner coffee")
        val repo = LibraryRepository(flowOf(LibrarySources.from(db)), flowOf(emptyList()), temp.newFolder(), mutations = mutations)
        for (query in listOf("coffee", "100%_coffee!", "latest")) {
            val read = repo.observe(query).first { it is LibraryRead.Ready } as LibraryRead.Ready
            assertEquals(listOf("utterance:$id"), read.items.map { it.key })
            assertEquals("latest words", read.items.single().excerpt)
        }
    }

    @Test fun `failed vision indexing and crashes leave only ledger orphans never completed answers`() = runBlocking {
        for (point in listOf("AFTER_RESERVATION", "AFTER_SAVE_RENAME", "BEFORE_SAVE_COMMIT")) {
            val injected = LibraryMutationRepository({ db }, assets, cleanup,
                checkpoint = { if (it == point) throw Crash() })
            try { injected.saveVision(17, photo(), "prompt", VisionResponse("answer", provenance), 1, 2); fail("expected crash") }
            catch (_: Crash) { }
            assertTrue(db.visionTurnDao().recent(500).isEmpty()); assertTrue(db.mediaItemDao().references().isEmpty())
            assertEquals(1, pending().size)
            cleanup.reconcile(); assertTrue(pending().isEmpty()); assertTrue(LibraryFiles.scan(assets.photos).isEmpty())
        }
        refusal { mutations.saveVision(17, photo(), "prompt", VisionResponse("answer", provenance.copy(providerId = "")), 1, 2) }
        assertTrue(db.visionTurnDao().recent(500).isEmpty()); assertEquals(1, pending().size)
        cleanup.reconcile(); assertTrue(pending().isEmpty())
    }

    @Test fun `production projection uses stable per-media IDs for duplicate URI rows and Pinned is per source`() = runBlocking {
        val v = vision(); val media = db.mediaItemDao().getById(v.thumbnailMediaId!!)!!
        val duplicate = db.mediaItemDao().insert(media.copy(id = 0))
        mutations.pin("m:${media.id}", true)
        val repo = LibraryRepository(flowOf(LibrarySources.from(db)), flowOf(emptyList()), temp.newFolder(), mutations = mutations)
        val first = repo.observe().first { it is LibraryRead.Ready } as LibraryRead.Ready
        val files = first.items.filterIsInstance<LibraryItem.Asset>()
        assertEquals(setOf("media:${media.id}", "media:$duplicate"), files.map { it.key }.toSet())
        assertTrue(files.first { it.key == "media:${media.id}" }.metadata!!.pinned)
        assertNull(files.first { it.key == "media:$duplicate" }.metadata)
        assertEquals("m:${media.id}", files.first { it.key == "media:${media.id}" }.sourceKey)
    }

    @Test fun `large synthetic metadata and latest-correction projection preserves mixed search bounds`() = runBlocking {
        val began = System.nanoTime()
        db.withTransaction {
            repeat(5000) { n ->
                val id = raw("entry $n")
                db.momentMetadataDao().insert(MomentMetadataEntity("u:$id", utteranceId = id,
                    title = "title $n", createdAtEpochMs = 1, updatedAtEpochMs = 1))
                if (n % 10 == 0) db.utteranceCorrectionDao().append(id, "corrected $n", 2)
            }
        }
        val seeded = System.nanoTime()
        assertEquals(5000, db.momentMetadataDao().observeAll().first().size)
        assertEquals(500, db.utteranceCorrectionDao().observeLatest().first().size)
        assertEquals(201, db.utteranceCorrectionDao().searchSources("%corrected%", 201).first().size)
        println("Library mutation synthetic benchmark: 5000 metadata / 500 corrections; seedMs=${(seeded - began) / 1_000_000}; projectionMs=${(System.nanoTime() - seeded) / 1_000_000}")
    }

    @Test fun `older photo answers load in bounded pages and exact detail survives repository restart`() = runBlocking {
        val first = vision()
        db.withTransaction { repeat(500) { n -> db.visionTurnDao().insert(first.copy(id = 0, createdAtEpochMs = 100L + n)) } }
        val repo = LibraryRepository(flowOf(LibrarySources.from(db)), flowOf(emptyList()), temp.newFolder(), mutations = mutations)
        val initial = repo.observe().first { it is LibraryRead.Ready } as LibraryRead.Ready
        assertEquals(500, initial.items.filterIsInstance<LibraryItem.PhotoAnswer>().size)
        assertTrue(initial.limited)
        assertFalse(initial.items.any { it.key == "vision:${first.id}" })
        val restarted = LibraryMutationRepository({ db }, assets, cleanup)
        assertEquals(first.id, (restarted.detail("v:${first.id}") as LibraryItem.PhotoAnswer).row.id)
        repo.loadOlderPhotos()
        val older = repo.observe().first { it is LibraryRead.Ready } as LibraryRead.Ready
        assertEquals(501, older.items.filterIsInstance<LibraryItem.PhotoAnswer>().size)
        assertFalse(older.limited)
    }

    @Test fun `framework ancestor alias accepts vision save and curation but child link escape is refused`() = runBlocking {
        val physical = temp.newFolder("physical_data")
        val frameworkAlias = java.io.File(temp.root, "user0")
        val privateFiles = java.io.File(physical, "owner/files").apply { mkdirs() }
        fun link(link: java.io.File, target: java.io.File) {
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
                val p = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.absolutePath, target.absolutePath)
                    .redirectErrorStream(true).start()
                val output = p.inputStream.bufferedReader().readText()
                assertEquals(output, 0, p.waitFor())
            } else java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        }
        link(frameworkAlias, physical)
        val aliasedBase = java.io.File(frameworkAlias, "owner/files")
        val aliased = LibraryAssetStore(aliasedBase, durability = ProcessTestDurability)
        val reconciler = LocalFileDeletionReconciler({ db }, aliased)
        val repo = LibraryMutationRepository({ db }, aliased, reconciler)
        val retained = java.io.File(privateFiles, "retained_photos")
        try {
            assertTrue(aliased.available())
            val saved = repo.saveVision(17, photo(), "prompt", VisionResponse("answer", provenance), 1, 2)
            val turn = db.visionTurnDao().getById(saved)!!
            val media = db.mediaItemDao().getById(turn.thumbnailMediaId!!)!!
            val file = java.io.File(java.net.URI(media.localUri))
            assertEquals(java.io.File(privateFiles, "library_photos"), file.parentFile)
            assertEquals(file.name, aliased.relative(java.io.File(aliasedBase, "library_photos/${file.name}").path))
            val id = raw(); repo.title("u:$id", "owner title")
            assertEquals("owner title", db.momentMetadataDao().getByKey("u:$id")!!.title)
            java.nio.file.Files.move(aliased.photos.toPath(), retained.toPath())
            val outside = temp.newFolder("protected_outside")
            val kept = java.io.File(outside, file.name).apply { writeText("protected") }
            link(aliased.photos, outside)
            try {
                assertFalse(aliased.available())
                refusal { aliased.resolve(file.name) }
                assertEquals("protected", kept.readText())
                assertTrue(java.io.File(retained, file.name).isFile)
            } finally { java.nio.file.Files.delete(aliased.photos.toPath()) }
        } finally {
            if (retained.exists()) java.nio.file.Files.move(retained.toPath(), aliased.photos.toPath())
            java.nio.file.Files.delete(frameworkAlias.toPath())
        }
    }
}
