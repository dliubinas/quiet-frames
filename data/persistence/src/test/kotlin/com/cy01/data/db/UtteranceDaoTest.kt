package com.cy01.data.db

import com.cy01.ai.AiProvenance
import com.cy01.model.CaptureOrigin
import com.cy01.model.Provenance
import com.cy01.model.Residency
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UtteranceDaoTest {
    private lateinit var db: Cy01Database
    private lateinit var dao: UtteranceDao

    @Before
    fun createDb() {
        db = inMemoryCy01Database()
        dao = db.utteranceDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    private fun utterance(text: String, startedAtEpochMs: Long = 1_000L) = UtteranceEntity.captured(
        sessionId = null,
        startedAtEpochMs = startedAtEpochMs,
        endedAtEpochMs = startedAtEpochMs + 500,
        text = text,
        provenance = Provenance(CaptureOrigin.AMBIENT, startedAtEpochMs),
    )

    @Test
    fun insert_roundTripsThroughGetById() = runTest {
        val id = dao.insert(utterance("meet me at the coffee shop on fifth"))

        val stored = dao.getById(id)

        assertEquals("meet me at the coffee shop on fifth", stored?.text)
        assertEquals(CaptureOrigin.AMBIENT.name, stored?.captureOrigin)
    }

    @Test
    fun captured_derivesResidencyFromProvenance() = runTest {
        val id = dao.insert(utterance("ambient audio never leaves the phone"))

        val stored = dao.getById(id)

        // AMBIENT capture must be ON_DEVICE_ONLY -- see Provenance.residency.
        assertEquals("ON_DEVICE_ONLY", stored?.residency)
    }

    @Test
    fun captured_roundTripsRecognizerProvenance() = runTest {
        val row = UtteranceEntity.captured(
            sessionId = null, startedAtEpochMs = 1000, endedAtEpochMs = 1500,
            text = "recognizer identity", provenance = Provenance(CaptureOrigin.AMBIENT, 1000),
            asrProvenance = AiProvenance("sherpa-onnx", "parakeet-tdt-ctc-110m-int8", 3,
                Residency.ON_DEVICE_ONLY),
        )
        val id = dao.insert(row)
        val stored = dao.getById(id)
        assertEquals("sherpa-onnx", stored?.asrProviderId)
        assertEquals("parakeet-tdt-ctc-110m-int8", stored?.asrModelId)
    }

    @Test
    fun search_matchesOnIndexedText() = runTest {
        dao.insert(utterance("meet me at the coffee shop on fifth"))
        dao.insert(utterance("the train leaves at nine"))

        val results = dao.search("coffee").first()

        assertEquals(1, results.size)
        assertTrue(results.single().text.contains("coffee"))
    }

    @Test
    fun search_afterUpdate_reflectsNewText_notOldText() = runTest {
        val id = dao.insert(utterance("origional misspelled wrod"))
        val updated = dao.getById(id)!!.copy(text = "original corrected word")

        dao.update(updated)

        assertEquals(1, dao.search("corrected").first().size)
        assertEquals(0, dao.search("misspelled").first().size)
    }

    @Test
    fun search_afterDelete_noLongerMatches() = runTest {
        val id = dao.insert(utterance("this utterance will be deleted"))
        val entity = dao.getById(id)!!

        dao.delete(entity)

        assertEquals(0, dao.search("deleted").first().size)
        assertNull(dao.getById(id))
    }

    @Test
    fun search_supportsPrefixQueries() = runTest {
        dao.insert(utterance("remind me to call the dentist"))

        val results = dao.search("dent*").first()

        assertEquals(1, results.size)
    }

    @Test
    fun searchSanitized_matchesPrefixesAndHandlesSpecialCharacters() = runTest {
        dao.insert(utterance("meet me at the coffee shop on fifth"))
        dao.insert(utterance("remember to buy milk"))

        // Prefix match without user typing *
        val prefixResults = dao.searchSanitized("coff").first()
        assertEquals(1, prefixResults.size)
        assertEquals("meet me at the coffee shop on fifth", prefixResults.single().text)

        // Multiple words
        val multiResults = dao.searchSanitized("coffee shop").first()
        assertEquals(1, multiResults.size)

        // Special characters and punctuation should be safely handled
        val punctuationResults = dao.searchSanitized("coffee? \"shop\"!").first()
        assertEquals(1, punctuationResults.size)

        // Blank or whitespace query yields empty list without hitting SQLite
        val emptyResults = dao.searchSanitized("   ").first()
        assertTrue(emptyResults.isEmpty())

        // Punctuation only yields empty list
        val punctuationOnly = dao.searchSanitized("??!!--").first()
        assertTrue(punctuationOnly.isEmpty())
    }

    @Test
    fun countSentToCloud_countsOnlyMatchingResidencyAndFlag() = runTest {
        val onDeviceNotSent = utterance("stays local")
        // All audio capture is ON_DEVICE_ONLY by construction (Provenance.residency
        // never allows cloud for either AMBIENT or USER_INITIATED origin -- audio
        // itself never gets a cloud path). CLOUD_ALLOWED here models the separate,
        // later, explicit-consent escalation the derived *text* can be given after
        // capture -- exactly the fact this column exists to audit -- so the
        // override is deliberate, not a stand-in for a captured() derivation.
        val cloudAllowedAndSent = UtteranceEntity.captured(
            sessionId = null,
            startedAtEpochMs = 2_000L,
            endedAtEpochMs = 2_500L,
            text = "explicitly shared with the assistant",
            provenance = Provenance(CaptureOrigin.USER_INITIATED, 2_000L),
        ).copy(residency = "CLOUD_ALLOWED", sentToCloud = true)

        dao.insert(onDeviceNotSent)
        dao.insert(cloudAllowedAndSent)

        assertEquals(0, dao.countSentToCloud("ON_DEVICE_ONLY"))
        assertEquals(1, dao.countSentToCloud("CLOUD_ALLOWED"))
    }
}
