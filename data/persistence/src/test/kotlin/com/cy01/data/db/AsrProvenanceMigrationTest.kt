package com.cy01.data.db

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AsrProvenanceMigrationTest {
    @Test
    fun `real v1 transcript and search survive Room v2 open`() = runBlocking {
        val name = "asr-migration-test.db"
        RuntimeEnvironment.getApplication().deleteDatabase(name)
        // Room's MigrationTestHelper is available, but its SupportSQLiteDriver
        // rejects Robolectric's absolute database path on Windows. Execute the
        // exact committed schema SQL instead, including indices and identity.
        val schema = JSONObject(
            RuntimeEnvironment.getApplication().assets.open(
                "com.cy01.data.db.Cy01Database/1.json",
            ).bufferedReader().use { it.readText() },
        ).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                            val indices = entity.optJSONArray("indices") ?: continue
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql")
                                    .replace("${'$'}{TABLE_NAME}", table))
                            }
                        }
                        val setup = schema.getJSONArray("setupQueries")
                        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        error("v1 setup must not upgrade itself")
                    }
                }).build(),
        )
        try {
            val v1 = helper.writableDatabase
            v1.execSQL("INSERT INTO devices (id, displayName, firstSeenAtEpochMs) VALUES ('device', 'CY01', 100)")
            v1.execSQL("INSERT INTO sessions (id, deviceId, startedAtEpochMs) VALUES (3, 'device', 200)")
            v1.execSQL(
                """INSERT INTO utterances (id, sessionId, startedAtEpochMs, endedAtEpochMs,
                    text, speakerId, captureOrigin, residency, sentToCloud, embedding)
                    VALUES (7, 3, 300, 350, 'coffee shop meeting', 'owner',
                    'USER_INITIATED', 'ON_DEVICE_ONLY', 0, X'010203')""",
            )
            v1.execSQL(
                """INSERT INTO utterances (id, sessionId, startedAtEpochMs, endedAtEpochMs,
                    text, captureOrigin, residency, sentToCloud)
                    VALUES (8, 3, 400, 450, 'train departure', 'AMBIENT', 'ON_DEVICE_ONLY', 0)""",
            )
            v1.execSQL("INSERT INTO utterances_fts (rowid, text) VALUES (7, 'coffee shop meeting')")
            v1.execSQL("INSERT INTO utterances_fts (rowid, text) VALUES (8, 'train departure')")
            v1.execSQL(
                """INSERT INTO assistant_turns (id, utteranceId, createdAtEpochMs, prompt,
                    responseText, providerId, modelId, latencyMs, residency)
                    VALUES (9, 7, 500, 'Where?', 'At the coffee shop', 'local', 'test', 10,
                    'ON_DEVICE_ONLY')""",
            )
            v1.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        } finally {
            helper.close()
        }

        // This is the app's Room v2 open path, with its actual migration and
        // Room's generated schema validation. SQLCipher open is Android-only.
        val db = Room.databaseBuilder(
            RuntimeEnvironment.getApplication(), V2TestDatabase::class.java, name,
        ).addMigrations(Cy01DatabaseFactory.MIGRATION_1_2).build()
        try {
            val rows = db.utteranceDao().observeAll().first()
            assertEquals(listOf(8L, 7L), rows.map { it.id })
            val coffee = rows.single { it.id == 7L }
            assertEquals(3L, coffee.sessionId)
            assertEquals(300L, coffee.startedAtEpochMs)
            assertEquals(350L, coffee.endedAtEpochMs)
            assertEquals("coffee shop meeting", coffee.text)
            assertEquals("owner", coffee.speakerId)
            assertEquals("USER_INITIATED", coffee.captureOrigin)
            assertEquals("ON_DEVICE_ONLY", coffee.residency)
            assertEquals(false, coffee.sentToCloud)
            assertNull(coffee.sentToCloudAtEpochMs)
            assertNull(coffee.sentToProviderId)
            assertTrue(coffee.embedding!!.contentEquals(byteArrayOf(1, 2, 3)))
            assertNull(coffee.asrProviderId)
            assertNull(coffee.asrModelId)
            val train = rows.single { it.id == 8L }
            assertEquals(3L, train.sessionId)
            assertEquals(400L, train.startedAtEpochMs)
            assertEquals(450L, train.endedAtEpochMs)
            assertEquals("train departure", train.text)
            assertNull(train.speakerId)
            assertEquals("AMBIENT", train.captureOrigin)
            assertEquals("ON_DEVICE_ONLY", train.residency)
            assertEquals(false, train.sentToCloud)
            assertNull(train.sentToCloudAtEpochMs)
            assertNull(train.sentToProviderId)
            assertNull(train.embedding)
            assertNull(train.asrProviderId)
            assertNull(train.asrModelId)
            assertEquals(listOf(7L), db.utteranceDao().search("coffee").first().map { it.id })
            assertEquals(listOf(8L), db.utteranceDao().search("train").first().map { it.id })
            db.openHelper.readableDatabase.query(
                "SELECT utteranceId, createdAtEpochMs, prompt, responseText, providerId, modelId, latencyMs, residency, tokenCount FROM assistant_turns WHERE id = 9",
            ).use {
                assertTrue(it.moveToFirst())
                assertEquals(7L, it.getLong(0))
                assertEquals(500L, it.getLong(1))
                assertEquals("Where?", it.getString(2))
                assertEquals("At the coffee shop", it.getString(3))
                assertEquals("local", it.getString(4))
                assertEquals("test", it.getString(5))
                assertEquals(10L, it.getLong(6))
                assertEquals("ON_DEVICE_ONLY", it.getString(7))
                assertTrue(it.isNull(8))
                assertEquals(1, it.count)
            }
            db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use {
                assertEquals(0, it.count)
            }
        } finally {
            db.close()
            RuntimeEnvironment.getApplication().deleteDatabase(name)
        }
    }
}
