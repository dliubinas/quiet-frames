package com.cy01.companion.library

import com.cy01.data.db.*
import com.cy01.link.LocalMediaItem
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.*

class LibraryProjectionTest {
    @get:Rule val temp = TemporaryFolder()
    private fun voice(id: Long = 1, at: Long = 100, text: String = "coffee") =
        UtteranceEntity(id, null, at, at + 1, text, captureOrigin = "USER_INITIATED", residency = "ON_DEVICE_ONLY")
    private fun turn(id: Long = 1, at: Long = 200, source: Long? = null) =
        AssistantTurnEntity(id, source, at, "coffee", "answer", "provider", "model", 12, "CLOUD_ALLOWED")
    private fun local(file: File, at: Long = 300) = LocalMediaItem(file, file.name, 5, true, false, at)
    private fun media(file: File, id: Long = 1) = MediaItemEntity(id, localUri = file.path, mimeType = "image/jpeg",
        capturedAtEpochMs = 50, captureOrigin = "USER_INITIATED", residency = "CLOUD_ALLOWED")

    @Test fun `mixed items sort newest first with namespaced noncolliding keys`() {
        val file = File(temp.root, "a.jpg")
        val items = projectLibrary(listOf(voice()), listOf(turn()), emptyList(), listOf(local(file)), temp.root)
        assertEquals(listOf("file:${file.canonicalPath}", "turn:1", "utterance:1"), items.map { it.key })
    }

    @Test fun `only foreign keys link sources even with identical text and dates`() {
        val items = projectLibrary(listOf(voice()), listOf(turn(source = null), turn(2, source = 1), turn(3, source = 9)),
            emptyList(), emptyList(), temp.root).filterIsInstance<LibraryItem.Answer>()
        assertNull(items.single { it.row.id == 1L }.source)
        assertEquals(1L, items.single { it.row.id == 2L }.source!!.row.id)
        assertNull(items.single { it.row.id == 3L }.source)
    }

    @Test fun `row duplicates and canonical path aliases deduplicate without guessing links`() {
        val file = File(temp.root, "a.jpg")
        val alias = File(temp.root, "nested/../a.jpg")
        val items = projectLibrary(listOf(voice(), voice()), listOf(turn(), turn()),
            listOf(media(file), media(file, 2)), listOf(local(file), local(alias)), temp.root)
        assertEquals(3, items.size)
        val asset = items.filterIsInstance<LibraryItem.Asset>().single()
        assertEquals(2, asset.records.size)
        assertFalse(asset.fileTime)
        assertEquals(50L, asset.time)
    }

    @Test fun `unknown recognizer and default false never become local only`() {
        val transcript = LibraryItem.Voice(voice())
        assertTrue(transcript.provenance.contains("Recognizer not recorded"))
        assertTrue(transcript.provenance.contains("Upload history not recorded"))
        assertFalse(transcript.provenance.contains("Local only"))
        val file = projectLibrary(emptyList(), emptyList(), emptyList(), listOf(local(File(temp.root, "a.jpg"))), temp.root).single()
        assertTrue(file.provenance.contains("source and upload history not recorded"))
        assertTrue((file as LibraryItem.Asset).fileTime)
        val indexed = projectLibrary(emptyList(), emptyList(), listOf(media(File(temp.root, "b.jpg"))), emptyList(), temp.root).single()
        assertTrue(indexed.provenance.contains("Upload history not recorded"))
    }

    @Test fun `recorded recognizer upload and provider remain historical facts`() {
        val item = LibraryItem.Voice(voice().copy(asrProviderId = "sherpa", asrModelId = "parakeet",
            sentToCloud = true, sentToProviderId = "old-provider", sentToCloudAtEpochMs = 10))
        assertTrue(item.provenance.contains("sherpa · parakeet"))
        assertTrue(item.provenance.contains("old-provider"))
        assertTrue(LibraryItem.Answer(turn(), null).provenance.contains("provider · model · 12 ms"))
    }

    @Test fun `missing indexed file stays visible and outside paths are unavailable`() {
        val missing = File(temp.root, "missing.jpg")
        val outside = File(temp.root.parentFile, "outside.jpg")
        val items = projectLibrary(emptyList(), emptyList(), listOf(media(missing), media(outside, 2)), emptyList(), temp.root)
        assertEquals(2, items.size)
        assertNotNull(items.filterIsInstance<LibraryItem.Asset>().single { it.key.startsWith("file:") }.file)
        assertNull(items.filterIsInstance<LibraryItem.Asset>().single { it.key == "media:2" }.file)
    }

    @Test fun `day filters use local midnight through Sydney DST`() {
        val zone = ZoneId.of("Australia/Sydney")
        val day = LocalDate.of(2026, 10, 4) // 23-hour daylight-saving transition day.
        val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(23 * 60 * 60 * 1000L, end - start)
        val items = listOf(start - 1, start, end - 1, end).mapIndexed { id, time -> LibraryItem.Voice(voice(id.toLong(), time)) }
        assertEquals(listOf(end - 1, start), libraryGroups(items, LibraryFilter(day = day), day, zone).single().items.map { it.time })
    }

    @Test fun `week bounds use calendar Monday and include a 25 hour DST day`() {
        val zone = ZoneId.of("America/New_York")
        val day = LocalDate.of(2026, 11, 1)
        val start = LocalDate.of(2026, 10, 26).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = LocalDate.of(2026, 11, 2).atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals((7 * 24 + 1) * 60 * 60 * 1000L, end - start)
        val items = listOf(start - 1, start, end - 1, end).mapIndexed { id, time -> LibraryItem.Voice(voice(id.toLong(), time)) }
        assertEquals(setOf(start, end - 1), libraryGroups(items, LibraryFilter(LibraryRange.WEEK, day), day, zone).flatMap { it.items }.map { it.time }.toSet())
    }

    @Test fun `Today Yesterday and all older dates respect the observed timezone`() {
        val at = Instant.parse("2026-10-03T23:30:00Z").toEpochMilli()
        val item = LibraryItem.Voice(voice(at = at))
        val day = LocalDate.of(2026, 10, 4)
        val all = LibraryFilter(LibraryRange.ALL)
        assertEquals("Today", libraryGroups(listOf(item), all, day, ZoneId.of("Australia/Sydney")).single().label)
        assertEquals("Yesterday", libraryGroups(listOf(item), all, day, ZoneId.of("UTC")).single().label)
        assertEquals("3 Oct 2026", libraryGroups(listOf(item), all, day.plusDays(2), ZoneId.of("UTC")).single().label)
    }

    @Test fun `type filter separates voice and answer even when linked`() {
        val items = listOf(LibraryItem.Voice(voice()), LibraryItem.Answer(turn(source = 1), LibraryItem.Voice(voice())))
        val groups = libraryGroups(items, LibraryFilter(LibraryRange.ALL, type = LibraryType.ANSWERS), LocalDate.now(), ZoneId.of("UTC"))
        assertEquals(listOf("turn:1"), groups.flatMap { it.items }.map { it.key })
    }
}
