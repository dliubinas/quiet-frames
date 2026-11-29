package com.cy01.data.db

import androidx.room.Room
import androidx.room.RoomDatabase
import org.robolectric.RuntimeEnvironment

/**
 * Builds an in-memory [Cy01Database] for DAO tests.
 *
 * Room's Android artifact only exposes the Context-taking builder, so these run
 * under Robolectric, which supplies a Context on the host JVM. They therefore
 * stay ordinary local unit tests -- no emulator, no connected device.
 *
 * Encryption ([Cy01DatabaseFactory]) is deliberately not exercised here:
 * SQLCipher ships a real Android native library that cannot load in a host JVM.
 * The schema and DAO behaviour under test are identical either way.
 */
internal fun inMemoryCy01Database(): Cy01Database =
    Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(),
        Cy01Database::class.java,
    ).build()

internal inline fun <T : RoomDatabase, R> T.use(block: (T) -> R): R = try { block(this) } finally { close() }
