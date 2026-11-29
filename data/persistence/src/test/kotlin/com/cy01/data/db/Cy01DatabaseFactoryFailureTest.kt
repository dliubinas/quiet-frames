package com.cy01.data.db

import androidx.room.Room
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Inject native/key failures without claiming Android SQLCipher or real-key evidence. */
@RunWith(RobolectricTestRunner::class)
class Cy01DatabaseFactoryFailureTest {
    @Test fun `verification failure closes an already open handle and retains primary cause`() {
        val database = inMemoryCy01Database()
        database.openHelper.writableDatabase
        assertTrue(database.isOpen)
        val failure = IllegalStateException("synthetic verification failure")
        try {
            Cy01DatabaseFactory.openVerified({ database }) { throw failure }
            fail("verification failure must escape")
        } catch (actual: IllegalStateException) { assertSame(failure, actual) }
        assertFalse(database.isOpen)
    }

    @Test fun `native load failure does not verify retry or create a replacement`() {
        val failure = UnsatisfiedLinkError("synthetic native failure")
        var creates = 0
        var verifies = 0
        try {
            Cy01DatabaseFactory.openVerified({ creates++; throw failure }) { verifies++ }
            fail("native failure escaped the fail-closed gate")
        } catch (actual: UnsatisfiedLinkError) { assertSame(failure, actual) }
        assertEquals(1, creates)
        assertEquals(0, verifies)
    }

    @Test fun `injected wrong key closes handle without replacing or changing old history`() {
        val context = RuntimeEnvironment.getApplication()
        val name = "library-key-failure.db"
        context.deleteDatabase(name)
        val oracle = LibraryMigrationOracle
        val before = oracle.helper(name, 2).use {
            oracle.seed(it.writableDatabase, 2)
            oracle.inventory(it.writableDatabase, 2)
        }
        val failure = android.database.sqlite.SQLiteException("synthetic wrong key")
        var creates = 0
        // A still-lazy v3 handle is closed before any schema/key verification can run.
        val database = Room.databaseBuilder(context, Cy01Database::class.java, name)
            .addMigrations(Cy01DatabaseFactory.MIGRATION_2_3).build()
        try {
            try {
                Cy01DatabaseFactory.openVerified({ creates++; database }) { throw failure }
                fail("key failure did not fail closed")
            } catch (actual: android.database.sqlite.SQLiteException) { assertSame(failure, actual) }
            assertFalse(database.isOpen)
            assertEquals(1, creates)
            oracle.helper(name, 2).use {
                assertEquals(before, oracle.inventory(it.writableDatabase, 2))
                assertEquals(listOf(listOf("int:2")), oracle.rows(it.writableDatabase, "PRAGMA user_version"))
            }
        } finally { database.close(); context.deleteDatabase(name) }
    }
}
