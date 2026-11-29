package com.cy01.companion.ask

import com.cy01.ai.*
import com.cy01.companion.assistant.*
import com.cy01.companion.cloud.CloudProvider
import com.cy01.companion.shell.*
import com.cy01.companion.voice.VoiceModeController
import com.cy01.data.db.*
import com.cy01.data.settings.ApiKeyStore
import com.cy01.link.*
import com.cy01.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AskControllerTest {
    @Test fun `newer owner edit wins while Ask preparation is suspended`() = runTest {
        val pending = CompletableDeferred<Long?>()
        val f = fixture(preparePrompt = { _, _ -> pending.await() })
        f.prepare("initial words")
        f.ask.ask(); runCurrent()
        assertTrue(f.ask.state.value.preparing)
        f.ask.editDraft("newer checked words")
        pending.complete(7); runCurrent()
        assertFalse(f.ask.state.value.preparing)
        assertEquals("newer checked words", f.ask.state.value.draft!!.checkedText)
        assertTrue(f.requests.isEmpty()); assertTrue(f.turns.inserted.isEmpty())
        f.ask.ask(); runCurrent()
        assertEquals("newer checked words", f.requests.single().messages.last().content)
    }

    @Test fun `new finalized phrase selection survives pending Ask preparation`() = runTest {
        val pending = CompletableDeferred<Long?>()
        val f = fixture(preparePrompt = { _, _ -> pending.await() })
        f.start(); f.emit("first phrase", true); f.emit("second phrase", true)
        f.ask.finish(); runCurrent()
        f.ask.ask(); runCurrent()
        val other = f.ask.state.value.finals.first { it.text == "first phrase" }
        f.ask.checkFinal(other.key)
        pending.complete(7); runCurrent()
        assertEquals(other.key, f.ask.state.value.draft!!.source!!.key)
        assertEquals("first phrase", f.ask.state.value.draft!!.checkedText)
        assertTrue(f.requests.isEmpty())
    }

    @Test fun `Stop cancels pending preparation without any upload or draft overwrite`() = runTest {
        val pending = CompletableDeferred<Long?>()
        val f = fixture(preparePrompt = { _, _ -> pending.await() })
        f.prepare("checked words"); f.ask.ask(); runCurrent()
        f.ask.cancelAndJoin(); pending.complete(7); runCurrent()
        assertFalse(f.ask.state.value.preparing)
        assertEquals("checked words", f.ask.state.value.draft!!.checkedText)
        assertTrue(f.requests.isEmpty()); assertTrue(f.turns.inserted.isEmpty())
    }

    @Test fun `start partials finals finish and opening a draft send nothing then Ask sends edited text once`() = runTest {
        val f = fixture()
        f.start()
        f.emit("a provisional question", false)
        assertEquals("a provisional question", f.ask.state.value.partial)
        assertEquals(0, f.requests.size)
        f.emit("what time is ot", true)
        assertEquals(0, f.requests.size)
        f.ask.finish()
        runCurrent()
        val draft = f.ask.state.value.draft!!
        assertEquals("what time is ot", draft.checkedText)
        assertEquals("Parakeet 110M", draft.recognizer)
        assertEquals(1L, draft.source!!.utteranceId)
        f.ask.checkFinal(draft.source.key)
        f.ask.editDraft("What time is it?")
        assertEquals(0, f.requests.size)
        f.ask.ask()
        f.ask.ask() // A second tap cannot re-send a consumed draft.
        runCurrent()
        assertEquals(1, f.requests.size)
        assertEquals("What time is it?", f.requests.single().messages.last().content)
        assertEquals("what time is ot", f.utterances.observeAll().first().single().text)
        assertEquals(1L, f.turns.inserted.single().utteranceId)
        assertEquals("What time is it?", f.turns.inserted.single().prompt)
        assertEquals(AnswerSave.Saved, f.ask.state.value.turns.single().answer!!.save)
        f.ask.replay(f.ask.state.value.turns.single())
        runCurrent()
        assertEquals(1, f.requests.size)
        assertEquals(1, f.turns.inserted.size)
        assertEquals(listOf("answer", "answer"), f.spoken)
    }

    @Test fun `Finish with only partial words offers a marked empty editable draft`() = runTest {
        val f = fixture()
        f.start()
        f.emit("never finalized", false)
        f.ask.finish()
        runCurrent()
        val draft = f.ask.state.value.draft!!
        assertTrue(draft.emptyCapture)
        assertEquals("", draft.checkedText)
        assertNull(draft.source)
        assertNull(f.ask.state.value.partial)
        assertEquals(0, f.requests.size)
        f.ask.editDraft("typed question")
        f.ask.ask()
        runCurrent()
        assertNull(f.turns.inserted.single().utteranceId)
    }

    @Test fun `identical finalized phrases keep their own saved identities`() = runTest {
        val f = fixture()
        f.start()
        f.emit("same words", true)
        f.emit("same words", true)
        f.ask.finish()
        runCurrent()
        assertEquals(2L, f.ask.state.value.draft!!.source!!.utteranceId)
        val first = f.ask.state.value.finals.last()
        f.ask.checkFinal(first.key)
        f.ask.ask()
        runCurrent()
        assertEquals(1L, f.turns.inserted.single().utteranceId)
    }

    @Test fun `consent withdrawn while drafting leaves checked words local and cloud off gives guidance`() = runTest {
        val f = fixture()
        f.prepare("private question")
        f.settings.disable()
        runCurrent()
        assertEquals("private question", f.ask.state.value.draft!!.checkedText)
        f.ask.ask()
        runCurrent()
        assertEquals(0, f.requests.size)
        assertTrue(f.ask.state.value.turns.single().status is AssistantState.Failed)
        assertNull(f.ask.state.value.turns.single().answer)
        assertTrue(f.turns.inserted.isEmpty())
    }

    @Test fun `withdrawing consent while requesting cancels provider and never speaks or saves`() = runTest {
        val f = fixture(providerReply = { awaitCancellation() })
        f.prepare("private question")
        f.ask.ask()
        runCurrent()
        f.settings.disable()
        runCurrent()
        assertTrue(f.providerCanceled)
        assertEquals(1, f.requests.size)
        assertTrue(f.spoken.isEmpty())
        assertTrue(f.turns.inserted.isEmpty())
        assertTrue(f.ask.state.value.turns.single().status is AssistantState.Failed)
    }

    @Test fun `provider switch in flight cancels old vendor without calling new vendor`() = runTest {
        val f = fixture(providerReply = { awaitCancellation() })
        f.prepare("question")
        f.ask.ask()
        runCurrent()
        f.settings.selectProvider(CloudProvider.OPENAI)
        runCurrent()
        assertTrue(f.providerCanceled)
        assertEquals(1, f.requests.size)
        assertFalse(f.settings.enabled.value)
        assertEquals("Anthropic", f.ask.state.value.turns.single().provider)
    }

    @Test fun `withdrawing consent while speaking preserves delivered answer and confirmed save`() = runTest {
        val f = fixture(speakerPlay = { awaitCancellation() })
        f.prepare("question")
        f.ask.ask()
        runCurrent()
        assertTrue(f.assistant.state.value is AssistantState.Speaking)
        f.settings.disable()
        runCurrent()
        assertFalse(f.assistant.busy.value)
        val turn = f.ask.state.value.turns.single()
        assertEquals("answer", turn.answer!!.reply)
        assertEquals(AnswerSave.Saved, turn.answer.save)
        assertTrue(turn.status is AssistantState.Failed)
        assertEquals(1, f.turns.inserted.size)
    }

    @Test fun `failed save leaves readable answer with NotSaved and no stored row`() = runTest {
        val f = fixture(saveFails = true)
        f.prepare("question")
        f.ask.ask()
        runCurrent()
        val answer = f.ask.state.value.turns.single().answer!!
        assertEquals("answer", answer.reply)
        assertEquals(AnswerSave.NotSaved, answer.save)
        assertNull(answer.turnId)
        assertEquals("test-provider", answer.provenance.providerId)
        assertEquals("test-model", answer.provenance.modelId)
        assertEquals(123L, answer.receivedAtEpochMs)
    }

    @Test fun `Stop during listening clears review intent joins cleanup and never asks`() = runTest {
        val f = fixture()
        val coordinator = AppOperationCoordinator(backgroundScope, listOf(
            StopOperation(f.voice.uiState.map { it.capturing }, f.voice::stopAndJoin),
            StopOperation(f.ask.busy, f.ask::cancelAndJoin),
            StopOperation(f.replay.busy, f.replay::cancelAndJoin),
            StopOperation(f.assistant.busy, f.assistant::cancelAndJoin),
        ))
        f.ask.startsAllowed = { coordinator.startsAllowed }
        f.start()
        f.emit("a final", true)
        coordinator.stop()
        f.ask.finish()
        runCurrent()
        assertFalse(f.ask.state.value.listening)
        assertNull(f.ask.state.value.draft)
        assertFalse(f.voice.uiState.value.capturing)
        assertFalse(coordinator.busy.value)
        assertEquals(0, f.requests.size)
    }

    private inner class Fixture(val scope: TestScope, val providerReply: suspend () -> String,
        speakerPlay: suspend () -> Unit, saveFails: Boolean, preparePrompt: suspend (Long?, String) -> Long?) {
        val chunks = Channel<TranscriptChunk>(Channel.UNLIMITED)
        val requests = mutableListOf<LlmRequest>()
        val spoken = mutableListOf<String>()
        var providerCanceled = false
        val utterances = FakeUtteranceDao()
        val turns = Turns(saveFails)
        val keys = object : ApiKeyStore {
            private val values = mutableMapOf<String, String>()
            override fun get(provider: String) = values[provider]
            override fun put(provider: String, key: String) { values[provider] = key }
            override fun remove(provider: String) { values.remove(provider) }
        }
        val settings = AssistantSettings(keys) { _: CloudProvider, _: String, _: String ->
            object : TextGenerator {
                override val capabilities = LlmCapabilities(false, false, 1024)
                override fun stream(request: LlmRequest): Flow<LlmDelta> = emptyFlow()
                override suspend fun complete(request: LlmRequest): LlmResponse {
                    requests += request
                    val answer = try { providerReply() } catch (cancelled: CancellationException) {
                        providerCanceled = true
                        throw cancelled
                    }
                    return LlmResponse(answer, AiProvenance("test-provider", "test-model", 4, Residency.CLOUD_ALLOWED))
                }
            }
        }
        val synthesizer = object : SpeechSynthesizer {
            override fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk> = flow { spoken += text }
        }
        val speaker = SerializedSpeaker(object : SpeakerSink {
            override suspend fun play(audio: Flow<PcmChunk>) { audio.collect {}; speakerPlay() }
        })
        val replay = LocalReplayController(scope.backgroundScope, synthesizer, speaker)
        val voice = VoiceModeController(object : MicrophoneSource {
            override val quality = MicQuality.FIXTURE
            override val requiresForegroundMicType = false
            override fun open(): Flow<PcmChunk> = flow {
                emit(PcmChunk(ShortArray(320), provenance = Provenance(CaptureOrigin.USER_INITIATED, 1L)))
                awaitCancellation()
            }
        }, object : SpeechRecognizer {
            override val capabilities = AsrCapabilities(setOf("en"), true, false, true)
            override fun transcribe(audio: Flow<PcmChunk>): Flow<TranscriptChunk> = channelFlow {
                launch { audio.collect {} }
                for (chunk in chunks) send(chunk)
            }
        }, utteranceDao = utterances, scope = scope.backgroundScope)
        val assistant = AssistantPipeline(settings, scope.backgroundScope, synthesizer, speaker,
            turnDaoProvider = { turns }, cloudAllowed = { settings.enabled.value },
            consentGranted = settings.enabled, clock = { 123L })
        val ask = AskController(voice, assistant, replay, scope.backgroundScope, voice::stopAndJoin, preparePrompt)
        init {
            settings.enable("fake-key", "test-model").getOrThrow()
            assistant.providerName = { settings.provider.value.displayName }
        }
        fun start() {
            ask.startListening("Parakeet 110M") { voice.setVoiceMode(true) }
            scope.runCurrent()
        }
        suspend fun emit(text: String, final: Boolean) {
            chunks.send(TranscriptChunk(text, final, 0, 1))
            scope.runCurrent()
        }
        suspend fun prepare(text: String) { start(); emit(text, true); ask.finish(); scope.runCurrent() }
    }
    private fun TestScope.fixture(providerReply: suspend () -> String = { "answer" },
        speakerPlay: suspend () -> Unit = {}, saveFails: Boolean = false,
        preparePrompt: suspend (Long?, String) -> Long? = { _, _ -> null }) = Fixture(this, providerReply, speakerPlay, saveFails, preparePrompt)

    private class Turns(private val fails: Boolean) : AssistantTurnDao() {
        override suspend fun insertRow(turn: AssistantTurnEntity): Long = error("Fake uses insert")
        override suspend fun correctionSource(id: Long): Long? = error("Fake has no corrections")
        override suspend fun getById(id: Long): AssistantTurnEntity? = inserted.getOrNull((id - 1).toInt())
        override suspend fun deleteLibraryItem(id: Long): Int = error("No Library mutation capability")
        val inserted = mutableListOf<AssistantTurnEntity>()
        override suspend fun insert(turn: AssistantTurnEntity): Long {
            if (fails) error("offline disk full")
            inserted += turn
            return inserted.size.toLong()
        }
        override fun observeAll(): Flow<List<AssistantTurnEntity>> = flowOf(inserted.toList())

        override fun searchText(pattern: String, limit: Int): Flow<List<AssistantTurnEntity>> =
            error("Ask controller must not search Library history")
        override fun observeForUtterance(utteranceId: Long): Flow<List<AssistantTurnEntity>> = flowOf(inserted.filter { it.utteranceId == utteranceId })
        override suspend fun countByResidency(residency: String): Int = inserted.count { it.residency == residency }
    }
}
