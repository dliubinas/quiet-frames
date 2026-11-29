package com.cy01.companion.assistant

import com.cy01.ai.AiProvenance
import com.cy01.ai.LlmCapabilities
import com.cy01.ai.LlmDelta
import com.cy01.ai.LlmRequest
import com.cy01.ai.LlmResponse
import com.cy01.ai.Role
import com.cy01.ai.SpeechSynthesizer
import com.cy01.ai.TextGenerator
import com.cy01.ai.VoiceSpec
import com.cy01.data.db.AssistantTurnDao
import com.cy01.data.db.AssistantTurnEntity
import com.cy01.link.SpeakerSink
import com.cy01.model.PcmChunk
import com.cy01.model.Residency
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantPipelineTest {

    // --- The boundaries this class exists to hold -------------------------------------------

    @Test
    fun `a disallowed cloud never reaches the provider`() = runTest {
        val f = fixture(allowed = false)
        f.pipeline.ask("what am I looking at")
        runCurrent()

        assertTrue("Provider must not be called when cloud is disallowed", f.generator.requests.isEmpty())
        val failed = f.pipeline.state.value as AssistantState.Failed
        assertTrue(failed.reason.contains("settings"))
    }

    @Test
    fun `only the transcript text is sent, and history accumulates as text`() = runTest {
        val f = fixture()
        f.pipeline.ask("first question")
        runCurrent()
        f.pipeline.ask("second question")
        runCurrent()

        val second = f.generator.requests.last()
        // System prompt, then the first turn's two messages, then the new question.
        assertEquals(
            listOf(Role.SYSTEM, Role.USER, Role.ASSISTANT, Role.USER),
            second.messages.map { it.role },
        )
        assertEquals("first question", second.messages[1].content)
        assertEquals("reply to first question", second.messages[2].content)
        assertEquals("second question", second.messages[3].content)
    }

    @Test
    fun `history is capped in turns, keeping the most recent`() = runTest {
        val f = fixture(historyTurns = 2)
        repeat(4) { i ->
            f.pipeline.ask("q$i")
            runCurrent()
        }
        val last = f.generator.requests.last()
        val carried = last.messages.filter { it.role == Role.USER }.map { it.content }
        // The cap is applied after each turn is remembered, so the request for q3 carries the
        // two most recent *previous* turns (q1, q2) plus the live question. q0 has aged out.
        assertEquals(listOf("q1", "q2"), carried.dropLast(1))
        assertEquals("q3", carried.last())
        assertTrue("q0 must have aged out of context", carried.none { it == "q0" })
    }

    // --- Normal operation --------------------------------------------------------------------

    @Test
    fun `a reply is spoken and persisted with its provenance`() = runTest {
        val f = fixture()
        f.pipeline.ask("what time is the train", utteranceId = 77L)
        runCurrent()

        assertEquals(
            AssistantState.Completed("what time is the train", "reply to what time is the train"),
            f.pipeline.state.value,
        )
        assertEquals(listOf("reply to what time is the train"), f.synthesizer.spoken)
        assertEquals(1, f.speaker.played)

        val turn = f.dao.inserted.single()
        assertEquals(77L, turn.utteranceId)
        assertEquals("what time is the train", turn.prompt)
        assertEquals("reply to what time is the train", turn.responseText)
        assertEquals("fake-provider", turn.providerId)
        assertEquals(Residency.CLOUD_ALLOWED.name, turn.residency)
        assertEquals(1_000L, turn.createdAtEpochMs)
    }

    @Test
    fun `a blank prompt never reaches the provider`() = runTest {
        val f = fixture()
        f.pipeline.ask("   ")
        runCurrent()

        assertTrue(f.generator.requests.isEmpty())
        val failed = f.pipeline.state.value as AssistantState.Failed
        assertNull(failed.prompt)
    }

    @Test
    fun `prompts are trimmed before they are sent or stored`() = runTest {
        val f = fixture()
        f.pipeline.ask("  padded question  ")
        runCurrent()

        assertEquals("padded question", f.generator.requests.single().messages.last().content)
        assertEquals("padded question", f.dao.inserted.single().prompt)
    }

    // --- Failure handling --------------------------------------------------------------------

    @Test
    fun `a provider failure surfaces and stores nothing`() = runTest {
        val f = fixture(generator = FakeTextGenerator { error("upstream exploded") })
        f.pipeline.ask("anything")
        runCurrent()

        val failed = f.pipeline.state.value as AssistantState.Failed
        assertEquals("upstream exploded", failed.reason)
        assertTrue(f.dao.inserted.isEmpty())
        assertTrue(f.synthesizer.spoken.isEmpty())
    }

    @Test
    fun `an empty reply is treated as a failure`() = runTest {
        val f = fixture(generator = FakeTextGenerator { "   " })
        f.pipeline.ask("anything")
        runCurrent()

        assertTrue(f.pipeline.state.value is AssistantState.Failed)
        assertTrue(f.dao.inserted.isEmpty())
    }

    @Test
    fun `a stalled provider times out rather than hanging`() = runTest {
        val f = fixture(generator = FakeTextGenerator { awaitCancellation() })
        f.pipeline.ask("anything")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Thinking)

        advanceTimeBy(AssistantPipeline.REPLY_TIMEOUT_MS + 1)
        runCurrent()
        val failed = f.pipeline.state.value as AssistantState.Failed
        assertTrue(failed.reason.contains("timed out"))
    }

    /**
     * The provider timeout ends when the reply arrives. Speaking a long reply
     * is not a fault, and a reply that is already persisted and already audible must never be
     * retracted as a timeout.
     *
     * Playback lasts just past the 60s provider deadline, but stays within its own 120s bound.
     * The 90s persistence bound has already completed before playback begins.
     */
    @Test
    fun `slow playback does not retract a reply that is already delivered`() = runTest {
        val slowSpeaker = FakeSpeaker(playDelayMs = AssistantPipeline.REPLY_TIMEOUT_MS + 1)
        val f = fixture(speaker = slowSpeaker)

        f.pipeline.ask("a question with a long answer")
        advanceTimeBy(AssistantPipeline.PLAYBACK_TIMEOUT_MS - 1)
        runCurrent()

        assertTrue(
            "Slow playback must not surface as a provider timeout, got ${f.pipeline.state.value}",
            f.pipeline.state.value is AssistantState.Completed,
        )
        assertEquals(1, slowSpeaker.played)
        assertEquals(1, f.dao.inserted.size)
    }

    /** The provider's own deadline still applies, and still names the provider. */
    @Test
    fun `a slow provider still times out and says so`() = runTest {
        val f = fixture(generator = FakeTextGenerator { awaitCancellation() })
        f.pipeline.ask("anything")
        advanceTimeBy(AssistantPipeline.REPLY_TIMEOUT_MS + 1)
        runCurrent()

        val failed = f.pipeline.state.value as AssistantState.Failed
        assertTrue("Expected the message to name the provider, got: ${failed.reason}",
            failed.reason.contains("provider"))
        assertTrue(f.dao.inserted.isEmpty())
    }

    /**
     * The reply is already on screen by the time persistence runs, so losing the log must not
     * retract it. This pins that choice rather than leaving it to read as an oversight.
     */
    @Test
    fun `a database failure does not retract a delivered reply`() = runTest {
        val f = fixture(dao = FakeAssistantTurnDao(failing = true))
        f.pipeline.ask("anything")
        runCurrent()

        assertTrue(f.pipeline.state.value is AssistantState.Completed)
        assertTrue(f.dao.inserted.isEmpty())
        assertEquals(AnswerSave.NotSaved, f.pipeline.answer.value!!.save)
        assertEquals("reply to anything", f.pipeline.answer.value!!.reply)
    }

    @Test
    fun `no dao at all still completes`() = runTest {
        val f = fixture(dao = null)
        f.pipeline.ask("anything")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Completed)
        assertEquals(AnswerSave.NotSaved, f.pipeline.answer.value!!.save)
    }

    @Test
    fun `a stalled database does not leave the cloud state thinking`() = runTest {
        val f = fixture(dao = FakeAssistantTurnDao(stall = true), speak = false)
        f.pipeline.ask("anything")
        runCurrent()

        assertTrue("The provider reply has returned, so the cloud banner must be down", f.pipeline.state.value is AssistantState.Completed)
        assertEquals(AnswerSave.Saving, f.pipeline.answer.value!!.save)
        advanceTimeBy(AssistantPipeline.PERSISTENCE_TIMEOUT_MS + 1)
        runCurrent()
        assertTrue("Persistence timeout must leave the delivered reply intact", f.pipeline.state.value is AssistantState.Completed)
        assertTrue("The stalled DAO must be cancelled at its own deadline", f.dao.cancelled)
        assertEquals(listOf("Assistant turn persistence timed out"), f.localTimeouts)
        assertEquals(AnswerSave.NotSaved, f.pipeline.answer.value!!.save)
    }

    @Test
    fun `a stalled speaker is bounded without claiming a provider timeout`() = runTest {
        val f = fixture(speaker = FakeSpeaker(stall = true))
        f.pipeline.ask("anything")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Speaking)

        advanceTimeBy(AssistantPipeline.PLAYBACK_TIMEOUT_MS + 1)
        runCurrent()
        assertTrue("Playback timeout must leave the provider reply intact", f.pipeline.state.value is AssistantState.Completed)
        assertTrue("The stalled speaker must be cancelled at its own deadline", f.speaker.cancelled)
        assertEquals(listOf("Assistant reply playback timed out"), f.localTimeouts)
    }

    // --- Supersede and cancel -----------------------------------------------------------------

    @Test
    fun `a second ask supersedes the first rather than queueing`() = runTest {
        val slow = FakeTextGenerator { prompt ->
            if (prompt == "slow") awaitCancellation() else "reply to $prompt"
        }
        val f = fixture(generator = slow)
        f.pipeline.ask("slow")
        runCurrent()
        f.pipeline.ask("quick")
        runCurrent()

        assertEquals(
            AssistantState.Completed("quick", "reply to quick"),
            f.pipeline.state.value,
        )
        assertEquals(listOf("quick"), f.dao.inserted.map { it.prompt })
    }

    @Test
    fun `cancel stops an in-flight ask and keeps its prompt`() = runTest {
        val f = fixture(generator = FakeTextGenerator { awaitCancellation() })
        f.pipeline.ask("pending question")
        runCurrent()
        f.pipeline.cancel()
        runCurrent()

        val failed = f.pipeline.state.value as AssistantState.Failed
        assertEquals("pending question", failed.prompt)
        assertTrue(f.dao.inserted.isEmpty())
    }

    @Test
    fun `disconnect cancels the provider and explains the interruption`() = runTest {
        val slow = FakeTextGenerator { awaitCancellation() }
        val f = fixture(generator = slow)
        f.pipeline.ask("question during connection")
        runCurrent()

        f.pipeline.cancel("Glasses disconnected")
        runCurrent()

        assertTrue("The provider request must be cancelled", slow.cancelled)
        assertTrue((f.pipeline.state.value as AssistantState.Failed).reason.contains("disconnected"))
        assertTrue(f.dao.inserted.isEmpty())
        assertEquals(0, f.speaker.played)
    }

    @Test
    fun `disconnect stops speech already in progress`() = runTest {
        val speaker = FakeSpeaker(stall = true)
        val f = fixture(speaker = speaker)
        f.pipeline.ask("spoken answer")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Speaking)

        f.pipeline.cancel("Glasses disconnected")
        runCurrent()

        assertTrue("Playback must be cancelled", speaker.cancelled)
        assertTrue((f.pipeline.state.value as AssistantState.Failed).reason.contains("disconnected"))
    }

    // --- Persistence when a turn is cut short ---

    /**
     * The rule: a reply is stored once it has been received, even if speaking it is then
     * cancelled. A turn cancelled during Thinking is never stored; `cancel stops an in-flight ask
     * and keeps its prompt` and `disconnect cancels the provider and explains the interruption`
     * pin that half.
     *
     * Stop and disconnect both reach [AssistantPipeline.cancel], so each is driven separately
     * with its own reason, the way the Voice screen and the connection watcher call it.
     */
    @Test
    fun `a reply cancelled while speaking stays stored exactly once`() = runTest {
        for (reason in listOf("Assistant cancelled", "Glasses disconnected")) {
            val speaker = FakeSpeaker(stall = true)
            val f = fixture(speaker = speaker)
            f.pipeline.ask("spoken answer")
            runCurrent()
            assertEquals(
                AssistantState.Speaking("spoken answer", "reply to spoken answer"),
                f.pipeline.state.value,
            )

            f.pipeline.cancel(reason)
            runCurrent()

            assertTrue("$reason: playback must be cancelled", speaker.cancelled)
            val stored = f.dao.inserted
            assertEquals("$reason: the received reply must be stored exactly once", 1, stored.size)
            assertEquals("spoken answer", stored.single().prompt)
            assertEquals("reply to spoken answer", stored.single().responseText)
        }
    }

    /**
     * Withdrawing consent during Speaking cancels playback, but the reply was stored on receipt,
     * so it stays in the log, as `onConsentWithdrawn`'s KDoc says.
     */
    @Test
    fun `withdrawing consent while speaking keeps the stored reply`() = runTest {
        val consent = MutableStateFlow(true)
        val speaker = FakeSpeaker(stall = true)
        val f = fixture(consent = consent, speaker = speaker)
        f.pipeline.ask("spoken answer")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Speaking)

        consent.value = false
        runCurrent()

        assertTrue("Playback must be cancelled", speaker.cancelled)
        assertEquals("reply to spoken answer", f.dao.inserted.single().responseText)
    }

    /**
     * A cancel after Speaking is shown but before the insert returns cancels
     * the insert, leaving no stored turn.
     */
    @Test
    fun `a cancel before the insert returns stores nothing`() = runTest {
        val f = fixture(dao = FakeAssistantTurnDao(stall = true))
        f.pipeline.ask("spoken answer")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Speaking)

        f.pipeline.cancel()
        runCurrent()

        assertTrue("The pending insert must be cancelled", f.dao.cancelled)
        assertTrue(f.dao.inserted.isEmpty())
        assertEquals(0, f.speaker.played)
        assertEquals(AnswerSave.NotSaved, f.pipeline.answer.value!!.save)
        assertEquals("reply to spoken answer", f.pipeline.answer.value!!.reply)
    }

    // --- Consent withdrawal ---

    /**
     * Withdrawing consent must scrub the transcripts held as context. Otherwise turning the
     * assistant off and on again would silently re-upload everything said before it was turned off,
     * as context attached to the next question.
     */
    @Test
    fun `withdrawing consent scrubs the conversation context`() = runTest {
        val consent = MutableStateFlow(true)
        val f = fixture(consent = consent)

        f.pipeline.ask("something private")
        runCurrent()
        assertEquals(1, f.generator.requests.size)

        consent.value = false
        runCurrent()
        consent.value = true
        runCurrent()

        f.pipeline.ask("a later, unrelated question")
        runCurrent()

        val last = f.generator.requests.last()
        assertEquals(
            "Only the system prompt and the new question may survive a withdrawal",
            listOf(Role.SYSTEM, Role.USER),
            last.messages.map { it.role },
        )
        assertTrue(
            "The earlier transcript must not be re-sent as context",
            last.messages.none { it.content.contains("something private") },
        )
    }

    /**
     * Proves the in-flight work is actually *cancelled*, not merely relabelled. The provider here
     * returns after a delay rather than hanging forever, so if the job survived withdrawal it would
     * go on to persist and speak a reply. An earlier version of this test used a provider that
     * never returned, which meant it passed whether or not the job was cancelled — it asserted the
     * state label and nothing else.
     */
    @Test
    fun `withdrawing consent cancels an in-flight ask`() = runTest {
        val consent = MutableStateFlow(true)
        val slow = FakeTextGenerator { awaitCancellation() }
        val f = fixture(consent = consent, generator = slow)

        f.pipeline.ask("a question asked under consent")
        runCurrent()
        assertTrue(f.pipeline.state.value is AssistantState.Thinking)

        consent.value = false
        runCurrent()

        val failed = f.pipeline.state.value as AssistantState.Failed
        assertTrue(
            "Expected the state to say the assistant was turned off, got: ${failed.reason}",
            failed.reason.contains("turned off"),
        )

        assertTrue("Withdrawal must cancel the provider call, not merely supersede its result", slow.cancelled)
        assertTrue("Nothing may be stored for a cancelled turn", f.dao.inserted.isEmpty())
        assertEquals("Nothing may be spoken for a cancelled turn", 0, f.speaker.played)
    }

    @Test
    fun `withdrawal advances generation independently of job cancellation`() = runTest {
        val consent = MutableStateFlow(true)
        val f = fixture(consent = consent, generator = FakeTextGenerator { awaitCancellation() })

        f.pipeline.ask("private question")
        runCurrent()
        val before = f.pipeline.generationForTest()
        consent.value = false
        runCurrent()

        assertEquals("Withdrawal must invalidate a result even if cancellation is ignored", before + 1, f.pipeline.generationForTest())
        assertTrue(f.pipeline.state.value is AssistantState.Failed)
        assertTrue(f.dao.inserted.isEmpty())
    }

    private fun AssistantPipeline.generationForTest(): Long =
        javaClass.getDeclaredField("generation").apply { isAccessible = true }.getLong(this)

    /**
     * The persisted log is the owner's own record of what was sent. Closing the gate is not the
     * same decision as deleting history, so withdrawal must not quietly do both.
     */
    @Test
    fun `withdrawing consent does not delete the persisted log`() = runTest {
        val consent = MutableStateFlow(true)
        val f = fixture(consent = consent)

        f.pipeline.ask("a question")
        runCurrent()
        assertEquals(1, f.dao.inserted.size)

        consent.value = false
        runCurrent()

        assertEquals("The stored turn is a record, not context", 1, f.dao.inserted.size)
    }

    /** An idle pipeline must not be pushed into a failure state by an ordinary toggle-off. */
    @Test
    fun `withdrawing consent while idle leaves the state alone`() = runTest {
        val consent = MutableStateFlow(true)
        val f = fixture(consent = consent)

        consent.value = false
        runCurrent()

        assertEquals(AssistantState.Idle, f.pipeline.state.value)
    }

    @Test
    fun `clearHistory drops context without touching the stored log`() = runTest {
        val f = fixture()
        f.pipeline.ask("remembered")
        runCurrent()
        f.pipeline.clearHistory()
        f.pipeline.ask("fresh")
        runCurrent()

        val last = f.generator.requests.last()
        assertEquals(listOf(Role.SYSTEM, Role.USER), last.messages.map { it.role })
        assertEquals(2, f.dao.inserted.size)
    }

    @Test
    fun `without a synthesizer the reply still completes silently`() = runTest {
        val f = fixture(speak = false)
        f.pipeline.ask("anything")
        runCurrent()

        assertTrue(f.pipeline.state.value is AssistantState.Completed)
        assertEquals(0, f.speaker.played)
    }

    // --- Fixture ------------------------------------------------------------------------------

    private class Fixture(
        val pipeline: AssistantPipeline,
        val generator: FakeTextGenerator,
        val synthesizer: FakeSynthesizer,
        val speaker: FakeSpeaker,
        val dao: FakeAssistantTurnDao,
        val localTimeouts: MutableList<String>,
    )

    private fun TestScope.fixture(
        allowed: Boolean = true,
        speak: Boolean = true,
        historyTurns: Int = AssistantPipeline.DEFAULT_HISTORY_TURNS,
        generator: FakeTextGenerator = FakeTextGenerator { "reply to $it" },
        dao: FakeAssistantTurnDao? = FakeAssistantTurnDao(),
        speaker: FakeSpeaker = FakeSpeaker(),
        consent: MutableStateFlow<Boolean>? = null,
    ): Fixture {
        val synthesizer = FakeSynthesizer()
        val localTimeouts = mutableListOf<String>()
        return Fixture(
            pipeline = AssistantPipeline(
                textGenerator = generator,
                // backgroundScope, not `this`: the consent collector is an infinite StateFlow
                // subscription that lives as long as the pipeline. In production that is the
                // application scope and correct; in a test it would keep runTest waiting forever.
                // backgroundScope shares the test scheduler, so runCurrent/advanceTimeBy still
                // drive it, and it is cancelled when the test body ends.
                scope = backgroundScope,
                speechSynthesizer = if (speak) synthesizer else null,
                speakerSink = if (speak) speaker else null,
                turnDaoProvider = { dao },
                historyTurns = historyTurns,
                clock = { 1_000L },
                cloudAllowed = { consent?.value ?: allowed },
                consentGranted = consent,
                reportLocalTimeout = localTimeouts::add,
            ),
            generator = generator,
            synthesizer = synthesizer,
            speaker = speaker,
            dao = dao ?: FakeAssistantTurnDao(),
            localTimeouts = localTimeouts,
        )
    }

    private class FakeTextGenerator(
        private val reply: suspend (String) -> String,
    ) : TextGenerator {
        val requests = mutableListOf<LlmRequest>()
        var cancelled = false

        override suspend fun complete(request: LlmRequest): LlmResponse {
            requests += request
            val prompt = request.messages.last().content
            val text = try { reply(prompt) }
            catch (failure: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw failure
            } finally {
                if (!kotlin.coroutines.coroutineContext.isActive) cancelled = true
            }
            return LlmResponse(
                text = text,
                provenance = AiProvenance(
                    providerId = "fake-provider",
                    modelId = "fake-model",
                    latencyMs = 12,
                    residency = Residency.CLOUD_ALLOWED,
                ),
            )
        }

        override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()

        override val capabilities = LlmCapabilities(
            streaming = false,
            onDevice = false,
            maxContextTokens = 1024,
        )
    }

    private class FakeSynthesizer : SpeechSynthesizer {
        val spoken = mutableListOf<String>()
        override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> {
            spoken += text
            return emptyFlow()
        }
    }

    private class FakeSpeaker(private val playDelayMs: Long = 0, private val stall: Boolean = false) : SpeakerSink {
        var played = 0
        var cancelled = false
        override suspend fun play(audio: Flow<PcmChunk>) {
            try {
                if (stall) awaitCancellation()
            } catch (failure: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw failure
            }
            if (playDelayMs > 0) delay(playDelayMs)
            played++
        }
    }

    private class FakeAssistantTurnDao(
        private val failing: Boolean = false,
        private val stall: Boolean = false,
    ) : AssistantTurnDao() {
        override suspend fun insertRow(turn: AssistantTurnEntity): Long = error("Fake uses insert")
        override suspend fun correctionSource(id: Long): Long? = error("Fake has no corrections")
        override suspend fun getById(id: Long): AssistantTurnEntity? = inserted.getOrNull((id - 1).toInt())
        override suspend fun deleteLibraryItem(id: Long): Int = error("No Library mutation capability")
        val inserted = mutableListOf<AssistantTurnEntity>()
        var cancelled = false

        override suspend fun insert(turn: AssistantTurnEntity): Long {
            try {
                if (stall) awaitCancellation()
            } catch (failure: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw failure
            }
            if (failing) error("database unavailable")
            inserted += turn
            return inserted.size.toLong()
        }

        override fun observeAll(): Flow<List<AssistantTurnEntity>> = flowOf(inserted.toList())

        override fun searchText(pattern: String, limit: Int): Flow<List<AssistantTurnEntity>> =
            error("Assistant pipeline must not search Library history")

        override fun observeForUtterance(utteranceId: Long): Flow<List<AssistantTurnEntity>> =
            flowOf(inserted.filter { it.utteranceId == utteranceId })

        override suspend fun countByResidency(residency: String): Int =
            inserted.count { it.residency == residency }
    }
}
