package com.cy01.companion.media

import com.cy01.link.transfer.DeletionTriggerResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PreferencesDeletionResultStoreTest {
    @Test fun `availability is read only device bound and spent across restart`() {
        var address: String? = "AA:BB:CC:DD:EE:FF"
        val context = RuntimeEnvironment.getApplication()
        val store = PreferencesDeletionResultStore(context) { address }
        assertEquals(ImportPermitStatus.Unknown, store.importPermitStatus())
        assertTrue(store.save(DeletionTriggerResult.ExitClearsAlbum))
        repeat(2) { assertEquals(ImportPermitStatus.Available, store.importPermitStatus()) }
        assertEquals(DeletionTriggerResult.ExitClearsAlbum, store.consumeImportPermit())
        val restarted = PreferencesDeletionResultStore(context) { address }
        assertEquals(ImportPermitStatus.Spent, restarted.importPermitStatus())
        assertNull(restarted.consumeImportPermit())
        address = "00:11:22:33:44:55"
        assertEquals(ImportPermitStatus.Unknown, restarted.importPermitStatus())
        address = null
        assertEquals(ImportPermitStatus.Unknown, restarted.importPermitStatus())
    }
    @Test fun `recorded result survives a new store instance and is bound to the selected glasses`() {
        val context = RuntimeEnvironment.getApplication()
        var address = "AA:BB:CC:DD:EE:FF"
        val first = PreferencesDeletionResultStore(context) { address }
        assertTrue(first.save(null))
        assertNull(first.read())
        assertTrue(first.save(DeletionTriggerResult.ExitClearsAlbum))
        assertEquals(DeletionTriggerResult.ExitClearsAlbum,
            PreferencesDeletionResultStore(context) { address }.read())
        address = "00:11:22:33:44:55"
        assertNull(PreferencesDeletionResultStore(context) { address }.read())
        address = "AA:BB:CC:DD:EE:FF"
        assertTrue(first.save(DeletionTriggerResult.ListingClearsAlbum))
        assertEquals(DeletionTriggerResult.ListingClearsAlbum,
            PreferencesDeletionResultStore(context) { address }.read())
        assertTrue(first.save(null))
        assertNull(PreferencesDeletionResultStore(context) { address }.read())
    }
}
