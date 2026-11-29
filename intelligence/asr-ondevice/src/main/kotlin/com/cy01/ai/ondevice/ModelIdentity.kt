package com.cy01.ai.ondevice

import java.io.File
import java.security.MessageDigest

/** The imported model can have any directory name, so identity follows its actual graph bytes. */
internal fun modelIdentity(graph: File, label: String): String {
    if (!graph.isFile) return label // Fake loaders in host tests have no model file.
    val digest = MessageDigest.getInstance("SHA-256")
    graph.inputStream().use { input ->
        val buffer = ByteArray(1 shl 20)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            digest.update(buffer, 0, size)
        }
    }
    return "$label:sha256:${digest.digest().joinToString("") { "%02x".format(it) }}"
}
