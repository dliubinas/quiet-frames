package com.cy01.companion.library

import com.cy01.data.db.Cy01Database
import com.cy01.data.db.PendingFileDeletionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException

/** No verified database means no filesystem access. A blocked row needs explicit retry. */
class LocalFileDeletionReconciler(
    private val database: () -> Cy01Database?,
    private val assets: LibraryAssetStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val checkpoint: (String) -> Unit = {},
    private val originals: ImportedOriginalStore? = null,
    private val onOriginalCleanup: () -> Unit = {},
) {
    init { require(originals == null || originals.coordinator === assets.coordinator) }

    suspend fun reconcile(explicitRetryId: String? = null, rootName: String? = null) = withContext(Dispatchers.IO) {
        val db = database() ?: return@withContext
        check(db.isOpen) { "Storage unavailable" }
        val originalCleaned = assets.coordinator.withLock {
            val dao = db.pendingFileDeletionDao()
            val rows = if (explicitRetryId == null) dao.pending(BATCH_SIZE) else
                listOfNotNull(dao.getById(explicitRetryId)?.takeIf { it.state == "PENDING" })
            reconcileRows(db, rows.filter { rootName == null || it.rootName == rootName }, explicitRetryId)
        }
        if (originalCleaned) onOriginalCleanup()
    }

    /** Confirmation already holds the shared guard; do not release it between commit and cleanup. */
    internal suspend fun reconcileOriginalLocked(id: String) {
        check(assets.coordinator.isLocked)
        val db = database()?.takeIf { it.isOpen } ?: return
        val row = db.pendingFileDeletionDao().getById(id) ?: return
        check(row.rootName == ImportedOriginalStore.ROOT)
        reconcileRows(db, listOf(row))
    }

    private suspend fun reconcileRows(db: Cy01Database, rows: List<PendingFileDeletionEntity>, explicitRetryId: String? = null): Boolean {
        var originalCleaned = false
        val dao = db.pendingFileDeletionDao()
        for (row in rows) {
            try {
                val root: LocalDeletionRoot = when (row.rootName) {
                    LibraryAssetStore.ROOT -> assets
                    ImportedOriginalStore.ROOT -> requireNotNull(originals)
                    else -> error("UNKNOWN_ROOT")
                }
                // Import activity is transient, not a failed cleanup attempt. Keep its ledger.
                if (root === originals && originals.refusal(row.relativePath) != null) continue
                check(row.attemptCount < MAX_ATTEMPTS || row.id == explicitRetryId)
                val expected = row.expectedSha256?.let { LibraryAssetStore.Identity(row.expectedSizeBytes!!, it) }
                // Complete DB reads before file operations; closed/unavailable DB performs no cleanup.
                val references = db.mediaItemDao().references()
                check(references.none { root.references(it.localUri, row.relativePath) })
                val source = root.identity(root.resolve(row.relativePath))
                val quarantine = root.identity(root.cleanupFile(row.id))
                check(source == null || quarantine == null) { "AMBIGUOUS" }
                check(source == null || source == expected) { "IDENTITY" }
                check(quarantine == null || quarantine == expected) { "IDENTITY" }
                if (source != null) {
                    root.quarantine(row.relativePath, row.id, requireNotNull(expected))
                    checkpoint("AFTER_RENAME")
                }
                if (source != null || quarantine != null) {
                    if (root === originals && originals.refusal(row.relativePath) != null) continue
                    root.unlink(row.id, requireNotNull(expected))
                    checkpoint("AFTER_UNLINK")
                }
                root.durableCleanupState()
                checkpoint("BEFORE_LEDGER_RETIRE")
                dao.finishCleanup(row.id)
                if (row.rootName == ImportedOriginalStore.ROOT) originalCleaned = true
                checkpoint("AFTER_LEDGER_RETIRE")
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                // Bounded codes; no paths, raw errors, text or secrets enter the ledger/log.
                val unsafe = failure is IllegalArgumentException || failure is IllegalStateException
                dao.recordAttempt(row.id, clock(), if (unsafe) "IDENTITY_OR_PATH_REFUSED" else "IO_REFUSED",
                    unsafe || row.attemptCount + 1 >= MAX_ATTEMPTS)
            }
        }
        return originalCleaned
    }

    suspend fun retry(id: String) {
        val db = database() ?: return
        val row = db.pendingFileDeletionDao().getById(id) ?: return
        db.pendingFileDeletionDao().retryBlocked(id)
        reconcile(id) // One explicit attempt; automatic attempts stay bounded, total count is retained.
    }

    companion object { const val BATCH_SIZE = 32; const val MAX_ATTEMPTS = 3 }
}
