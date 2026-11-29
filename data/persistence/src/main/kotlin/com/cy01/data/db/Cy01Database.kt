package com.cy01.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * The single Room database for the CY01 companion app.
 *
 * Four decisions were made deliberately for schema v1, because each is
 * expensive or impossible to retrofit onto real user data later. See the
 * referenced KDoc on each for the full reasoning:
 *
 *  1. [EventEntity.rawHex] is stored on every event row, decoded or not.
 *  2. [UtteranceFtsEntity] provides FTS4 search over transcript text.
 *  3. [UtteranceEntity.embedding] reserves a BLOB column for semantic search.
 *  4. The database is opened encrypted in production -- see
 *     [Cy01DatabaseFactory]. Unit tests build this class directly with an
 *     unencrypted in-memory driver instead (see `TestDatabases` in the test
 *     source set); encryption is a property of *how the file is opened*, not
 *     of the schema, so it does not need to be exercised to test a DAO query.
 *
 * `exportSchema = true` and the `room.schemaLocation` KSP argument in this
 * module's `build.gradle.kts` together commit a JSON snapshot of this schema
 * under `data/persistence/schemas/`. That snapshot is what makes a future
 * version-2 migration reviewable as a diff against what v1 actually shipped,
 * which is also why [fallbackToDestructiveMigration][androidx.room.RoomDatabase.Builder]
 * must never be used here: silently dropping and recreating the database would
 * destroy the transcripts this schema exists to keep.
 */
@Database(
    entities = [
        DeviceEntity::class,
        SessionEntity::class,
        EventEntity::class,
        UtteranceEntity::class,
        UtteranceFtsEntity::class,
        AssistantTurnEntity::class,
        MediaItemEntity::class,
        MomentMetadataEntity::class,
        PhotoSourceEntity::class,
        UtteranceCorrectionEntity::class,
        VisionTurnEntity::class,
        PendingFileDeletionEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class Cy01Database : RoomDatabase() {
    abstract fun deviceDao(): DeviceDao
    abstract fun sessionDao(): SessionDao
    abstract fun eventDao(): EventDao
    abstract fun utteranceDao(): UtteranceDao
    abstract fun assistantTurnDao(): AssistantTurnDao
    abstract fun mediaItemDao(): MediaItemDao
    abstract fun momentMetadataDao(): MomentMetadataDao
    abstract fun photoSourceDao(): PhotoSourceDao
    abstract fun utteranceCorrectionDao(): UtteranceCorrectionDao
    abstract fun visionTurnDao(): VisionTurnDao
    abstract fun pendingFileDeletionDao(): PendingFileDeletionDao

    companion object {
        const val DATABASE_NAME = "cy01.db"
    }
}
