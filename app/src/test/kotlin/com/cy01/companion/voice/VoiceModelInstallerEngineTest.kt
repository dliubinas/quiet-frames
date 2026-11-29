package com.cy01.companion.voice

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Offline installer checks use synthetic archives. Parakeet requires Silero VAD
 * and tokens alongside its model, and each engine has its own file requirements.
 */
class VoiceModelInstallerEngineTest {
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

    private val voskFiles = arrayOf("am/final.mdl", "conf/model.conf")
    private val parakeetFiles = arrayOf("model.int8.onnx", "tokens.txt", "silero_vad.onnx")

    @Test fun `rejects a parakeet zip missing the vad that endpoints it`() = runTest {
        val destination = File(folder.root, "model")

        val result = runCatching {
            VoiceModelInstaller.install(archive("model.int8.onnx", "tokens.txt"), destination, VoiceEngine.PARAKEET) {}
        }

        assertTrue("the VAD travels in the same import; without it the engine cannot segment", result.isFailure)
        assertFalse(destination.exists())
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun `an engine's files are not accepted as another engine's model`() = runTest {
        val destination = File(folder.root, "model")

        assertTrue(
            runCatching {
                VoiceModelInstaller.install(archive(*voskFiles), destination, VoiceEngine.PARAKEET) {}
            }.isFailure,
        )
        assertTrue(
            runCatching {
                VoiceModelInstaller.install(archive(*parakeetFiles), destination, VoiceEngine.VOSK) {}
            }.isFailure,
        )
        assertFalse(destination.exists())
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun `an unrelated manifest leaves no partial installation`() = runTest {
        val destination = File(folder.root, "model")

        assertTrue(
            runCatching {
                VoiceModelInstaller.install(archive("unrelated.txt"), destination, VoiceEngine.PARAKEET) {}
            }.isFailure,
        )
        assertFalse(destination.exists())
        assertTrue(folder.root.list()!!.isEmpty())
    }
}
