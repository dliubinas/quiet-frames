package com.cy01.companion.library

import android.graphics.BitmapFactory
import androidx.room.withTransaction
import com.cy01.ai.VisionResponse
import com.cy01.data.db.*
import com.cy01.model.ImageRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

data class DeleteSnapshot(val row: Any, val links: List<Long>, val latestCorrection: Long?,
    val survivingReferences: List<Long>, val metadata: MomentMetadataEntity?)
data class DeletePreview(val key: String, val snapshot: DeleteSnapshot, val file: String?,
    val identity: LibraryAssetStore.Identity?, val retainedLinks: Int, val shared: Boolean)

/** Local-only mutations. Every selection is re-read in its transaction; source text is immutable. */
class LibraryMutationRepository(
    private val database: () -> Cy01Database?,
    val assets: LibraryAssetStore,
    val reconciler: LocalFileDeletionReconciler,
    private val clock: () -> Long = System::currentTimeMillis,
    private val checkpoint: (String) -> Unit = {},
) {
    fun unavailableReason(): String? = when {
        database()?.isOpen != true -> "Encrypted storage unavailable; changes are disabled."
        !assets.available() -> "Local storage unavailable; changes are disabled."
        else -> null
    }

    private fun db(): Cy01Database {
        check(unavailableReason() == null)
        return requireNotNull(database())
    }

    private fun parse(key: String): Pair<String, Long> {
        require(key.matches(Regex("[utmv]:[1-9][0-9]*")))
        return key.substringBefore(':') to key.substringAfter(':').toLong()
    }

    private suspend fun source(db: Cy01Database, key: String): Any {
        val (kind, id) = parse(key)
        return requireNotNull(when (kind) {
            "u" -> db.utteranceDao().getById(id)
            "t" -> db.assistantTurnDao().getById(id)
            "m" -> db.mediaItemDao().getById(id)
            else -> db.visionTurnDao().getById(id)
        }) { "Source removed" }
    }

    private suspend fun metadata(db: Cy01Database, key: String) {
        source(db, key)
        if (db.momentMetadataDao().getByKey(key) == null) {
            val (kind, id) = parse(key)
            db.momentMetadataDao().insert(MomentMetadataEntity(key,
                utteranceId = id.takeIf { kind == "u" }, turnId = id.takeIf { kind == "t" },
                mediaId = id.takeIf { kind == "m" }, visionId = id.takeIf { kind == "v" },
                createdAtEpochMs = clock(), updatedAtEpochMs = clock()))
        }
    }

    suspend fun title(key: String, title: String?) = withContext(Dispatchers.IO) {
        val db = db()
        db.withTransaction { metadata(db, key); check(db.momentMetadataDao().setTitle(key, title, clock()) == 1) }
    }

    suspend fun pin(key: String, pinned: Boolean) = withContext(Dispatchers.IO) {
        val db = db()
        db.withTransaction { metadata(db, key); check(db.momentMetadataDao().setPinned(key, pinned, clock()) == 1) }
    }

    suspend fun correct(utteranceId: Long, words: String): Long = withContext(Dispatchers.IO) {
        require(words.isNotBlank())
        val db = db()
        db.withTransaction { db.utteranceCorrectionDao().append(utteranceId, words, clock()) }
    }

    suspend fun correctionHistory(utteranceId: Long): List<UtteranceCorrectionEntity> = withContext(Dispatchers.IO) {
        try { database()?.utteranceCorrectionDao()?.history(utteranceId, 500).orEmpty() }
        catch (failure: Exception) { if (failure is CancellationException) throw failure; emptyList() }
    }

    /** Resolve a saved navigation identity directly, even when its older photo page is not loaded. */
    suspend fun detail(key: String): LibraryItem? = withContext(Dispatchers.IO) {
        val db = database()?.takeIf { it.isOpen } ?: return@withContext null
        try {
            val row = source(db, key)
            val meta = db.momentMetadataDao().getByKey(key)
            when (row) {
                is UtteranceEntity -> LibraryItem.Voice(row, meta, db.utteranceCorrectionDao().history(row.id, 1).firstOrNull())
                is AssistantTurnEntity -> LibraryItem.Answer(row, row.utteranceId?.let { detail("u:$it") as? LibraryItem.Voice }, meta)
                is MediaItemEntity -> {
                    val file = LibraryFiles.ownedFile(assets.photos, row.localUri) ?: LibraryFiles.ownedFile(
                        java.io.File(assets.photos.parentFile, "imported_media"), row.localUri)
                    LibraryItem.Asset("media:${row.id}", row.capturedAtEpochMs, file, file?.name ?: "Referenced file ${row.id}",
                        row.sizeBytes, row.mimeType.startsWith("image/"), false, listOf(row), meta)
                }
                is VisionTurnEntity -> LibraryItem.PhotoAnswer(row, row.thumbnailMediaId?.let { detail("m:$it") as? LibraryItem.Asset }, meta)
                else -> null
            }
        } catch (failure: Exception) { if (failure is CancellationException) throw failure; null }
    }

    /** A reviewed Ask draft creates a correction only for its exact durable final. Typed drafts stay unlinked. */
    suspend fun preparePrompt(utteranceId: Long?, words: String): Long? = withContext(Dispatchers.IO) {
        if (utteranceId == null) return@withContext null
        val db = db()
        db.withTransaction {
            val raw = requireNotNull(db.utteranceDao().getById(utteranceId))
            if (raw.text == words) null else db.utteranceCorrectionDao().append(utteranceId, words, clock())
        }
    }

    suspend fun preview(key: String): DeletePreview = withContext(Dispatchers.IO) {
        val db = db()
        assets.coordinator.withLock { db.withTransaction { preview(db, key) } }
    }

    private suspend fun preview(db: Cy01Database, key: String): DeletePreview {
        val row = source(db, key)
        val (kind, id) = parse(key)
        val links = when (kind) {
            "u" -> db.assistantTurnDao().observeForUtterance(id).first().map { it.id }
            "m" -> db.visionTurnDao().linkedIds(id)
            else -> emptyList()
        }
        val corrections = if (kind == "u") db.utteranceCorrectionDao().history(id, 1).firstOrNull()?.id else null
        val path = (row as? MediaItemEntity)?.let { assets.relative(it.localUri) }
        // External and legacy paths never confer cleanup authority. Their record can still be removed.
        val refs = if (path != null) db.mediaItemDao().references().filter {
            it.id != id && assets.references(it.localUri, path)
        }.map { it.id } else emptyList()
        val identity = path?.let { assets.identity(assets.resolve(it)) }
        return DeletePreview(key, DeleteSnapshot(row, links, corrections, refs, db.momentMetadataDao().getByKey(key)),
            path, identity, links.size, refs.isNotEmpty())
    }

    suspend fun delete(preview: DeletePreview) = withContext(Dispatchers.IO) {
        val db = db()
        assets.coordinator.withLock {
            db.withTransaction {
                val current = preview(db, preview.key)
                check(current == preview) { "Item changed; confirm a new preview" }
                if (current.file != null && !current.shared && db.pendingFileDeletionDao().forPath(LibraryAssetStore.ROOT, current.file) == null) {
                    checkpoint("BEFORE_DELETE_LEDGER_ENQUEUE")
                    db.pendingFileDeletionDao().enqueue(PendingFileDeletionEntity(UUID.randomUUID().toString(),
                        LibraryAssetStore.ROOT, current.file, current.identity?.hash, current.identity?.size, clock()))
                    checkpoint("AFTER_DELETE_LEDGER_ENQUEUE")
                }
                val (kind, id) = parse(current.key)
                when (kind) {
                    "u" -> db.utteranceDao().delete(requireNotNull(db.utteranceDao().getById(id)))
                    "t" -> check(db.assistantTurnDao().deleteLibraryItem(id) == 1)
                    "m" -> check(db.mediaItemDao().deleteLibraryItem(id) == 1)
                    "v" -> check(db.visionTurnDao().deleteLibraryItem(id) == 1)
                }
                checkpoint("BEFORE_COMMIT")
            }
            checkpoint("AFTER_COMMIT")
        }
        // An item/record deletion cannot trigger even previously queued original-file cleanup.
        reconciler.reconcile(rootName = LibraryAssetStore.ROOT)
    }

    /** Ledger reservation precedes all file writes, so failed saves/crashes leave explicit orphans. */
    suspend fun saveVision(photoId: Int, image: ImageRef, prompt: String, response: VisionResponse,
        requestedAt: Long, completedAt: Long): Long = withContext(Dispatchers.IO) {
        val db = db()
        assets.coordinator.withLock {
            val bytes = image.bytes.copyOf()
            require(bytes.size in 1..LibraryAssetStore.MAX_PHOTO_BYTES)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0)
            val identity = LibraryAssetStore.bytesIdentity(bytes)
            val path = "${UUID.randomUUID()}.jpg"
            val ledger = UUID.randomUUID().toString()
            checkpoint("BEFORE_RESERVATION")
            db.pendingFileDeletionDao().enqueue(PendingFileDeletionEntity(ledger, LibraryAssetStore.ROOT,
                path, identity.hash, identity.size, clock()))
            checkpoint("AFTER_RESERVATION")
            try {
                assets.write(path, ledger, bytes, identity)
                checkpoint("AFTER_SAVE_RENAME")
                val saved = db.withTransaction {
                    val photoSource = UUID.randomUUID().toString()
                    db.photoSourceDao().insert(PhotoSourceEntity(photoSource, protocolPhotoId = photoId,
                        observedAtEpochMs = image.provenance.capturedAtEpochMs))
                    val media = db.mediaItemDao().insert(MediaItemEntity.captured(null,
                        assets.resolve(path).toURI().toString(), image.provenance.capturedAtEpochMs, image, identity.size).copy(
                        mediaKind = "THUMBNAIL", sha256 = identity.hash, widthPx = bounds.outWidth, heightPx = bounds.outHeight,
                        photoSourceId = photoSource, sourceLinkBasis = "CAPTURE_EVENT", sentToCloud = true,
                        sentToCloudAtEpochMs = requestedAt, sentToProviderId = response.provenance.providerId))
                    val p = response.provenance
                    val id = db.visionTurnDao().insert(VisionTurnEntity(thumbnailMediaId = media,
                        thumbnailSourceKey = "m:$media", thumbnailSha256 = identity.hash,
                        thumbnailWidthPx = bounds.outWidth, thumbnailHeightPx = bounds.outHeight, prompt = prompt,
                        responseText = response.description, requestedAtEpochMs = requestedAt, createdAtEpochMs = completedAt,
                        providerId = p.providerId, modelId = p.modelId, latencyMs = p.latencyMs, residency = p.residency.name,
                        tokenCount = p.tokenCount))
                    metadata(db, "m:$media"); metadata(db, "v:$id")
                    checkpoint("BEFORE_SAVE_LEDGER_RETIRE")
                    db.pendingFileDeletionDao().finishCleanup(ledger)
                    checkpoint("AFTER_SAVE_LEDGER_RETIRE")
                    checkpoint("BEFORE_SAVE_COMMIT")
                    id
                }
                checkpoint("AFTER_SAVE_COMMIT")
                saved
            } catch (failure: Exception) {
                // Do not repeat any upload. The durable orphan is handled on the next local reconciliation.
                if (failure is CancellationException) throw failure
                throw failure
            }
        }
    }
}
