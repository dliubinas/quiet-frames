package com.cy01.link

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class InvalidMediaListingException : IOException("Malformed media listing entry")

/**
 * Standard implementation of [MediaSyncService] over local HTTP against the glasses P2P server.
 *
 * Designed to enforce three constraints:
 * 1. Scoped cleartext: only requests to [session.glassesIpv4] are performed.
 * 2. Per-request socket binding: by accepting an injected [connectionFactory], Android can
 *    enforce per-socket interface binding without changing the process network,
 *    avoiding disruption to concurrent cellular/cloud calls. [connectionFactory] is
 *    deliberately **required**. Omitting the argument must fail at compile time to prevent
 *    an unbound connection over the default network.
 * 3. Security: strictly validates remote filenames to prevent path traversal attacks before
 *    creating local files.
 */
class HttpMediaSyncService(
    private val destinationDir: File,
    private val sessionProvider: (suspend () -> Result<TransferSession>)? = null,
    private val connectionFactory: (TransferSession, URL) -> HttpURLConnection,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionRelease: (TransferSession) -> Unit = {},
    /** Verification/metadata publication shares the final commit's cancellation boundary. */
    private val onFileCommitted: suspend (URI) -> Unit = {},
    /** Guarded import must not hide an extra malformed listing entry. Lab retains its parser. */
    private val rejectInvalidListing: Boolean = false,
    /** Shared with local deletion. Downloading never holds this guard. */
    private val commitLock: Mutex? = null,
) : MediaSyncService {

    override suspend fun enterTransferMode(): Result<TransferSession> {
        return sessionProvider?.invoke()
            ?: Result.failure(IllegalStateException("No transfer mode session provider configured"))
    }

    override fun listRemote(session: TransferSession): Flow<RemoteMediaItem> = flow {
        val configUrl = URI.create("http://${session.glassesIpv4}:${session.port}/files/media.config").toURL()
        val conn = connectionFactory(session, configUrl).apply {
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
        }

        try {
            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                throw IOException("Server returned HTTP $responseCode for media.config")
            }

            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                var characters = 0
                val line = StringBuilder()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val char = reader.read()
                    if (char == -1 && line.isEmpty()) break
                    check(++characters <= MAX_LIST_CHARACTERS) { "Media list too large" }
                    if (char != -1 && char != '\n'.code) {
                        check(line.length < MAX_FILENAME_LENGTH + 1) { "Media list line too long" }
                        line.append(char.toChar())
                        continue
                    }
                    val rawLine = line.toString()
                    line.clear()
                    val filename = rawLine.trim()
                    if (filename.isEmpty()) continue
                    if (!isValidMediaFilename(filename)) {
                        // A sole-file guard must see a malformed listing as a refusal,
                        // never as a filtered list that happens to contain one good JPEG.
                        if (rejectInvalidListing) throw InvalidMediaListingException()
                        continue
                    }
                    emit(RemoteMediaItem(filename = filename, sizeBytes = null))
                }
            }
        } finally {
            conn.disconnect()
        }
    }.flowOn(ioDispatcher)

    override suspend fun fetch(session: TransferSession, item: RemoteMediaItem): Result<URI> =
        withContext(ioDispatcher) {
            if (!isValidMediaFilename(item.filename)) {
                return@withContext Result.failure(
                    SecurityException("Disallowed or malformed media filename: ${item.filename}"),
                )
            }

            if (!destinationDir.exists() && !destinationDir.mkdirs()) {
                return@withContext Result.failure(
                    IOException("Failed to create destination directory: ${destinationDir.absolutePath}"),
                )
            }

            val targetFile = File(destinationDir, item.filename)
            if (targetFile.exists()) return@withContext Result.failure(IOException("File already imported: ${item.filename}"))
            var tempFile: File? = null

            val fileUrl = URI.create("http://${session.glassesIpv4}:${session.port}/files/${item.filename}").toURL()
            val conn = connectionFactory(session, fileUrl).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
            }

            try {
                val responseCode = conn.responseCode
                if (responseCode !in 200..299) {
                    return@withContext Result.failure(
                        IOException("HTTP $responseCode while fetching ${item.filename}"),
                    )
                }

                val partial = File.createTempFile("import-", ".tmp", destinationDir)
                tempFile = partial
                var total = 0L
                conn.inputStream.use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            total += read
                            check(total <= MAX_FILE_BYTES) { "Selected file exceeds local size limit" }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                val expectedLength = conn.contentLengthLong
                check(expectedLength < 0 || total == expectedLength) { "Incomplete media response" }
                currentCoroutineContext().ensureActive()
                // Same-directory move with no replacement; never overwrite an existing import.
                withContext(NonCancellable) {
                    suspend fun commit() {
                        check(!Files.exists(targetFile.toPath(), NOFOLLOW_LINKS)) { "File already imported" }
                        Files.move(partial.toPath(), targetFile.toPath())
                        onFileCommitted(targetFile.toURI())
                    }
                    val guard = commitLock
                    if (guard == null) commit() else guard.withLock { commit() }
                }

                Result.success(targetFile.toURI())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Result.failure(e)
            } finally {
                tempFile?.delete()
                conn.disconnect()
            }
        }

    override fun releaseTransfer(session: TransferSession) = sessionRelease(session)

    companion object {
        const val MAX_FILE_BYTES = 100L * 1024 * 1024
        private const val MAX_LIST_CHARACTERS = 128_000
        private const val MAX_FILENAME_LENGTH = 200
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 30_000

        private val SAFE_FILENAME_REGEX =
            Regex("^[a-zA-Z0-9_.-]+\\.(jpg|jpeg|mp4|avi|opus)$", RegexOption.IGNORE_CASE)

        /**
         * Validates that the filename has no path traversal elements and uses an allowed extension.
         */
        fun isValidMediaFilename(filename: String): Boolean {
            if (filename.isBlank() || filename.length > MAX_FILENAME_LENGTH) return false
            if (filename.contains("..") ||
                filename.contains('/') ||
                filename.contains('\\') ||
                filename.contains('\u0000')
            ) {
                return false
            }
            return SAFE_FILENAME_REGEX.matches(filename)
        }
    }
}
