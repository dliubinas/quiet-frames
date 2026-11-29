package com.cy01.companion.library

import java.io.File
import java.nio.channels.FileChannel

/** Process-interruption tests only: this host JVM seam does not execute Android directory fsync. */
object ProcessTestDurability : LibraryDurability {
    override fun file(channel: FileChannel, file: File) = channel.force(true)
    override fun directory(directory: File) = Unit
}
