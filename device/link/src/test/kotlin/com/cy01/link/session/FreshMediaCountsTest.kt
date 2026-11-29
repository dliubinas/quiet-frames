package com.cy01.link.session

import com.cy01.fixtures.RecordedSession
import com.cy01.link.*
import com.cy01.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Exercises real ingestion/correlation, not a fake freshMediaCounts implementation. */
@OptIn(ExperimentalCoroutinesApi::class)
class FreshMediaCountsTest {
    private val query = hex("BC 41 02 00 01 13 02 04")
    private val solicited = hex("BC 41 0B 00 E9 79 02 04 07 00 02 00 04 00 01 00 00")

    @Test fun `exact query bytes and a synchronous generated reply satisfy listen-first correlation`() = runTest(UnconfinedTestDispatcher()) {
        val fixture = RecordedSession.loadResource("fixtures/safe-query-responses.ndjson")
        val countWrite = fixture.writes.first { it.bytes().contentEquals(query) }
        assertArrayEquals(solicited, fixture.notifies.first { Cy01FrameCodec.decode(it.bytes()).let { f -> f.command() == 0x41 } }.bytes())
        val rig = Rig(this)
        rig.link.onWrite = { rig.link.replies.emit(solicited) }
        val counts = rig.session.freshMediaCounts().getOrThrow()
        assertEquals(Cy01DomainEvent.MediaCounts(7, 2, 4, 1), counts)
        assertEquals(countWrite.hex, encode(rig.link.writes.single()))
        rig.session.stopAndJoin()
    }

    @Test fun `stale solicited response and unsolicited count cannot satisfy a new query`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.link.replies.emit(solicited) // Before any query, so uncorrelated.
        rig.link.onWrite = { rig.link.replies.emit(Cy01FrameCodec.encode(0x73, byteArrayOf(1, 1, 0, 0, 0, 0, 0, 1))) }
        val result = rig.session.freshMediaCounts(10)
        assertTrue(result.isFailure)
        assertEquals("telemetry may change without answering the query", 1, rig.session.telemetry.value.photos)
        assertEquals(1, rig.link.writes.size)
        rig.session.stopAndJoin()
    }

    @Test fun `outstanding Lab query blocks import query without any extra write`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        assertEquals(SendResult.Sent, rig.session.send(Cy01CommandFactory.mediaCountsQueryCommand()))
        assertTrue(rig.session.freshMediaCounts(10).isFailure)
        assertEquals(1, rig.link.writes.size)
        rig.link.replies.emit(solicited)
        rig.link.onWrite = { rig.link.replies.emit(solicited) }
        assertTrue(rig.session.freshMediaCounts(10).isSuccess)
        assertEquals(2, rig.link.writes.size)
        rig.session.stopAndJoin()
    }

    @Test fun `timed out or canceled count query blocks a second until its late reply arrives`() = runTest(UnconfinedTestDispatcher()) {
        for (cancel in listOf(false, true)) {
            val rig = Rig(this)
            if (cancel) {
                val request = launch { rig.session.freshMediaCounts() }
                request.cancelAndJoin()
            } else assertTrue(rig.session.freshMediaCounts(10).isFailure)
            assertTrue(rig.session.freshMediaCounts(10).isFailure)
            assertEquals(1, rig.link.writes.size)
            rig.link.replies.emit(solicited)
            rig.link.onWrite = { rig.link.replies.emit(solicited) }
            assertTrue(rig.session.freshMediaCounts(10).isSuccess)
            rig.session.stopAndJoin()
        }
    }

    @Test fun `count query alias cannot bypass exclusive query guard`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.session.send(Cy01Command("alias", 0x41, query, Cy01CommandRisk.READ_ONLY))
        assertTrue(rig.session.freshMediaCounts(10).isFailure)
        assertEquals(1, rig.link.writes.size)
        rig.session.stopAndJoin()
    }

    @Test fun `query write exception is a refusal and does not leave its caller hanging`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.link.onWrite = { error("scripted write failure") }
        val result = rig.session.freshMediaCounts(10)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("scripted write failure"))
        assertEquals(1, rig.link.writes.size)
        rig.session.stopAndJoin()
    }

    @Test fun `album change and reversion advances version before event collectors run`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.link.onWrite = { rig.link.replies.emit(solicited) }
        rig.session.freshMediaCounts().getOrThrow()
        val version = rig.session.mediaCountsVersion
        rig.link.replies.emit(Cy01FrameCodec.encode(0x73, byteArrayOf(1, 2, 0, 0, 0, 0, 0, 1)))
        rig.link.replies.emit(Cy01FrameCodec.encode(0x73, byteArrayOf(1, 7, 0, 2, 0, 4, 0, 1)))
        assertEquals(7, rig.session.telemetry.value.photos)
        assertEquals(version + 2, rig.session.mediaCountsVersion)
        rig.session.stopAndJoin()
    }

    @Test fun `unrelated or malformed reply times out without accepting telemetry`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.link.onWrite = {
            rig.link.replies.emit(Cy01FrameCodec.encode(0x41, byteArrayOf(2, 1, 9, -1, 4)))
            rig.link.replies.emit(Cy01FrameCodec.encode(0x41, byteArrayOf(2, 4, 1)))
        }
        assertTrue(rig.session.freshMediaCounts(10).isFailure)
        rig.session.stopAndJoin()
    }

    @Test fun `disconnect during fresh query does not return a usable count`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        val request = async { rig.session.freshMediaCounts(10) }
        rig.session.stopAndJoin()
        assertTrue(request.await().isFailure)
        assertEquals(1, rig.link.writes.size)
    }

    private class Rig(scope: TestScope) {
        val link = CountLink()
        val session = Cy01SessionImpl(scope.backgroundScope, connect = { Result.success(link) })
        init { session.start() }
    }
    private class CountLink : GattLink {
        val replies = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
        override val notifications = replies
        override val mtu = MutableStateFlow(517)
        val writes = mutableListOf<ByteArray>()
        var onWrite: suspend () -> Unit = {}
        override suspend fun write(bytes: ByteArray): WriteResult { writes += bytes; onWrite(); return WriteResult.Success }
        override fun close() = Unit
    }
    companion object {
        fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
        fun encode(bytes: ByteArray) = bytes.joinToString(" ") { "%02X".format(it.toInt() and 255) }
    }
}
