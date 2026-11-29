package com.cy01.data.db

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import net.sqlcipher.database.SupportFactory

/**
 * Builds the production [Cy01Database], encrypted at rest with SQLCipher from
 * the very first row it ever writes.
 *
 * Encryption is a schema-v1 decision, not something layered on when the app
 * matures. Transcripts can contain sensitive speech, and turning encryption
 * on for an *existing* unencrypted database requires exporting every row and
 * re-importing it into a fresh encrypted file on the user's own device --
 * there is no in-place upgrade. Doing it from the first migration avoids ever
 * needing that export/import path to exist at all.
 *
 * `net.zetetic:android-database-sqlcipher`'s `SupportFactory` implements
 * AndroidX's `SupportSQLiteOpenHelper.Factory`, so it drops straight into
 * `Room.databaseBuilder(...).openHelperFactory(...)` with no other change to
 * how the rest of the app talks to [Cy01Database] -- callers still get a
 * plain `RoomDatabase` and never see SQLCipher directly.
 *
 * This factory, and the real `net.sqlcipher.*` native library it loads, must
 * never run inside a host-JVM unit test: SQLCipher for Android ships a native
 * `.so` built for Android ABIs, which cannot load on a desktop JVM. DAO tests
 * build [Cy01Database] directly with the JVM `BundledSQLiteDriver` instead
 * (see the module's test source set) and never call this factory, so that
 * distinction is enforced by which code path a test exercises rather than by
 * a runtime check here.
 */
object Cy01DatabaseFactory {
    /** Preserve every v1 transcript while adding nullable recognizer attribution. */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE utterances ADD COLUMN asrProviderId TEXT")
            connection.execSQL("ALTER TABLE utterances ADD COLUMN asrModelId TEXT")
        }
    }

    val MIGRATION_2_3: Migration = LibraryV3Migration

    fun create(context: Context, passphrase: ByteArray): Cy01Database {
        net.sqlcipher.database.SQLiteDatabase.loadLibs(context.applicationContext)
        val factory = SupportFactory(passphrase)
        return Room.databaseBuilder(
            context.applicationContext,
            Cy01Database::class.java,
            Cy01Database.DATABASE_NAME,
        )
            .openHelperFactory(factory)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            // No fallbackToDestructiveMigration(): see Cy01Database's class KDoc.
            .build()
    }

    /** Force native/key/schema failures to surface before capture is offered. Call off the main thread. */
    fun openVerified(context: Context, passphrase: ByteArray): Cy01Database {
        return openVerified({ create(context, passphrase) }) { it.openHelper.writableDatabase }
    }

    /** Host fault-injection seam; production always uses SQLCipher above. Never retries/replaces. */
    internal fun openVerified(
        createDatabase: () -> Cy01Database,
        verify: (Cy01Database) -> Unit,
    ): Cy01Database {
        val database = createDatabase()
        try {
            verify(database)
            return database
        } catch (failure: Throwable) {
            try { database.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            throw failure
        }
    }
}
