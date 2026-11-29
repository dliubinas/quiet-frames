package com.cy01.data.db

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.robolectric.RuntimeEnvironment

/** Synthetic only: execute every committed entity/index/setup statement, never a private DB. */
internal object LibraryMigrationOracle {
    fun schema(version: Int): JSONObject = JSONObject(
        RuntimeEnvironment.getApplication().assets.open("com.cy01.data.db.Cy01Database/$version.json")
            .bufferedReader().use { it.readText() },
    ).getJSONObject("database")

    fun helper(name: String, version: Int): SupportSQLiteOpenHelper =
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
                .name(name).callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onConfigure(db: SupportSQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val schema = schema(version)
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                            val indices = entity.optJSONArray("indices") ?: continue
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                            }
                        }
                        val setup = schema.getJSONArray("setupQueries")
                        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                        error("Oracle helpers never migrate")
                }).build(),
        )

    /** Each nullable old column has null and non-null cases; IDs overlap across source tables. */
    fun seed(db: SupportSQLiteDatabase, version: Int) {
        db.execSQL("INSERT INTO devices VALUES ('d1', 'CY01 synthetic', 100, 200)")
        db.execSQL("INSERT INTO devices VALUES ('d9', NULL, 300, NULL)")
        db.execSQL("INSERT INTO devices VALUES ('d9000', 'deleted high key', 1, 2)")
        db.execSQL("DELETE FROM devices WHERE id = 'd9000'")
        db.execSQL("INSERT INTO sessions VALUES (2, 'd1', 400, 500, 'explicit', 517)")
        db.execSQL("INSERT INTO sessions VALUES (9, 'd9', 600, NULL, NULL, NULL)")
        val eventColumns = schema(version).getJSONArray("entities").getJSONObject(2).getJSONArray("fields")
        for (id in listOf(2, 9, 9000)) {
            val values = (0 until eventColumns.length()).map { i ->
                when (eventColumns.getJSONObject(i).getString("columnName")) {
                    "id" -> id.toString()
                    "sessionId" -> "2"
                    "receivedAtEpochMs" -> "700"
                    "eventType" -> "'UNKNOWN'"
                    "rawHex" -> "'aabb00ff'"
                    else -> if (id == 9) "NULL" else (i + 1).toString()
                }
            }
            db.execSQL("INSERT INTO events VALUES (${values.joinToString()})")
        }
        for (id in listOf(2, 9, 23, 9000)) {
            val known = id == 2
            val attribution = if (version == 2) ", ${if (known) "'sherpa-onnx', 'parakeet-tdt-ctc-110m'" else "NULL, NULL"}" else ""
            val text = when (id) { 2 -> "coffee shop meeting"; 9 -> "train departure punctuation!"; else -> "Unicode café words $id" }
            db.execSQL("""INSERT INTO utterances
                (id, sessionId, startedAtEpochMs, endedAtEpochMs, text, speakerId, captureOrigin,
                 residency, sentToCloud, sentToCloudAtEpochMs, sentToProviderId, embedding${if (version == 2) ", asrProviderId, asrModelId" else ""})
                VALUES ($id, ${if (known) "2" else "NULL"}, 800, 850, '$text', ${if (known) "'owner'" else "NULL"},
                 '${if (known) "USER_INITIATED" else "AMBIENT"}', '${if (known) "CLOUD_ALLOWED" else "ON_DEVICE_ONLY"}',
                 ${if (known) "1, 900, 'openai', X'0001ff80'" else "0, NULL, NULL, NULL"}$attribution)""")
            db.execSQL("INSERT INTO utterances_fts (rowid, text) VALUES ($id, '$text')")
            db.execSQL("""INSERT INTO assistant_turns
                (id, utteranceId, createdAtEpochMs, prompt, responseText, providerId, modelId, latencyMs, residency, tokenCount)
                VALUES ($id, ${if (known) "2" else "NULL"}, 1000, 'frozen prompt $id', 'answer $id',
                 'openai', 'gpt-4.1-mini', 123, 'CLOUD_ALLOWED', ${if (known) "42" else "NULL"})""")
            db.execSQL("""INSERT INTO media_items
                (id, sessionId, localUri, mimeType, capturedAtEpochMs, captureOrigin, residency, sizeBytes,
                 sentToCloud, sentToCloudAtEpochMs, sentToProviderId)
                VALUES ($id, ${if (known) "2" else "NULL"}, 'file:///synthetic/shared.jpg', 'image/jpeg', 1100,
                 'USER_INITIATED', 'CLOUD_ALLOWED', ${if (known) "1234, 1, 1200, 'anthropic'" else "NULL, 0, NULL, NULL"})""")
        }
        // Deleted high IDs must stay in sqlite_sequence without dangling FTS/source links.
        for (table in listOf("events", "assistant_turns", "media_items", "utterances")) db.execSQL("DELETE FROM $table WHERE id = 9000")
        db.execSQL("DELETE FROM utterances_fts WHERE rowid = 9000")
        db.execSQL("INSERT INTO sessions (id, deviceId, startedAtEpochMs) VALUES (9000, 'd1', 1)")
        db.execSQL("DELETE FROM sessions WHERE id = 9000")
        checkIntegrity(db)
    }

    data class Inventory(val tables: Map<String, List<List<String>>>, val sequences: List<List<String>>, val search: Map<String, List<List<String>>>)

    fun inventory(db: SupportSQLiteDatabase, version: Int): Inventory {
        val entities = schema(version).getJSONArray("entities")
        val tables = (0 until entities.length()).associate { i ->
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            val fields = entity.getJSONArray("fields")
            val isFts = entity.has("ftsVersion")
            // Room exports an FTS rowid separately from fields. Ordering by it alone loses identity.
            val columns = ((if (isFts) listOf("rowid") else emptyList()) +
                (0 until fields.length()).map { fields.getJSONObject(it).getString("columnName") }).distinct()
            table to rows(db, "SELECT ${columns.joinToString { "`$it`" }} FROM `$table` ORDER BY ${if (isFts) "rowid" else "id"}")
        }
        return Inventory(tables, rows(db, "SELECT name, seq FROM sqlite_sequence WHERE name IN ('sessions','events','utterances','assistant_turns','media_items') ORDER BY name"),
            listOf("coffee", "\"coffee shop\"", "tra*", UtteranceDao.sanitizeFtsQuery("punctuation!"))
                .associateWith { rows(db, "SELECT rowid, text FROM utterances_fts WHERE utterances_fts MATCH ? ORDER BY rowid", arrayOf(it)) })
    }

    /** Type prefixes preserve nulls, INTEGER/TEXT distinctions and exact BLOB bytes. */
    fun rows(db: SupportSQLiteDatabase, sql: String, args: Array<out Any?> = emptyArray()): List<List<String>> =
        db.query(sql, args).use { cursor -> buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { i -> when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> "null"
                Cursor.FIELD_TYPE_BLOB -> "blob:" + cursor.getBlob(i).joinToString("") { "%02x".format(it) }
                Cursor.FIELD_TYPE_INTEGER -> "int:${cursor.getLong(i)}"
                Cursor.FIELD_TYPE_FLOAT -> "float:${cursor.getDouble(i)}"
                else -> "text:${cursor.getString(i)}"
            } })
        } }

    fun checkIntegrity(db: SupportSQLiteDatabase) {
        assertEquals(listOf(listOf("text:ok")), rows(db, "PRAGMA integrity_check"))
        assertEquals(emptyList<List<String>>(), rows(db, "PRAGMA foreign_key_check"))
        db.execSQL("INSERT INTO utterances_fts(utterances_fts) VALUES('integrity-check')")
        checkFtsSources(db)
    }

    /** Standalone FTS has no FK: compare every ID/content pair to its source, in both directions. */
    fun checkFtsSources(db: SupportSQLiteDatabase) {
        val entities = schema(3).getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            if (!entity.has("ftsVersion")) continue
            val table = entity.getString("tableName")
            // Explicit relationships only; a future FTS table must declare its source here.
            val source = when (table) {
                "utterances_fts" -> "utterances"
                else -> error("Missing FTS source mapping for $table")
            }
            val fields = entity.getJSONArray("fields")
            val content = (0 until fields.length()).joinToString { "`${fields.getJSONObject(it).getString("columnName")}`" }
            assertEquals("FTS source mapping: $table",
                rows(db, "SELECT id, $content FROM `$source` ORDER BY id"),
                rows(db, "SELECT rowid, $content FROM `$table` ORDER BY rowid"))
        }
    }
}
