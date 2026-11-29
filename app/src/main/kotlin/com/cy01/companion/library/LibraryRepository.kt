package com.cy01.companion.library

import com.cy01.data.db.AssistantTurnEntity
import com.cy01.data.db.Cy01Database
import com.cy01.data.db.MediaItemEntity
import com.cy01.data.db.UtteranceEntity
import com.cy01.data.db.MomentMetadataEntity
import com.cy01.data.db.UtteranceCorrectionEntity
import com.cy01.data.db.VisionTurnEntity
import com.cy01.data.db.PendingFileDeletionEntity
import com.cy01.link.LocalMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import java.io.File
import java.net.URI
import java.io.IOException

/** Only read capabilities are exposed. No session, provider, settings, insert or import seam. */
data class LibrarySources(
    val utterances: Flow<List<UtteranceEntity>>,
    val turns: Flow<List<AssistantTurnEntity>>,
    val media: Flow<List<MediaItemEntity>>,
    val searchTranscripts: (String) -> Flow<List<UtteranceEntity>>,
    val searchAnswers: (String, Int) -> Flow<List<AssistantTurnEntity>>,
    val metadata: Flow<List<MomentMetadataEntity>> = flowOf(emptyList()),
    val corrections: Flow<List<UtteranceCorrectionEntity>> = flowOf(emptyList()),
    val vision: Flow<List<VisionTurnEntity>> = flowOf(emptyList()),
    val pending: Flow<List<PendingFileDeletionEntity>> = flowOf(emptyList()),
    val searchCorrections: (String, Int) -> Flow<List<Long>> = { _, _ -> flowOf(emptyList()) },
    val individualMedia: Boolean = false,
    val visionPage: ((Int) -> Flow<List<VisionTurnEntity>>)? = null,
) {
    companion object {
        fun from(db: Cy01Database) = LibrarySources(
            db.utteranceDao().observeAll(), db.assistantTurnDao().observeAll(), db.mediaItemDao().observeAll(),
            db.utteranceDao()::searchSanitized, db.assistantTurnDao()::searchText,
            db.momentMetadataDao().observeAll(), db.utteranceCorrectionDao().observeLatest(),
            db.visionTurnDao().observeRecent(500), db.pendingFileDeletionDao().observeAll(),
            db.utteranceCorrectionDao()::searchSources, true, db.visionTurnDao()::observeRecent,
        )
    }
}

sealed interface LibraryRead {
    data object Loading : LibraryRead
    data object Unavailable : LibraryRead
    data class Ready(val items: List<LibraryItem>, val totalSaved: Int, val limited: Boolean = false) : LibraryRead
}

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryRepository(
    private val sources: Flow<LibrarySources?>,
    private val localItems: Flow<List<LocalMediaItem>>,
    private val root: File,
    private val scan: () -> List<LocalMediaItem> = { LibraryFiles.scan(root) },
    val mutations: LibraryMutationRepository? = null,
    val originalDeletions: OriginalDeletionRepository? = null,
) {
    val previewReader = LibraryPreviewReader(root, mutations?.assets?.photos, mutations?.assets?.coordinator)
    val cleanup: Flow<List<PendingFileDeletionEntity>> = sources.flatMapLatest { it?.pending ?: flowOf(emptyList()) }
        .catch { emit(emptyList()) }
    private val refresh = MutableStateFlow(0L)
    private val photoLimit = MutableStateFlow(500)
    fun loadOlderPhotos() { photoLimit.update { if (it <= Int.MAX_VALUE - 501) it + 500 else it } }
    fun refresh() { refresh.value += 1 }

    fun observe(rawQuery: String = ""): Flow<LibraryRead> {
        val query = rawQuery.take(MAX_QUERY).trim()
        return refresh.flatMapLatest {
            sources.flatMapLatest { source ->
                if (source == null) flowOf(LibraryRead.Unavailable) else {
                    val files = localItems.map { coordinated ->
                        // Refresh is local and read-only, including when the directory is absent.
                        val scanned = scan()
                        (scanned + coordinated.filter { it.file.isFile }).distinctBy { it.file.canonicalPath }
                    }
                    val all = combine(source.utterances, source.turns, source.media, files) { voice, turns, media, local ->
                        projectLibrary(voice, turns, media, local, root, source.individualMedia, mutations?.assets?.photos)
                    }.let { base -> combine(base, source.metadata, source.corrections,
                        photoLimit.flatMapLatest { limit -> source.visionPage?.invoke(limit + 1) ?: source.vision }, source.pending) { items, metadata, corrections, vision, pending ->
                        val meta = metadata.associateBy { it.sourceKey }
                        val edits = corrections.associateBy { it.utteranceId }
                        val curated = items.map { item -> when (item) {
                            is LibraryItem.Voice -> item.copy(metadata = meta[item.sourceKey], correction = edits[item.row.id])
                            is LibraryItem.Answer -> item.copy(metadata = meta[item.sourceKey],
                                source = item.source?.let { it.copy(correction = edits[it.row.id]) })
                            is LibraryItem.Asset -> item.copy(metadata = meta[item.sourceKey])
                            is LibraryItem.PhotoAnswer -> item
                        } }.filterNot { item -> item is LibraryItem.Asset && item.records.isEmpty() &&
                            pending.any { row -> item.file?.let { file ->
                                when (row.rootName) {
                                    LibraryAssetStore.ROOT -> file.parentFile == mutations?.assets?.photos && file.name == row.relativePath
                                    ImportedOriginalStore.ROOT -> LibraryFiles.ownedFile(root, file.path)?.name == row.relativePath
                                    else -> false
                                }
                            } == true } }
                        curated + vision.take(photoLimit.value).map { row -> LibraryItem.PhotoAnswer(row,
                            curated.filterIsInstance<LibraryItem.Asset>().firstOrNull { asset -> asset.records.any { it.id == row.thumbnailMediaId } },
                            meta["v:${row.id}"]) }
                    } }
                    if (query.isEmpty()) all.map { LibraryRead.Ready(it, it.size, it.count { item -> item is LibraryItem.PhotoAnswer } >= photoLimit.value) } else {
                        combine(all, source.searchTranscripts(query), source.searchAnswers(literalLike(query), SEARCH_LIMIT + 1),
                            source.searchCorrections(literalLike(query), SEARCH_LIMIT + 1)) {
                            items, transcripts, answers, corrections ->
                            val voices = (transcripts.map { "utterance:${it.id}" } + corrections.map { "utterance:$it" }).toSet()
                            val replyKeys = answers.take(SEARCH_LIMIT).map { "turn:${it.id}" }.toSet()
                            val fileMatches = items.filterIsInstance<LibraryItem.Asset>()
                                .filter { it.name.contains(query, ignoreCase = true) }
                            val fileKeys = fileMatches.take(SEARCH_LIMIT).map { it.key }.toSet()
                            LibraryRead.Ready(items.filter { it.key in voices || it.key in replyKeys || it.key in fileKeys ||
                                it.metadata?.title?.contains(query, true) == true ||
                                it is LibraryItem.PhotoAnswer && (it.row.prompt.contains(query, true) || it.excerpt.contains(query, true)) },
                                items.size, answers.size > SEARCH_LIMIT || fileMatches.size > SEARCH_LIMIT || corrections.size > SEARCH_LIMIT ||
                                    items.count { it is LibraryItem.PhotoAnswer } >= photoLimit.value)
                        }
                    }
                }
            }.catch { emit(LibraryRead.Unavailable) }
        }.onStart { emit(LibraryRead.Loading) }.flowOn(Dispatchers.IO)
    }

    companion object {
        const val SEARCH_LIMIT = 200
        const val MAX_QUERY = 256
        fun literalLike(query: String) = "%" + query.replace("!", "!!").replace("%", "!%")
            .replace("_", "!_") + "%"
    }
}

/** Row/file identity only. Duplicate indexed paths form one file item, retaining every record. */
fun projectLibrary(
    utterances: List<UtteranceEntity>, turns: List<AssistantTurnEntity>, media: List<MediaItemEntity>,
    local: List<LocalMediaItem>, root: File,
    individualMedia: Boolean = false, photoRoot: File? = null,
): List<LibraryItem> {
    val voices = utterances.distinctBy { it.id }.map { LibraryItem.Voice(it) }
    val byId = voices.associateBy { it.row.id }
    val answers = turns.distinctBy { it.id }.map { LibraryItem.Answer(it, it.utteranceId?.let(byId::get)) }
    val localByPath = local.mapNotNull { item -> LibraryFiles.ownedFile(root, item.file.path)?.let { it.path to item } }.toMap()
    val mediaByKey = media.distinctBy { it.id }.groupBy {
        if (individualMedia) "media:${it.id}" else LibraryFiles.ownedFile(root, it.localUri)?.let { file -> "file:${file.path}" } ?: "media:${it.id}"
    }
    val indexed = media.mapNotNull { LibraryFiles.ownedFile(root, it.localUri)?.path }.toSet()
    val keys = mediaByKey.keys + localByPath.keys.filter { !individualMedia || it !in indexed }.map { "file:$it" }
    val files = keys.map { key ->
        val rows = mediaByKey[key].orEmpty().sortedBy { it.id }
        val file = if (key.startsWith("file:")) File(key.removePrefix("file:")) else rows.firstOrNull()?.let {
            LibraryFiles.ownedFile(root, it.localUri) ?: photoRoot?.let { photo -> LibraryFiles.ownedFile(photo, it.localUri) }
        }
        val scanned = file?.let { localByPath[it.path] }
        val capture = rows.maxOfOrNull { it.capturedAtEpochMs }?.takeIf { it > 0 }
        val name = scanned?.name ?: file?.name ?: "Referenced file ${rows.first().id}"
        LibraryItem.Asset(key, capture ?: scanned?.lastModifiedEpochMs ?: 0, file, name,
            scanned?.sizeBytes ?: rows.firstOrNull()?.sizeBytes,
            scanned?.isPhoto == true || rows.any { it.mimeType.startsWith("image/") } ||
                name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp"),
            capture == null, rows)
    }
    return (voices + answers + files).sortedWith(compareByDescending<LibraryItem> { it.time }.thenBy { it.key })
}

object LibraryFiles {
    /** No creation, indexing, write, or remote fallback. Null listFiles is a failure, not empty history. */
    fun scan(root: File): List<LocalMediaItem> {
        if (!root.exists()) return emptyList()
        if (!root.isDirectory || !root.canRead()) throw IOException("Local storage unavailable")
        return (root.listFiles() ?: throw IOException("Local storage unavailable"))
            .filter { it.isFile && !it.name.endsWith(".tmp") && ownedFile(root, it.path) != null }
            .map { file ->
                val extension = file.extension.lowercase()
                LocalMediaItem(file, file.name, file.length(), extension in setOf("jpg", "jpeg", "png", "webp"),
                    extension in setOf("mp4", "avi"), file.lastModified())
            }
    }

    fun ownedFile(root: File, path: String): File? = try {
        val file = if (path.startsWith("file:")) File(URI(path)) else File(path)
        val canonical = file.canonicalFile
        canonical.takeIf { file.isAbsolute && root.canonicalFile == root.absoluteFile && file.canonicalFile == file.absoluteFile &&
            !java.nio.file.Files.isSymbolicLink(file.toPath()) && it.toPath().startsWith(root.canonicalFile.toPath()) && it != root.canonicalFile }
    } catch (_: Exception) { null }
}
