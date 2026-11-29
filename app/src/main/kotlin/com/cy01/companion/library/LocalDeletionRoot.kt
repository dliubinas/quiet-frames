package com.cy01.companion.library

import java.io.File

/** Narrow file authority used only while holding the app-wide mutation coordinator. */
interface LocalDeletionRoot {
    fun resolve(relative: String): File
    fun cleanupFile(id: String): File
    fun identity(file: File): LibraryAssetStore.Identity?
    fun references(uri: String, relative: String): Boolean
    fun quarantine(relative: String, id: String, expected: LibraryAssetStore.Identity)
    fun unlink(id: String, expected: LibraryAssetStore.Identity)
    fun durableCleanupState()
}
