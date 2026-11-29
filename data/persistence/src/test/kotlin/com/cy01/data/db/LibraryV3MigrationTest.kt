package com.cy01.data.db

import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.execSQL
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LibraryV3MigrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val oracle get() = LibraryMigrationOracle

    private fun open(name: String, migration: Migration = Cy01DatabaseFactory.MIGRATION_2_3): Cy01Database =
        Room.databaseBuilder(context, Cy01Database::class.java, name)
            .addMigrations(Cy01DatabaseFactory.MIGRATION_1_2, migration).build()

    private fun seeded(name: String, version: Int): LibraryMigrationOracle.Inventory {
        context.deleteDatabase(name)
        return oracle.helper(name, version).use { helper ->
            oracle.seed(helper.writableDatabase, version)
            oracle.inventory(helper.writableDatabase, version)
        }
    }

    @Test fun `exact v2 opens v3 with every old value preserved`() = preservation(2)
    @Test fun `exact v1 opens v3 through both migrations with every old value preserved`() = preservation(1)

    private fun preservation(version: Int) {
        val name = "library-v$version-chain.db"
        val before = seeded(name, version)
        try {
            open(name).use { room ->
                val db = room.openHelper.writableDatabase // Room validates the entire generated v3 schema.
                assertEquals(before, oracle.inventory(db, version))
                if (version == 1) assertEquals(listOf(listOf("int:3")), oracle.rows(db,
                    "SELECT count(*) FROM utterances WHERE asrProviderId IS NULL AND asrModelId IS NULL"))
                assertDefaults(db)
                assertSchemaParity(db)
                oracle.checkIntegrity(db)
                assertEquals(listOf(listOf("int:3")), oracle.rows(db, "PRAGMA user_version"))
            }
            // A second verified open tests the stored identity, not only migration validation.
            open(name).use { assertEquals(before, oracle.inventory(it.openHelper.writableDatabase, version)) }
        } finally { context.deleteDatabase(name) }
    }

    private fun assertDefaults(db: SupportSQLiteDatabase) {
        assertEquals(listOf(listOf("int:3")), oracle.rows(db, "SELECT count(*) FROM media_items WHERE mediaKind = 'UNKNOWN' AND widthPx IS NULL AND heightPx IS NULL AND sha256 IS NULL AND photoSourceId IS NULL AND sourceLinkBasis IS NULL"))
        assertEquals(listOf(listOf("int:3")), oracle.rows(db, "SELECT count(*) FROM assistant_turns WHERE correctionId IS NULL"))
        val expected = listOf("m", "t", "u").flatMap { prefix -> listOf(2, 9, 23).map { "text:$prefix:$it" } }
        assertEquals(expected.sorted(), oracle.rows(db, "SELECT sourceKey FROM moment_metadata ORDER BY sourceKey").flatten())
        assertEquals(listOf(listOf("int:9", "int:1", "int:1")), oracle.rows(db,
            "SELECT count(*), count(DISTINCT createdAtEpochMs), count(DISTINCT updatedAtEpochMs) FROM moment_metadata WHERE title IS NULL AND pinned = 0 AND createdAtEpochMs = updatedAtEpochMs AND createdAtEpochMs > 0"))
        assertEquals(listOf(listOf("int:9")), oracle.rows(db, """SELECT count(*) FROM moment_metadata WHERE
            (sourceKey = 'u:' || utteranceId AND turnId IS NULL AND mediaId IS NULL AND visionId IS NULL) OR
            (sourceKey = 't:' || turnId AND utteranceId IS NULL AND mediaId IS NULL AND visionId IS NULL) OR
            (sourceKey = 'm:' || mediaId AND utteranceId IS NULL AND turnId IS NULL AND visionId IS NULL)"""))
        for (table in listOf("photo_sources", "utterance_corrections", "vision_turns", "pending_file_deletions"))
            assertEquals(listOf(listOf("int:0")), oracle.rows(db, "SELECT count(*) FROM $table"))
    }

    private fun assertSchemaParity(migrated: SupportSQLiteDatabase) {
        inMemoryCy01Database().use { fresh ->
            val expected = fresh.openHelper.writableDatabase
            val entities = oracle.schema(3).getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val table = entities.getJSONObject(i).getString("tableName")
                assertEquals("columns: $table", oracle.rows(expected, "PRAGMA table_info('$table')").map { it.drop(1) }.sortedBy { it[0] },
                    oracle.rows(migrated, "PRAGMA table_info('$table')").map { it.drop(1) }.sortedBy { it[0] })
                // SQLite orders FKs differently after ALTER; IDs/order are not their semantics.
                assertEquals("foreign keys: $table", oracle.rows(expected, "PRAGMA foreign_key_list('$table')").map { it.drop(2) }.sortedBy { it.joinToString() },
                    oracle.rows(migrated, "PRAGMA foreign_key_list('$table')").map { it.drop(2) }.sortedBy { it.joinToString() })
                val indices = oracle.rows(expected, "PRAGMA index_list('$table')").map { it.drop(1) }.sortedBy { it[0] }
                assertEquals("indices: $table", indices, oracle.rows(migrated, "PRAGMA index_list('$table')").map { it.drop(1) }.sortedBy { it[0] })
                for (index in indices) {
                    val name = index[0].removePrefix("text:")
                    assertEquals("index columns: $name", oracle.rows(expected, "PRAGMA index_info('$name')"), oracle.rows(migrated, "PRAGMA index_info('$name')"))
                }
            }
            oracle.checkIntegrity(expected)
        }
    }

    @Test fun `fresh v3 from committed SQL opens with Room validation`() {
        val name = "library-fresh-export.db"
        context.deleteDatabase(name)
        try {
            oracle.helper(name, 3).use { it.writableDatabase }
            open(name).use { assertSchemaParity(it.openHelper.writableDatabase) }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun `mid DDL failure rolls back old history then second open recovers`() = rollback("ALTER TABLE media_items ADD COLUMN widthPx")
    @Test fun `mid backfill failure rolls back old history then second open recovers`() = rollback("INSERT INTO moment_metadata")

    private fun rollback(afterSql: String) {
        val name = "library-rollback-${afterSql.hashCode()}.db"
        val before = seeded(name, 2)
        var injected = false
        val failure = object : Migration(2, 3) {
            override fun migrate(connection: SQLiteConnection) {
                Cy01DatabaseFactory.MIGRATION_2_3.migrate(object : SQLiteConnection by connection {
                    override fun prepare(sql: String): SQLiteStatement {
                        val statement = connection.prepare(sql)
                        return object : SQLiteStatement by statement {
                            override fun step(): Boolean {
                                val result = statement.step()
                                if (sql.trimStart().startsWith(afterSql)) {
                                    injected = true
                                    error("synthetic migration failure")
                                }
                                return result
                            }
                        }
                    }
                })
            }
        }
        try {
            open(name, failure).use { room ->
                try {
                    Cy01DatabaseFactory.openVerified({ room }) { it.openHelper.writableDatabase }
                    fail("fault did not fail open")
                }
                catch (expected: IllegalStateException) { assertTrue(injected) }
                assertFalse(room.isOpen)
            }
            oracle.helper(name, 2).use { helper ->
                val db = helper.writableDatabase
                assertEquals(before, oracle.inventory(db, 2))
                assertEquals(listOf(listOf("int:2")), oracle.rows(db, "PRAGMA user_version"))
                assertEquals(emptyList<List<String>>(), oracle.rows(db, "SELECT name FROM sqlite_master WHERE name = 'moment_metadata'"))
                oracle.checkIntegrity(db)
            }
            open(name).use { room ->
                assertEquals(before, oracle.inventory(room.openHelper.writableDatabase, 2))
                assertDefaults(room.openHelper.writableDatabase)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun `oracle rejects row loss even when Room accepts schema`() {
        val name = "library-row-mutation.db"
        val before = seeded(name, 2)
        val mutated = object : Migration(2, 3) {
            override fun migrate(connection: SQLiteConnection) {
                Cy01DatabaseFactory.MIGRATION_2_3.migrate(connection)
                connection.execSQL("DELETE FROM events WHERE id = 9")
            }
        }
        try {
            open(name, mutated).use { room ->
                val after = oracle.inventory(room.openHelper.writableDatabase, 2)
                assertNotEquals("preservation oracle must detect a schema-valid deletion", before, after)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun `complete FTS oracle rejects an unprobed rowid moved to an orphan during either migration chain`() {
        for (version in listOf(1, 2)) {
            val name = "fts-m$version.db"
            val before = seeded(name, version)
            val mutated = object : Migration(2, 3) {
                override fun migrate(connection: SQLiteConnection) {
                    Cy01DatabaseFactory.MIGRATION_2_3.migrate(connection)
                    connection.execSQL("INSERT INTO utterances_fts(rowid, text) SELECT 24, text FROM utterances_fts WHERE rowid = 23")
                    connection.execSQL("DELETE FROM utterances_fts WHERE rowid = 23")
                }
            }
            try {
                open(name, mutated).use { room ->
                    val db = room.openHelper.writableDatabase // This corruption still passes Room validation.
                    val after = oracle.inventory(db, version)
                    assertEquals(before.tables - "utterances_fts", after.tables - "utterances_fts")
                    assertEquals(before.sequences, after.sequences)
                    assertEquals(before.search, after.search) // None of the sampled MATCH probes selects row 23.
                    val oldPairs = before.tables.getValue("utterances_fts")
                    val newPairs = after.tables.getValue("utterances_fts")
                    assertEquals(listOf("int:2", "int:9", "int:23"), oldPairs.map { it.first() })
                    assertEquals(listOf("int:2", "int:9", "int:24"), newPairs.map { it.first() })
                    assertEquals(oldPairs.map { it.drop(1) }, newPairs.map { it.drop(1) })
                    val comparison = assertThrows(AssertionError::class.java) {
                        assertEquals("Complete preservation inventory", before, after)
                    }
                    assertTrue(comparison.message!!.startsWith("Complete preservation inventory"))
                    assertEquals(listOf(listOf("text:ok")), oracle.rows(db, "PRAGMA integrity_check"))
                    assertEquals(emptyList<List<String>>(), oracle.rows(db, "PRAGMA foreign_key_check"))
                    db.execSQL("INSERT INTO utterances_fts(utterances_fts) VALUES('integrity-check')")
                    val mapping = assertThrows(AssertionError::class.java) { oracle.checkFtsSources(db) }
                    assertTrue(mapping.message!!.startsWith("FTS source mapping: utterances_fts"))
                }
            } finally { context.deleteDatabase(name) }
        }
    }

    @Test fun `large synthetic metadata backfill and bounded pin reads preserve all old values`() {
        val name = "scale.db"
        seeded(name, 2)
        try {
            val before = oracle.helper(name, 2).use { helper ->
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    for (id in 10000..14999) {
                        db.execSQL("""INSERT INTO utterances (id, startedAtEpochMs, endedAtEpochMs, text, captureOrigin, residency, sentToCloud)
                            VALUES (?, ?, ?, ?, 'AMBIENT', 'ON_DEVICE_ONLY', 0)""", arrayOf<Any>(id, id, id + 1, "scale coffee $id"))
                        db.execSQL("INSERT INTO utterances_fts (rowid, text) VALUES (?, ?)", arrayOf<Any>(id, "scale coffee $id"))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                oracle.inventory(db, 2)
            }
            open(name).use { room ->
                val started = System.nanoTime()
                val db = room.openHelper.writableDatabase
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                assertEquals(before, oracle.inventory(db, 2))
                assertEquals(listOf(listOf("int:5009")), oracle.rows(db, "SELECT count(*) FROM moment_metadata"))
                db.execSQL("UPDATE moment_metadata SET pinned = 1 WHERE utteranceId IS NOT NULL")
                val readStarted = System.nanoTime()
                val pins = kotlinx.coroutines.runBlocking { room.momentMetadataDao().pinned(25) }
                val readMs = (System.nanoTime() - readStarted) / 1_000_000
                assertEquals(25, pins.size)
                println("Library migration synthetic 5003 utterances: verified open/backfill ${elapsedMs}ms; bounded 25 pins ${readMs}ms")
                oracle.checkIntegrity(db)
            }
        } finally { context.deleteDatabase(name) }
    }
}
