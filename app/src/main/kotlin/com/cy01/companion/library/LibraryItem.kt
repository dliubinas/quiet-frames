package com.cy01.companion.library

import com.cy01.data.db.AssistantTurnEntity
import com.cy01.data.db.MediaItemEntity
import com.cy01.data.db.UtteranceEntity
import com.cy01.data.db.MomentMetadataEntity
import com.cy01.data.db.UtteranceCorrectionEntity
import com.cy01.data.db.VisionTurnEntity
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.time.DayOfWeek

enum class LibraryType(val label: String) { ALL("All"), VOICE("Voice"), ANSWERS("Answers"), FILES("Files") }
enum class LibraryRange { DAY, WEEK, ALL }

sealed interface LibraryItem {
    val key: String
    val time: Long
    val type: LibraryType
    val title: String
    val excerpt: String
    val provenance: String
    val metadata: MomentMetadataEntity? get() = null
    val sourceKey: String? get() = when (this) {
        is Voice -> "u:${row.id}"
        is Answer -> "t:${row.id}"
        is Asset -> records.singleOrNull()?.let { "m:${it.id}" }
        is PhotoAnswer -> "v:${row.id}"
    }
    val storageLabel: String get() = if (this is Asset) "Local file reference" else "Saved on this phone"

    data class Voice(val row: UtteranceEntity, override val metadata: MomentMetadataEntity? = null,
        val correction: UtteranceCorrectionEntity? = null) : LibraryItem {
        override val key = "utterance:${row.id}"
        override val time = row.startedAtEpochMs
        override val type = LibraryType.VOICE
        override val title = metadata?.title ?: "Voice transcript"
        override val excerpt = correction?.correctedText ?: row.text
        override val provenance = listOf(
            row.asrProviderId?.let { "Recognizer: $it · ${row.asrModelId ?: "model not recorded"}" }
                ?: "Recognizer not recorded",
            "Capture: ${row.captureOrigin} · recorded policy: ${row.residency}",
            uploadHistory(row.sentToCloud, row.sentToProviderId, row.sentToCloudAtEpochMs),
        ).joinToString("\n")
    }

    data class Answer(val row: AssistantTurnEntity, val source: Voice?,
        override val metadata: MomentMetadataEntity? = null) : LibraryItem {
        override val key = "turn:${row.id}"
        override val time = row.createdAtEpochMs
        override val type = LibraryType.ANSWERS
        override val title = metadata?.title ?: "Saved answer"
        override val excerpt = row.responseText
        override val provenance = "${row.providerId} · ${row.modelId} · ${row.latencyMs} ms\n" +
            "Recorded processing: ${row.residency}" + (row.tokenCount?.let { " · $it tokens" } ?: "")
    }

    data class Asset(
        override val key: String, override val time: Long, val file: File?,
        val name: String, val sizeBytes: Long?, val isPhoto: Boolean,
        val fileTime: Boolean, val records: List<MediaItemEntity>,
        override val metadata: MomentMetadataEntity? = null,
    ) : LibraryItem {
        override val type = LibraryType.FILES
        override val title = metadata?.title ?: name
        override val excerpt = "${sizeBytes?.let { "$it bytes" } ?: "Size not recorded"} · " +
            if (fileTime) "File modification time" else "Recorded capture time"
        override val provenance = if (records.isEmpty()) "Local file · source and upload history not recorded"
            else records.joinToString("\n") {
                "Capture: ${it.captureOrigin} · recorded policy: ${it.residency}\n" +
                    uploadHistory(it.sentToCloud, it.sentToProviderId, it.sentToCloudAtEpochMs)
            }
    }

    data class PhotoAnswer(val row: VisionTurnEntity, val source: Asset?,
        override val metadata: MomentMetadataEntity? = null) : LibraryItem {
        override val key = "vision:${row.id}"
        override val time = row.createdAtEpochMs
        override val type = LibraryType.ANSWERS
        override val title = metadata?.title ?: "Photo answer"
        override val excerpt = row.responseText
        override val provenance = "${row.providerId} · ${row.modelId} · ${row.latencyMs} ms\n" +
            "Recorded processing: ${row.residency}\nPayload: ${row.payloadKind}\n" +
            "Requested: ${Instant.ofEpochMilli(row.requestedAtEpochMs)}\n" +
            "SHA-256: ${row.thumbnailSha256}\n" + if (source == null) "Source removed" else "Small photo saved on phone"
    }
}

private fun uploadHistory(sent: Boolean, provider: String?, at: Long?): String =
    if (sent || provider != null || at != null)
        "Upload recorded · ${provider ?: "provider not recorded"}" +
            (at?.let { " · ${Instant.ofEpochMilli(it)}" } ?: " · time not recorded")
    else "Upload history not recorded"

data class LibraryFilter(
    val range: LibraryRange = LibraryRange.DAY, val day: LocalDate? = null,
    val type: LibraryType = LibraryType.ALL, val query: String = "",
    val pinned: Boolean = false,
)

data class LibraryGroup(val date: LocalDate, val label: String, val items: List<LibraryItem>)

/** Calendar arithmetic, never fixed 24-hour millisecond windows (including DST days). */
fun libraryGroups(items: List<LibraryItem>, filter: LibraryFilter, today: LocalDate, zone: ZoneId): List<LibraryGroup> {
    val day = filter.day ?: today
    val start = if (filter.range == LibraryRange.WEEK)
        day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) else day
    val end = start.plusDays(if (filter.range == LibraryRange.WEEK) 7 else 1)
    return items.filter {
        val date = Instant.ofEpochMilli(it.time).atZone(zone).toLocalDate()
        (filter.type == LibraryType.ALL || it.type == filter.type) &&
            (!filter.pinned || it.metadata?.pinned == true) &&
            (filter.range == LibraryRange.ALL || (date >= start && date < end))
    }.groupBy { Instant.ofEpochMilli(it.time).atZone(zone).toLocalDate() }
        .toSortedMap(compareByDescending { it }).map { (date, rows) ->
            LibraryGroup(date, when (date) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> date.format(DateTimeFormatter.ofPattern("d MMM uuuu"))
            }, rows.sortedWith(compareByDescending<LibraryItem> { it.time }.thenBy { it.key }))
        }
}
