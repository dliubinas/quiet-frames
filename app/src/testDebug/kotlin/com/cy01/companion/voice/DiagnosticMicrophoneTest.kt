package com.cy01.companion.voice

import com.cy01.link.MicrophoneSource
import com.cy01.link.MicQuality
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticMicrophoneTest {
    @get:Rule val folder = TemporaryFolder()
    private fun chunk(size: Int) = PcmChunk(
        ShortArray(size) { (-257).toShort() },
        provenance = Provenance(CaptureOrigin.USER_INITIATED, 1234L),
    )
    private fun source(body: Flow<PcmChunk>) = object : MicrophoneSource {
        override val quality = MicQuality.FIXTURE
        override val requiresForegroundMicType = true
        override fun open() = body
    }
    private fun arm() = File(folder.root, DiagnosticMicrophone.MARKER_NAME).apply {
        writeText(DiagnosticMicrophone.ARM_TEXT)
    }
    private fun output(name: String) = File(folder.root, "${DiagnosticMicrophone.DIRECTORY_NAME}/$name")

    @Test
    fun `unarmed capture passes through without storing audio`() = runTest {
        val pcm = chunk(17)
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow { emit(pcm) }),
            UnconfinedTestDispatcher(testScheduler))
        assertEquals(listOf(pcm), wrapped.open().toList())
        assertEquals(0, folder.root.listFiles()!!.size)
    }

    @Test
    fun `one arm saves six seconds and closes upstream without requesting another chunk`() = runTest {
        val marker = arm()
        var closed = false
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow {
            try {
                emit(chunk(100_000))
                error("must not request another chunk after reaching the sample cap")
            } finally { closed = true }
        }), UnconfinedTestDispatcher(testScheduler))
        val received = wrapped.open().toList()
        assertTrue(closed)
        assertFalse(marker.exists())
        assertEquals(96_000, received.sumOf { it.samples.size })
        val bytes = output("sample.pcm").readBytes()
        assertEquals(192_000, bytes.size)
        assertTrue(bytes.asList().chunked(2).all { it == listOf(0xff.toByte(), 0xfe.toByte()) })
        assertTrue(output("sample.txt").readText().contains("status=sample_limit"))
        assertTrue(output("sample.txt").readText().contains("first_chunk_epoch_ms=1234\nlast_chunk_epoch_ms=1234"))
        assertEquals("first_chunk_epoch_ms=1234\n", output("ready.txt").readText())
    }

    @Test
    fun `stalled capture times out and closes the source with an incomplete manifest`() = runTest {
        arm()
        var closed = false
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow {
            try { awaitCancellation() } finally { closed = true }
        }), UnconfinedTestDispatcher(testScheduler))
        assertTrue(wrapped.open().toList().isEmpty())
        assertTrue(closed)
        assertEquals(10_000L, testScheduler.currentTime)
        assertEquals(0L, output("sample.pcm").length())
        assertTrue(output("sample.txt").readText().contains("status=timeout"))
        assertFalse(output("ready.txt").exists())
    }

    @Test
    fun `cancellation retains a labelled partial sample and closes the source`() = runTest {
        arm()
        var closed = false
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow {
            try { emit(chunk(10)); awaitCancellation() } finally { closed = true }
        }), UnconfinedTestDispatcher(testScheduler))
        val job = launch { wrapped.open().toList() }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(closed)
        assertEquals(20L, output("sample.pcm").length())
        assertTrue(output("sample.txt").readText().contains("status=cancelled_or_failed"))
    }

    @Test
    fun `source fault propagates without labelling partial PCM as complete`() = runTest {
        arm()
        val fault = IllegalStateException("reported input lost")
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow {
            emit(chunk(10)); throw fault
        }), UnconfinedTestDispatcher(testScheduler))
        val failure = runCatching { wrapped.open().toList() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(fault.message, failure?.message)
        assertEquals(20L, output("sample.pcm").length())
        assertTrue(output("sample.txt").readText().contains("status=cancelled_or_failed"))
    }

    @Test
    fun `invalid format is rejected before PCM is retained`() = runTest {
        arm()
        val wrapped = DiagnosticMicrophone.wrap(folder.root,
            source(flow { emit(chunk(10).copy(sampleRateHz = 8000)) }),
            UnconfinedTestDispatcher(testScheduler))
        assertTrue(runCatching { wrapped.open().toList() }.exceptionOrNull() is IllegalArgumentException)
        assertFalse(output("ready.txt").exists())
        assertEquals(0L, output("sample.pcm").length())
        assertTrue(output("sample.txt").readText().contains("status=cancelled_or_failed"))
    }

    @Test
    fun `invalid expired future or directory markers refuse to open a microphone`() = runTest {
        val marker = arm()
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow { error("must not open") }),
            UnconfinedTestDispatcher(testScheduler), now = { 1_000_000L })
        for (time in listOf(1_000_001L, 879_999L)) {
            assertTrue(marker.setLastModified(time))
            assertTrue(runCatching { wrapped.open().toList() }.exceptionOrNull() is IllegalStateException)
        }
        marker.writeText("wrong purpose")
        assertTrue(runCatching { wrapped.open().toList() }.exceptionOrNull() is IllegalStateException)
        assertTrue(marker.delete())
        assertTrue(marker.mkdir())
        assertTrue(runCatching { wrapped.open().toList() }.exceptionOrNull() is IllegalStateException)
        assertFalse(File(folder.root, DiagnosticMicrophone.DIRECTORY_NAME).exists())
    }

    @Test
    fun `existing attempt is preserved and a rearm cannot save another sample`() = runTest {
        arm()
        val directory = File(folder.root, DiagnosticMicrophone.DIRECTORY_NAME)
        assertTrue(directory.mkdir())
        output("sample.pcm").writeBytes(byteArrayOf(1, 2, 3))
        val wrapped = DiagnosticMicrophone.wrap(folder.root, source(flow { error("must not open") }),
            UnconfinedTestDispatcher(testScheduler))
        assertTrue(runCatching { wrapped.open().toList() }.exceptionOrNull() is IllegalStateException)
        assertArrayEquals(byteArrayOf(1, 2, 3), output("sample.pcm").readBytes())
        assertFalse(File(folder.root, DiagnosticMicrophone.MARKER_NAME).exists())
    }
}
