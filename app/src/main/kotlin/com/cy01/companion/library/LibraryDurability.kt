package com.cy01.companion.library

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.channels.FileChannel

/** Successful return is required before advancing the encrypted recovery ledger. */
interface LibraryDurability {
    fun file(channel: FileChannel, file: File)
    fun directory(directory: File)
}

object AndroidLibraryDurability : LibraryDurability {
    override fun file(channel: FileChannel, file: File) = channel.force(true)

    override fun directory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) { "Directory sync refused" }
            Os.fsync(fd)
        } finally { Os.close(fd) }
    }
}
