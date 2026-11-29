package com.cy01.companion.voice

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Structural installer tests only; synthetic bytes are not a usable Vosk model. */
class VoskModelInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    private fun archive(vararg names: String): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            names.forEach { name ->
                zip.putNextEntry(ZipEntry(name)); zip.write(byteArrayOf(1)); zip.closeEntry()
            }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }

    @Test fun `installs one nested model and never replaces it`() = runTest {
        val destination = File(folder.root, "model")
        VoskModelInstaller.install(archive("english/am/final.mdl", "english/conf/model.conf"), destination)
        assertTrue(VoskModelInstaller.looksInstalled(destination))
        assertEquals(listOf("model"), folder.root.list()!!.toList())
        assertTrue(runCatching { VoskModelInstaller.install(archive("am/final.mdl", "conf/model.conf"), destination) }.isFailure)
        assertArrayEquals(byteArrayOf(1), File(destination, "am/final.mdl").readBytes())
    }

    @Test fun `rejects traversal and malformed model without partial installation`() = runTest {
        val destination = File(folder.root, "model")
        assertTrue(runCatching { VoskModelInstaller.install(archive("../escaped"), destination) }.isFailure)
        assertFalse(File(folder.root, "escaped").exists())
        assertFalse(destination.exists())
        assertTrue(folder.root.list()!!.isEmpty())
        assertTrue(runCatching { VoskModelInstaller.install(archive("unrelated.txt"), destination) }.isFailure)
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun `native validation failure never publishes model`() = runTest {
        val destination = File(folder.root, "model")
        val result = runCatching {
            VoskModelInstaller.install(archive("am/final.mdl", "conf/model.conf"), destination) {
                error("Native model rejected")
            }
        }
        assertTrue(result.isFailure)
        assertFalse(destination.exists())
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun `Parakeet manifest requires model tokens and bundled Silero VAD`() = runTest {
        val destination = File(folder.root, "parakeet")
        assertTrue(runCatching {
            VoiceModelInstaller.install(archive("model.int8.onnx", "silero_vad.onnx"), destination,
                VoiceEngine.PARAKEET) { }
        }.isFailure)
        assertFalse(destination.exists())
        var validated = false
        VoiceModelInstaller.install(archive("parakeet/model.int8.onnx", "parakeet/tokens.txt",
            "parakeet/silero_vad.onnx"), destination, VoiceEngine.PARAKEET) {
            validated = true
            assertTrue(VoiceModelInstaller.looksInstalled(it, VoiceEngine.PARAKEET))
        }
        assertTrue(validated)
        assertTrue(VoiceModelInstaller.looksInstalled(destination, VoiceEngine.PARAKEET))
    }
}
