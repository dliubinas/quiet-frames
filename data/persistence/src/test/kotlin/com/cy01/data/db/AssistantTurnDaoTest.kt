package com.cy01.data.db

import com.cy01.ai.AiProvenance
import com.cy01.model.CaptureOrigin
import com.cy01.model.Residency
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AssistantTurnDaoTest {
    private lateinit var db: Cy01Database
    private lateinit var dao: AssistantTurnDao
    private lateinit var utteranceDao: UtteranceDao

    @Before
    fun createDb() {
        db = inMemoryCy01Database()
        dao = db.assistantTurnDao()
        utteranceDao = db.utteranceDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun of_flattensAiProvenanceOntoTheRow() = runTest {
        val provenance = AiProvenance(
            providerId = "on-device-llama",
            modelId = "llama-3.2-1b",
            latencyMs = 120,
            residency = Residency.ON_DEVICE_ONLY,
            tokenCount = 42,
        )
        val turn = AssistantTurnEntity.of(
            utteranceId = null,
            createdAtEpochMs = 1_000L,
            prompt = "what's on my calendar",
            responseText = "nothing until 3pm",
            provenance = provenance,
        )

        val id = dao.insert(turn)

        val stored = dao.observeAll().first().single { it.id == id }
        assertEquals("on-device-llama", stored.providerId)
        assertEquals("llama-3.2-1b", stored.modelId)
        assertEquals(120L, stored.latencyMs)
        assertEquals("ON_DEVICE_ONLY", stored.residency)
        assertEquals(42, stored.tokenCount)
    }

    @Test
    fun `saved assistant turns are observable newest first after opening history`() = runTest {
        val provenance = AiProvenance("anthropic", "model", 10, Residency.CLOUD_ALLOWED)
        dao.insert(AssistantTurnEntity.of(null, 1_000L, "older", "first reply", provenance))
        dao.insert(AssistantTurnEntity.of(null, 2_000L, "newer", "second reply", provenance))

        val history = db.assistantTurnDao().observeAll().first()

        assertEquals(listOf("newer", "older"), history.map { it.prompt })
        assertEquals(listOf("second reply", "first reply"), history.map { it.responseText })
    }

    @Test
    fun observeForUtterance_returnsOnlyTurnsForThatUtterance() = runTest {
        val provenance = AiProvenance("p", "m", 10, Residency.ON_DEVICE_ONLY)
        // The utteranceId foreign key is real, so the parent rows have to exist
        // before a turn can reference them. Use the ids the DAO actually assigns
        // rather than assuming autoGenerate starts at 1.
        val firstUtteranceId = utteranceDao.insert(utterance("first"))
        val secondUtteranceId = utteranceDao.insert(utterance("second"))
        dao.insert(AssistantTurnEntity.of(utteranceId = firstUtteranceId, createdAtEpochMs = 1_000L, prompt = "a", responseText = "1", provenance = provenance))
        dao.insert(AssistantTurnEntity.of(utteranceId = secondUtteranceId, createdAtEpochMs = 2_000L, prompt = "b", responseText = "2", provenance = provenance))

        val forFirstUtterance = dao.observeForUtterance(firstUtteranceId).first()

        assertEquals(1, forFirstUtterance.size)
        assertEquals("1", forFirstUtterance.single().responseText)
    }

    private fun utterance(text: String) = UtteranceEntity(
        sessionId = null,
        startedAtEpochMs = 0L,
        endedAtEpochMs = 1L,
        text = text,
        captureOrigin = CaptureOrigin.USER_INITIATED.name,
        residency = Residency.ON_DEVICE_ONLY.name,
    )

    @Test
    fun `Library literal search escapes wildcards matches prompts and answers and bounds newest results`() = runTest {
        val provenance = AiProvenance("p", "m", 10, Residency.ON_DEVICE_ONLY)
        dao.insert(AssistantTurnEntity.of(null, 1, "100%_wow!", "first", provenance))
        dao.insert(AssistantTurnEntity.of(null, 2, "second", "100%_wow!", provenance))
        dao.insert(AssistantTurnEntity.of(null, 3, "100zzwow", "not literal", provenance))
        assertEquals(listOf(2L, 1L), dao.searchText("%100!%!_wow!!%", 10).first().map { it.createdAtEpochMs })
        assertEquals(listOf(2L), dao.searchText("%100!%!_wow!!%", 1).first().map { it.createdAtEpochMs })
        assertTrue(dao.searchText("%absent%", 10).first().isEmpty())
    }

    @Test
    fun countByResidency_answersHowMuchLeftTheDevice() = runTest {
        val onDevice = AiProvenance("p", "m", 10, Residency.ON_DEVICE_ONLY)
        val cloud = AiProvenance("cloud-p", "cloud-m", 400, Residency.CLOUD_ALLOWED)
        dao.insert(AssistantTurnEntity.of(null, 1_000L, "a", "1", onDevice))
        dao.insert(AssistantTurnEntity.of(null, 2_000L, "b", "2", cloud))
        dao.insert(AssistantTurnEntity.of(null, 3_000L, "c", "3", cloud))

        assertEquals(1, dao.countByResidency("ON_DEVICE_ONLY"))
        assertEquals(2, dao.countByResidency("CLOUD_ALLOWED"))
    }
}
