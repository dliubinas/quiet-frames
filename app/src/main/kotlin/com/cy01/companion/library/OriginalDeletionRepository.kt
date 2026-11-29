package com.cy01.companion.library

import androidx.room.withTransaction
import com.cy01.data.db.Cy01Database
import com.cy01.data.db.MediaItemEntity
import com.cy01.data.db.PendingFileDeletionEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

data class OriginalSelection(val uri: String, val mediaId: Long?)
data class OriginalDeletePreview(val selection: OriginalSelection, val name: String,
    val identity: LibraryAssetStore.Identity, val record: MediaItemEntity?, val retainedAnswers: List<Long>)

class OriginalDeletionRefused(message: String) : IllegalStateException(message)

/** Local capability only: no importer, transport, provider or device actions are available here. */
class OriginalDeletionRepository(
    private val database: () -> Cy01Database?,
    val originals: ImportedOriginalStore,
    private val reconciler: LocalFileDeletionReconciler,
    importChanges: Flow<Unit> = flowOf(Unit),
    private val refreshLocalItems: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val checkpoint: (String) -> Unit = {},
) {
    val availabilityChanges: Flow<Unit> = merge(importChanges, flow {
        val db = database()?.takeIf { it.isOpen }
        if (db == null) emit(Unit) else emitAll(combine(db.mediaItemDao().observeAll(),
            db.pendingFileDeletionDao().observeAll()) { _, _ -> Unit })
    }).catch { emit(Unit) }
    private fun db(): Cy01Database = database()?.takeIf { it.isOpen }
        ?: throw OriginalDeletionRefused("Encrypted storage unavailable; original deletion is disabled.")

    fun selection(item: LibraryItem.Asset): OriginalSelection? {
        val record = item.records.singleOrNull()
        if (item.records.size > 1) return null
        val uri = record?.localUri ?: item.file?.toURI()?.toString() ?: return null
        // This only selects the root. Preview separately validates even unsafe/unreadable cards.
        val file = try { if (uri.startsWith("file:")) java.io.File(java.net.URI(uri)) else java.io.File(uri) }
            catch (_: Exception) { return null }
        return OriginalSelection(uri, record?.id).takeIf { file.parentFile?.name == "imported_media" }
    }

    private fun checkedName(selection: OriginalSelection): String {
        if (!originals.available()) throw OriginalDeletionRefused("Local storage unavailable; original deletion is disabled.")
        return originals.relative(selection.uri)
            ?: throw OriginalDeletionRefused("Local storage unavailable or file path unsafe; original deletion is disabled.")
    }

    private suspend fun preview(db: Cy01Database, selection: OriginalSelection): OriginalDeletePreview {
        val name = checkedName(selection)
        originals.refusal(name)?.let { throw OriginalDeletionRefused(it) }
        val record = selection.mediaId?.let { db.mediaItemDao().getById(it)
            ?: throw OriginalDeletionRefused("Item changed; confirm a new preview") }
        if (record != null && originals.relative(record.localUri) != name)
            throw OriginalDeletionRefused("Item changed; confirm a new preview")
        val references = db.mediaItemDao().references().filter { originals.references(it.localUri, name) }
        if (references.any { it.id != record?.id })
            throw OriginalDeletionRefused("Shared file; another saved item references this original.")
        if (db.pendingFileDeletionDao().forPath(ImportedOriginalStore.ROOT, name) != null)
            throw OriginalDeletionRefused("Original cleanup is already pending; refresh the Library.")
        val identity = try { originals.identity(originals.resolve(name)) } catch (_: Exception) { null }
            ?: throw OriginalDeletionRefused("Local storage unavailable or file unreadable; original deletion is disabled.")
        return OriginalDeletePreview(selection, name, identity, record,
            record?.let { db.visionTurnDao().linkedIds(it.id) }.orEmpty())
    }

    suspend fun preview(selection: OriginalSelection): OriginalDeletePreview = withContext(Dispatchers.IO) {
        originals.coordinator.withLock { val db = db(); db.withTransaction { preview(db, selection) } }
    }

    /** Read-only availability uses the same lower-layer guard as confirmation. */
    suspend fun unavailableReason(selection: OriginalSelection): String? = try { preview(selection); null }
        catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            (failure as? OriginalDeletionRefused)?.message ?: "Local storage unavailable; original deletion is disabled."
        }

    /** Returns true only after durable cleanup retired its ledger; otherwise the file stays tracked. */
    suspend fun delete(preview: OriginalDeletePreview): Boolean = withContext(Dispatchers.IO) {
        val complete = originals.coordinator.withLock {
            val db = db()
            val ledgerId = UUID.randomUUID().toString()
            db.withTransaction {
                val current = preview(db, preview.selection)
                if (current != preview) throw OriginalDeletionRefused("Item changed; confirm a new preview")
                originals.refusal(current.name)?.let { throw OriginalDeletionRefused(it) }
                checkpoint("BEFORE_DELETE_LEDGER_ENQUEUE")
                db.pendingFileDeletionDao().enqueue(PendingFileDeletionEntity(ledgerId, ImportedOriginalStore.ROOT,
                    current.name, current.identity.hash, current.identity.size, clock()))
                checkpoint("AFTER_DELETE_LEDGER_ENQUEUE")
                current.record?.let { check(db.mediaItemDao().deleteLibraryItem(it.id) == 1) }
                checkpoint("BEFORE_COMMIT")
            }
            checkpoint("AFTER_COMMIT")
            reconciler.reconcileOriginalLocked(ledgerId)
            db.pendingFileDeletionDao().getById(ledgerId) == null
        }
        refreshLocalItems()
        complete
    }
}
