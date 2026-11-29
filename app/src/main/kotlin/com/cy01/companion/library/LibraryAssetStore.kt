package com.cy01.companion.library

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.sync.Mutex

/** The only writers of Library photos share this coordinator. Originals/imports are read-only here. */
class LibraryAssetStore(frameworkDirectory: File,
    private val durability: LibraryDurability = AndroidLibraryDurability,
    private val checkpoint: (String) -> Unit = {},
    private val beforeOperation: (String) -> Unit = {}) : LocalDeletionRoot {
    // Only the framework base is trusted to contain system-managed aliases. Pin it once.
    private val frameworkBase = frameworkDirectory.absoluteFile
    private val filesDir = frameworkDirectory.toPath().toRealPath().toFile()
    val coordinator = Mutex()
    val photos = File(filesDir, "library_photos")
    val quarantine = File(filesDir, "library_cleanup")
    data class Identity(val size: Long, val hash: String)
    data class Owned(val relativePath: String, val identity: Identity)

    fun available(): Boolean = try {
        checkDirectory(filesDir)
        listOf(photos, quarantine).all { !Files.exists(it.toPath(), NOFOLLOW_LINKS) || (checkDirectory(it).canWrite()) } && filesDir.canWrite()
    } catch (_: Exception) { false }

    private fun checkDirectory(dir: File): File {
        val path = dir.toPath().toAbsolutePath().normalize()
        if (!path.startsWith(filesDir.toPath())) throw IOException("UNSAFE_PATH")
        var current: java.nio.file.Path? = path
        while (current != null) {
            if (Files.isSymbolicLink(current) || Files.readAttributes(current,
                    java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS).isOther)
                throw IOException("UNSAFE_PATH")
            if (current == filesDir.toPath()) break
            current = current.parent
        }
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) || path.toRealPath() != path || dir.canonicalFile.toPath() != path)
            throw IOException("UNSAFE_PATH")
        return dir
    }

    private fun directory(dir: File): File {
        checkDirectory(filesDir)
        if (!dir.exists() && !dir.mkdir()) throw IOException("STORAGE_UNAVAILABLE")
        val checked = checkDirectory(dir)
        syncDirectory(filesDir, "CREATE_${dir.name.uppercase()}")
        return checked
    }

    /** Single-component names only: no URI, drive, UNC, separator, traversal or arbitrary root. */
    override fun resolve(relative: String): File {
        require(relative.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.jpg")))
        checkDirectory(filesDir)
        return safeChild(photos, relative)
    }

    override fun cleanupFile(id: String): File {
        require(UUID.fromString(id).toString() == id)
        checkDirectory(filesDir)
        return safeChild(quarantine, "$id.jpg")
    }

    private fun safeChild(root: File, name: String): File {
        if (root != photos && root != quarantine) throw IOException("UNSAFE_PATH")
        if (Files.exists(root.toPath(), NOFOLLOW_LINKS)) checkDirectory(root) else checkDirectory(requireNotNull(root.parentFile))
        val file = File(root, name)
        val path = file.toPath()
        if (Files.exists(path, NOFOLLOW_LINKS) && (!Files.isRegularFile(path, NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(path) || file.canonicalFile != file.absoluteFile)) throw IOException("UNSAFE_PATH")
        return file
    }

    fun relative(uri: String): String? = try {
        val file = if (uri.startsWith("file:")) File(java.net.URI(uri)) else File(uri)
        val candidate = resolve(file.name)
        val frameworkCandidate = File(File(frameworkBase, "library_photos"), file.name)
        file.takeIf { it.isAbsolute && (it.absoluteFile == candidate.absoluteFile ||
            (it.absoluteFile == frameworkCandidate && frameworkBase.toPath().toRealPath() == filesDir.toPath())) }?.name
    } catch (_: Exception) { null }

    override fun identity(file: File): Identity? {
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return null
        val checked = safeChild(requireNotNull(file.parentFile), file.name)
        val before = Files.readAttributes(checked.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(before.size() in 1..MAX_PHOTO_BYTES.toLong()) { "IDENTITY_CHANGED" }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newByteChannel(checked.toPath(), setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            val buffer = java.nio.ByteBuffer.allocate(8192)
            while (channel.read(buffer) > 0) { buffer.flip(); digest.update(buffer); buffer.clear() }
        }
        val after = Files.readAttributes(checked.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (before.fileKey() != after.fileKey() || before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime())
            throw IOException("IDENTITY_CHANGED")
        safeChild(requireNotNull(file.parentFile), file.name)
        return Identity(after.size(), digest.digest().joinToString("") { "%02x".format(it) })
    }

    override fun references(uri: String, relative: String): Boolean = try {
        val file = if (uri.startsWith("file:")) File(java.net.URI(uri)) else File(uri)
        file.canonicalFile == resolve(relative).canonicalFile
    } catch (_: Exception) { true } // An unreadable/ambiguous reference blocks cleanup.

    fun write(relative: String, ledgerId: String, bytes: ByteArray, expected: Identity) {
        require(bytes.size in 1..MAX_PHOTO_BYTES)
        directory(photos)
        directory(quarantine)
        val target = resolve(relative)
        val temp = cleanupFile(ledgerId)
        java.nio.channels.FileChannel.open(temp.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
            val buffer = java.nio.ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            checkpoint("BEFORE_SAVE_FILE_SYNC")
            durability.file(channel, temp)
            checkpoint("AFTER_SAVE_FILE_SYNC")
        }
        syncDirectory(quarantine, "SAVE_TEMP_ENTRY")
        check(identity(temp) == expected)
        check(!Files.exists(resolve(relative).toPath(), NOFOLLOW_LINKS))
        Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE)
        check(identity(resolve(relative)) == expected)
        syncDirectory(photos, "SAVE_DESTINATION")
        syncDirectory(quarantine, "SAVE_SOURCE")
    }

    override fun quarantine(relative: String, id: String, expected: Identity) {
        directory(quarantine)
        beforeOperation("RENAME")
        val source = resolve(relative)
        val target = cleanupFile(id)
        check(identity(source) == expected && identity(target) == null)
        syncFile(source, "DELETE_FILE")
        // Re-resolve immediately at the destructive boundary. Every app writer holds coordinator.
        Files.move(resolve(relative).toPath(), cleanupFile(id).toPath(), ATOMIC_MOVE)
        check(identity(cleanupFile(id)) == expected)
        syncDirectory(quarantine, "DELETE_DESTINATION")
        syncDirectory(photos, "DELETE_SOURCE")
    }

    override fun unlink(id: String, expected: Identity) {
        beforeOperation("UNLINK")
        check(identity(cleanupFile(id)) == expected)
        Files.delete(cleanupFile(id).toPath()) // One verified regular file, never recursive.
        syncDirectory(quarantine, "UNLINK")
    }

    private fun syncFile(file: File, stage: String) {
        val checked = safeChild(requireNotNull(file.parentFile), file.name)
        java.nio.channels.FileChannel.open(checked.toPath(), WRITE, NOFOLLOW_LINKS).use { channel ->
            checkpoint("BEFORE_${stage}_SYNC")
            durability.file(channel, checked)
            checkpoint("AFTER_${stage}_SYNC")
        }
    }

    private fun syncDirectory(directory: File, stage: String) {
        checkpoint("BEFORE_${stage}_SYNC")
        durability.directory(checkDirectory(directory))
        checkpoint("AFTER_${stage}_SYNC")
    }

    /** Also used on missing-file retry: an earlier visible unlink might not yet be durable. */
    override fun durableCleanupState() {
        syncDirectory(filesDir, "CLEANUP_PARENT")
        if (Files.exists(photos.toPath(), NOFOLLOW_LINKS)) syncDirectory(photos, "CLEANUP_PHOTOS")
        if (Files.exists(quarantine.toPath(), NOFOLLOW_LINKS)) syncDirectory(quarantine, "CLEANUP_QUARANTINE")
    }

    companion object {
        const val ROOT = "LIBRARY_PHOTOS"
        const val MAX_PHOTO_BYTES = 4 * 1024 * 1024
        fun bytesIdentity(bytes: ByteArray) = Identity(bytes.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    }
}
