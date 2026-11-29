package com.cy01.companion.library

import com.cy01.link.HttpMediaSyncService
import com.cy01.link.MediaSyncState
import com.cy01.companion.media.OnePhotoImportState
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.sync.Mutex

/** Snapshot read again under the mutation lock, including the result still visible in Import. */
data class OriginalImportActivity(
    val sync: MediaSyncState,
    val onePhoto: OnePhotoImportState,
    val busy: Boolean = false,
    val checking: Boolean = false,
    val permissionPending: Boolean = false,
    val savedPhoto: File? = null,
) {
    val importing: Boolean get() = (sync !is MediaSyncState.Idle && sync !is MediaSyncState.Completed &&
        sync !is MediaSyncState.Failed) || when (onePhoto) {
            OnePhotoImportState.Running -> true
            OnePhotoImportState.Ready, is OnePhotoImportState.Finished, is OnePhotoImportState.Failed,
            is OnePhotoImportState.Canceled, is OnePhotoImportState.ListingMismatch,
            is OnePhotoImportState.TransportUnresponsive -> false
        } || busy || checking || permissionPending
}

/** Authority for one imported original; deliberately separate from UUID-only small Library photos. */
class ImportedOriginalStore(
    frameworkDirectory: File,
    val coordinator: Mutex,
    private val importActivity: () -> OriginalImportActivity,
    private val durability: LibraryDurability = AndroidLibraryDurability,
    private val checkpoint: (String) -> Unit = {},
    private val beforeOperation: (String) -> Unit = {},
) : LocalDeletionRoot {
    private val frameworkBase = frameworkDirectory.absoluteFile
    private val filesDir = frameworkDirectory.toPath().toRealPath().toFile()
    val originals = File(filesDir, "imported_media")
    val quarantine = File(filesDir, "imported_media_cleanup")

    fun available(): Boolean = try {
        checkDirectory(filesDir)
        filesDir.canWrite() && listOf(originals, quarantine).all {
            attributes(it) == null || checkDirectory(it).canWrite()
        }
    } catch (_: Exception) { false }

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    private fun checkDirectory(dir: File): File {
        val path = dir.toPath().toAbsolutePath().normalize()
        if (!path.startsWith(filesDir.toPath())) throw IOException("UNSAFE_PATH")
        var current: java.nio.file.Path? = path
        while (current != null) {
            val attributes = Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attributes.isSymbolicLink || attributes.isOther) throw IOException("UNSAFE_PATH")
            if (current == filesDir.toPath()) break
            current = current.parent
        }
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) || path.toRealPath() != path || dir.canonicalFile.toPath() != path)
            throw IOException("UNSAFE_PATH")
        return dir
    }

    private fun safeChild(root: File, name: String): File {
        check(root == originals || root == quarantine)
        if (attributes(root) != null) checkDirectory(root) else checkDirectory(filesDir)
        val file = File(root, name)
        attributes(file)?.let { attributes ->
            if (!attributes.isRegularFile || attributes.isSymbolicLink || attributes.isOther ||
                file.canonicalFile != file.absoluteFile) throw IOException("UNSAFE_PATH")
        }
        return file
    }

    override fun resolve(relative: String): File {
        require(HttpMediaSyncService.isValidMediaFilename(relative) && !relative.endsWith(".tmp", true))
        checkDirectory(filesDir)
        return safeChild(originals, relative)
    }

    override fun cleanupFile(id: String): File {
        require(UUID.fromString(id).toString() == id)
        checkDirectory(filesDir)
        return safeChild(quarantine, "$id.deleted")
    }

    /** Absolute exact child paths only; pinning permits only the framework's own system alias. */
    fun relative(uri: String): String? = try {
        val file = if (uri.startsWith("file:")) File(java.net.URI(uri)) else File(uri)
        val candidate = resolve(file.name)
        val frameworkCandidate = File(File(frameworkBase, "imported_media"), file.name)
        file.takeIf { it.isAbsolute && (it.absoluteFile == candidate.absoluteFile ||
            (it.absoluteFile == frameworkCandidate && frameworkBase.toPath().toRealPath() == filesDir.toPath())) }?.name
    } catch (_: Exception) { null }

    override fun references(uri: String, relative: String): Boolean = try {
        val file = if (uri.startsWith("file:")) File(java.net.URI(uri)) else File(uri)
        // Unknown/relative references cannot establish that the file is unshared.
        !file.isAbsolute || file.canonicalFile == resolve(relative).canonicalFile
    } catch (_: Exception) { true }

    fun refusal(relative: String): String? {
        val activity = importActivity()
        if (activity.importing) return "Importing; wait until all imports and cleanup finish."
        val saved = activity.savedPhoto ?: return null
        return if (references(saved.toURI().toString(), relative))
            "This file is the visible import result; it can't be deleted while that result is retained." else null
    }

    override fun identity(file: File): LibraryAssetStore.Identity? {
        // Validate even missing paths: absence outside our authority must never retire a ledger row.
        val parent = requireNotNull(file.parentFile)
        if (parent == originals) require(resolve(file.name) == file) else {
            require(parent == quarantine && file.name.endsWith(".deleted"))
            require(cleanupFile(file.name.removeSuffix(".deleted")) == file)
        }
        val checked = safeChild(parent, file.name)
        val before = attributes(checked) ?: return null
        check(before.size() in 1..HttpMediaSyncService.MAX_FILE_BYTES) { "IDENTITY_CHANGED" }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        Files.newByteChannel(checked.toPath(), setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            val buffer = ByteBuffer.allocate(8192)
            while (true) {
                val read = channel.read(buffer)
                if (read < 0) break
                total += read
                check(total <= HttpMediaSyncService.MAX_FILE_BYTES) { "IDENTITY_CHANGED" }
                buffer.flip(); digest.update(buffer); buffer.clear()
            }
        }
        val after = Files.readAttributes(checked.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(before.fileKey() == after.fileKey() && before.size() == after.size() && total == after.size() &&
            before.lastModifiedTime() == after.lastModifiedTime()) { "IDENTITY_CHANGED" }
        safeChild(parent, file.name)
        return LibraryAssetStore.Identity(total, digest.digest().joinToString("") { "%02x".format(it) })
    }

    override fun quarantine(relative: String, id: String, expected: LibraryAssetStore.Identity) {
        check(refusal(relative) == null)
        checkDirectory(filesDir)
        if (attributes(quarantine) == null && !quarantine.mkdir()) throw IOException("STORAGE_UNAVAILABLE")
        checkDirectory(quarantine)
        syncDirectory(filesDir, "CREATE_IMPORTED_MEDIA_CLEANUP")
        beforeOperation("RENAME")
        val source = resolve(relative)
        check(identity(source) == expected && identity(cleanupFile(id)) == null) { "IDENTITY_CHANGED" }
        FileChannel.open(source.toPath(), WRITE, NOFOLLOW_LINKS).use { channel ->
            checkpoint("BEFORE_DELETE_FILE_SYNC"); durability.file(channel, source); checkpoint("AFTER_DELETE_FILE_SYNC")
        }
        check(refusal(relative) == null)
        check(identity(resolve(relative)) == expected && identity(cleanupFile(id)) == null) { "IDENTITY_CHANGED" }
        Files.move(resolve(relative).toPath(), cleanupFile(id).toPath(), ATOMIC_MOVE)
        check(identity(cleanupFile(id)) == expected) { "IDENTITY_CHANGED" }
        syncDirectory(quarantine, "DELETE_DESTINATION")
        syncDirectory(originals, "DELETE_SOURCE")
    }

    override fun unlink(id: String, expected: LibraryAssetStore.Identity) {
        beforeOperation("UNLINK")
        check(identity(cleanupFile(id)) == expected) { "IDENTITY_CHANGED" }
        Files.delete(cleanupFile(id).toPath()) // Exactly one verified regular file; never recursive.
        syncDirectory(quarantine, "UNLINK")
    }

    private fun syncDirectory(directory: File, stage: String) {
        checkpoint("BEFORE_${stage}_SYNC")
        durability.directory(checkDirectory(directory))
        checkpoint("AFTER_${stage}_SYNC")
    }

    override fun durableCleanupState() {
        syncDirectory(filesDir, "CLEANUP_PARENT")
        if (attributes(originals) != null) syncDirectory(originals, "CLEANUP_ORIGINALS")
        if (attributes(quarantine) != null) syncDirectory(quarantine, "CLEANUP_QUARANTINE")
    }

    companion object { const val ROOT = "IMPORTED_MEDIA" }
}
