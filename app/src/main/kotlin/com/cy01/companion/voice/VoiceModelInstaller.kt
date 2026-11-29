package com.cy01.companion.voice

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class VoiceEngine(val displayName: String, val modelId: String) {
    VOSK("Vosk", "vosk-owner-imported"),
    PARAKEET("Parakeet 110M", "parakeet-tdt-ctc-110m-int8"),
}

/** Offline, owner-selected ZIP only. Never overwrite an existing model or extract outside staging. */
object VoiceModelInstaller {
    suspend fun install(input: InputStream, destination: File, engine: VoiceEngine, validate: suspend (File) -> Unit) {
        check(!destination.exists()) { "A model is already installed; replacement is not enabled" }
        val parent = checkNotNull(destination.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val staging = Files.createTempDirectory(parent.toPath(), "model-import-").toFile()
        try {
            var count = 0
            var bytes = 0L
            ZipInputStream(input).use { zip ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = zip.nextEntry ?: break
                    check(++count <= 5000) { "Too many model files" }
                    check(entry.name.length <= 512 && !entry.name.contains('\\') && !entry.name.contains(':')) { "Invalid model path" }
                    val output = File(staging, entry.name).canonicalFile
                    check(output.toPath().startsWith(staging.canonicalFile.toPath()) && output != staging.canonicalFile) { "Unsafe model path" }
                    if (entry.isDirectory) check(output.mkdirs() || output.isDirectory)
                    else {
                        val outputParent = checkNotNull(output.parentFile)
                        check(outputParent.mkdirs() || outputParent.isDirectory)
                        check(!output.exists()) { "Duplicate model entry" }
                        output.outputStream().use { file ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val length = zip.read(buffer)
                                if (length < 0) break
                                bytes += length
                                check(bytes <= 250L * 1024 * 1024) { "Model exceeds 250 MiB limit" }
                                file.write(buffer, 0, length)
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }
            val candidates = listOf(staging) + staging.listFiles().orEmpty().filter { it.isDirectory }
            val model = candidates.singleOrNull { looksInstalled(it, engine) }
                ?: error(when (engine) {
                    VoiceEngine.VOSK -> "Select a Vosk model ZIP with am/final.mdl and conf/model.conf"
                    VoiceEngine.PARAKEET -> "Select a Parakeet ZIP with model.int8.onnx, tokens.txt and silero_vad.onnx"
                })
            validate(model)
            currentCoroutineContext().ensureActive()
            Files.move(model.toPath(), destination.toPath())
        } finally {
            // Only our freshly allocated staging tree, never an installed model.
            if (staging.exists()) staging.walkBottomUp().forEach { it.delete() }
        }
    }

    fun looksInstalled(directory: File, engine: VoiceEngine): Boolean = when (engine) {
        VoiceEngine.VOSK -> File(directory, "am/final.mdl").isFile && File(directory, "conf/model.conf").isFile
        VoiceEngine.PARAKEET -> File(directory, "model.int8.onnx").isFile &&
            File(directory, "tokens.txt").isFile && File(directory, "silero_vad.onnx").isFile
    }
}

/** Compatibility facade for existing Vosk callers; extraction guards live in VoiceModelInstaller. */
object VoskModelInstaller {
    suspend fun install(input: InputStream, destination: File, validate: suspend (File) -> Unit = {}) =
        VoiceModelInstaller.install(input, destination, VoiceEngine.VOSK, validate)

    fun looksInstalled(directory: File) = VoiceModelInstaller.looksInstalled(directory, VoiceEngine.VOSK)
}
