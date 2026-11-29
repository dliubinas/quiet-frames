# Room v1-to-v2 migration check

`AsrProvenanceMigrationTest` creates an unencrypted SQLite database from the
committed `schemas/com.cy01.data.db.Cy01Database/1.json` SQL, seeds transcript,
FTS, session, device, and assistant-turn rows, then opens it with Room v2 and
`MIGRATION_1_2`. Room validates the migrated schema; the test checks retained
rows, search results, nullable ASR columns, and foreign keys. The committed
schema is supplied as a local test asset.

Production databases are encrypted with SQLCipher through
`Cy01DatabaseFactory.openVerified`. Its Android native library cannot load in
this host-JVM Robolectric test, so the encrypted open and key handling remain
for separately authorized live-device acceptance before installing this build
over an existing installation. This test does not weaken or bypass production encryption.
