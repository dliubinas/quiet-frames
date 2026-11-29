package com.cy01.data.db

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** Additive only: no old-row updates, FTS rebuild, file reads, or provider/device work. */
internal object LibraryV3Migration : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        val statements = listOf(
            """CREATE TABLE photo_sources (
  id TEXT NOT NULL PRIMARY KEY,
  sessionId INTEGER,
  protocolPhotoId INTEGER,
  observedAtEpochMs INTEGER NOT NULL,
  capturedAtEpochMs INTEGER,
  FOREIGN KEY(sessionId) REFERENCES sessions(id) ON DELETE SET NULL
)""",
            """CREATE INDEX index_photo_sources_sessionId ON photo_sources(sessionId)""",
            """CREATE TABLE utterance_corrections (
  id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  utteranceId INTEGER NOT NULL,
  revision INTEGER NOT NULL,
  rawText TEXT NOT NULL,
  correctedText TEXT NOT NULL,
  createdAtEpochMs INTEGER NOT NULL,
  authorKind TEXT NOT NULL DEFAULT 'OWNER',
  FOREIGN KEY(utteranceId) REFERENCES utterances(id) ON DELETE CASCADE
)""",
            """CREATE UNIQUE INDEX index_utterance_corrections_utteranceId_revision
  ON utterance_corrections(utteranceId, revision)""",
            """ALTER TABLE assistant_turns ADD COLUMN correctionId INTEGER
  REFERENCES utterance_corrections(id) ON DELETE SET NULL""",
            """CREATE INDEX index_assistant_turns_correctionId ON assistant_turns(correctionId)""",
            """ALTER TABLE media_items ADD COLUMN mediaKind TEXT NOT NULL DEFAULT 'UNKNOWN'""",
            """ALTER TABLE media_items ADD COLUMN widthPx INTEGER""",
            """ALTER TABLE media_items ADD COLUMN heightPx INTEGER""",
            """ALTER TABLE media_items ADD COLUMN sha256 TEXT""",
            """ALTER TABLE media_items ADD COLUMN photoSourceId TEXT
  REFERENCES photo_sources(id) ON DELETE SET NULL""",
            """ALTER TABLE media_items ADD COLUMN sourceLinkBasis TEXT""",
            """CREATE INDEX index_media_items_photoSourceId ON media_items(photoSourceId)""",
            """CREATE TABLE vision_turns (
  id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  thumbnailMediaId INTEGER,
  thumbnailSourceKey TEXT NOT NULL,
  thumbnailSha256 TEXT NOT NULL,
  thumbnailWidthPx INTEGER NOT NULL,
  thumbnailHeightPx INTEGER NOT NULL,
  prompt TEXT NOT NULL,
  responseText TEXT NOT NULL,
  requestedAtEpochMs INTEGER NOT NULL,
  createdAtEpochMs INTEGER NOT NULL,
  payloadKind TEXT NOT NULL DEFAULT 'THUMBNAIL_IMAGE_AND_TEXT',
  providerId TEXT NOT NULL,
  modelId TEXT NOT NULL,
  latencyMs INTEGER NOT NULL,
  residency TEXT NOT NULL,
  tokenCount INTEGER,
  FOREIGN KEY(thumbnailMediaId) REFERENCES media_items(id) ON DELETE SET NULL
)""",
            """CREATE INDEX index_vision_turns_thumbnailMediaId ON vision_turns(thumbnailMediaId)""",
            """CREATE INDEX index_vision_turns_createdAtEpochMs ON vision_turns(createdAtEpochMs)""",
            """CREATE TABLE moment_metadata (
  sourceKey TEXT NOT NULL PRIMARY KEY,
  utteranceId INTEGER,
  turnId INTEGER,
  mediaId INTEGER,
  visionId INTEGER,
  title TEXT,
  pinned INTEGER NOT NULL DEFAULT 0,
  createdAtEpochMs INTEGER NOT NULL,
  updatedAtEpochMs INTEGER NOT NULL,
  FOREIGN KEY(utteranceId) REFERENCES utterances(id) ON DELETE CASCADE,
  FOREIGN KEY(turnId) REFERENCES assistant_turns(id) ON DELETE CASCADE,
  FOREIGN KEY(mediaId) REFERENCES media_items(id) ON DELETE CASCADE,
  FOREIGN KEY(visionId) REFERENCES vision_turns(id) ON DELETE CASCADE
)""",
            """CREATE UNIQUE INDEX index_moment_metadata_utteranceId ON moment_metadata(utteranceId)""",
            """CREATE UNIQUE INDEX index_moment_metadata_turnId ON moment_metadata(turnId)""",
            """CREATE UNIQUE INDEX index_moment_metadata_mediaId ON moment_metadata(mediaId)""",
            """CREATE UNIQUE INDEX index_moment_metadata_visionId ON moment_metadata(visionId)""",
            """CREATE INDEX index_moment_metadata_pinned_updatedAtEpochMs
  ON moment_metadata(pinned, updatedAtEpochMs)""",
            """CREATE TABLE pending_file_deletions (
  id TEXT NOT NULL PRIMARY KEY,
  rootName TEXT NOT NULL,
  relativePath TEXT NOT NULL,
  expectedSha256 TEXT,
  expectedSizeBytes INTEGER,
  queuedAtEpochMs INTEGER NOT NULL,
  attemptCount INTEGER NOT NULL DEFAULT 0,
  lastAttemptAtEpochMs INTEGER,
  lastErrorCode TEXT,
  state TEXT NOT NULL DEFAULT 'PENDING'
)""",
            """CREATE UNIQUE INDEX index_pending_file_deletions_rootName_relativePath
  ON pending_file_deletions(rootName, relativePath)""",
            """CREATE INDEX index_pending_file_deletions_state_queuedAtEpochMs
  ON pending_file_deletions(state, queuedAtEpochMs)""",
        )
        statements.forEach { connection.execSQL(it) }
        val migrationEpochMs = System.currentTimeMillis()
        for ((table, prefix, column) in listOf(
            Triple("utterances", "u", "utteranceId"),
            Triple("assistant_turns", "t", "turnId"),
            Triple("media_items", "m", "mediaId"),
        )) {
            connection.prepare("""INSERT INTO moment_metadata
                (sourceKey, $column, title, pinned, createdAtEpochMs, updatedAtEpochMs)
                SELECT '$prefix:' || id, id, NULL, 0, ?, ? FROM $table""").use { statement ->
                statement.bindLong(1, migrationEpochMs)
                statement.bindLong(2, migrationEpochMs)
                statement.step()
            }
        }
    }
}