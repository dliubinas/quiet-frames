package com.cy01.companion

import android.app.Application
import android.os.Build
import android.net.Uri
import com.cy01.ai.tts.AndroidTtsEngine
import com.cy01.ai.tts.EngineSpeechSynthesizer
import com.cy01.ai.openaicompat.defaultOpenAiCompatHttpClient
import com.cy01.companion.cloud.cloudImageUnderstanding
import com.cy01.companion.cloud.cloudTextGenerator
import com.cy01.audio.AndroidPcmSpeakerSink
import com.cy01.companion.assistant.AssistantPipeline
import com.cy01.companion.assistant.AssistantSettings
import com.cy01.companion.assistant.AssistantState
import com.cy01.companion.vision.VisionNarrationPipeline
import com.cy01.companion.vision.VisionSettings
import com.cy01.companion.connection.GlassesConnectionController
import com.cy01.audio.AndroidMicrophoneSources
import com.cy01.ai.ondevice.VoskSpeechRecognizer
import com.cy01.ai.ondevice.SherpaSpeechRecognizer
import com.cy01.companion.voice.SelectableSpeechRecognizer
import com.cy01.companion.voice.VoiceEngine
import com.cy01.companion.voice.resolveDefaultVoiceEngine
import com.cy01.companion.voice.VoiceModelInstaller
import com.cy01.companion.trace.LiveSessionNotes
import com.cy01.companion.trace.SessionNotes
import com.cy01.companion.voice.VoiceModeController
import com.cy01.data.db.Cy01Database
import com.cy01.data.db.Cy01DatabaseFactory
import com.cy01.data.db.AssistantTurnEntity
import com.cy01.data.db.DatabasePassphraseStore
import com.cy01.data.settings.EncryptedApiKeyStore
import com.cy01.fixtures.DeviceInfo
import com.cy01.fixtures.PhoneInfo
import com.cy01.fixtures.Provenance
import com.cy01.fixtures.RecordingGattLink
import com.cy01.link.DefaultGestureRouter
import com.cy01.link.HttpMediaSyncService
import com.cy01.link.MediaSyncCoordinator
import com.cy01.link.TransferSession
import com.cy01.link.media.AndroidTransferNetwork
import com.cy01.companion.media.DeletionTestController
import com.cy01.companion.media.OnePhotoImportController
import com.cy01.companion.media.PreferencesDeletionResultStore
import com.cy01.link.transfer.OnePhotoImport
import com.cy01.link.transfer.DeletionTriggerProbe
import com.cy01.link.media.WifiTransferModeFlow
import com.cy01.link.media.P2pGroupDiagnostic
import com.cy01.link.gesture.AndroidMediaSessionGestureBridge
import com.cy01.link.Cy01Session
import com.cy01.link.companion.AndroidGlassesConnector
import com.cy01.link.service.Cy01LinkService
import com.cy01.link.service.LinkServiceOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import com.cy01.link.Cy01ConnectionState
import com.cy01.model.CaptureOrigin
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Owns everything that must outlive one activity instance: the session, the
 * voice pipeline, the persistent encrypted database, and the session trace.
 *
 * Process-scoped capture state keeps the shell's indicator visible across tab
 * switches. The process also retains its trace file across activity recreation
 * so notes stay with their session.
 *
 * The BLE session is real and starts only after owner selection and foreground
 * service acknowledgement.
 */
class Cy01Application : Application(), LinkServiceOwner {

    var database: Cy01Database? = null
        private set
    private var storageFailure: String? = "Opening encrypted transcript history…"
    // Local-only Library operations share one coordinator for asset writes.
    val libraryAssets by lazy { com.cy01.companion.library.LibraryAssetStore(filesDir) }
    val importedOriginals by lazy {
        com.cy01.companion.library.ImportedOriginalStore(filesDir, libraryAssets.coordinator, importActivity = {
            com.cy01.companion.library.OriginalImportActivity(
                sync = if (::mediaCoordinator.isInitialized) mediaCoordinator.syncState.value else com.cy01.link.MediaSyncState.Connecting,
                onePhoto = if (::onePhotoImport.isInitialized) onePhotoImport.state.value else com.cy01.companion.media.OnePhotoImportState.Running,
                busy = ::onePhotoImport.isInitialized && onePhotoImport.busy.value,
                checking = ::onePhotoImport.isInitialized && onePhotoImport.decision.value.checking,
                permissionPending = ::onePhotoImport.isInitialized && onePhotoImport.permissionPending.value,
                savedPhoto = if (::onePhotoImport.isInitialized) onePhotoImport.savedPhoto?.file else null,
            )
        })
    }
    val libraryCleanup by lazy { com.cy01.companion.library.LocalFileDeletionReconciler(
        { database }, libraryAssets, originals = importedOriginals,
        onOriginalCleanup = { mediaCoordinator.refreshLocalItems() }) }
    val libraryMutations by lazy { com.cy01.companion.library.LibraryMutationRepository({ database }, libraryAssets, libraryCleanup) }
    val originalDeletions by lazy {
        com.cy01.companion.library.OriginalDeletionRepository({ database }, importedOriginals, libraryCleanup,
            importChanges = kotlinx.coroutines.flow.merge(mediaCoordinator.syncState.map { }, onePhotoImport.state.map { },
                onePhotoImport.busy.map { }, onePhotoImport.decision.map { }, onePhotoImport.permissionPending.map { }),
            refreshLocalItems = mediaCoordinator::refreshLocalItems)
    }
    val libraryRepository by lazy {
        com.cy01.companion.library.LibraryRepository(
            sources = kotlinx.coroutines.flow.flow {
                while (database == null && storageFailure?.startsWith("Opening") == true) kotlinx.coroutines.delay(100)
                emit(database?.let(com.cy01.companion.library.LibrarySources::from))
            }.flowOn(Dispatchers.Main),
            localItems = mediaCoordinator.localItems,
            root = File(filesDir, "imported_media"),
            mutations = libraryMutations,
            originalDeletions = originalDeletions,
        )
    }
    private lateinit var voskRecognizer: VoskSpeechRecognizer
    private lateinit var sherpaRecognizer: SherpaSpeechRecognizer
    private lateinit var recognizer: SelectableSpeechRecognizer
    private val modelDirectory get() = File(filesDir, "vosk-model")
    private val sherpaModelDirectory get() = File(filesDir, "parakeet-model")
    private val modelReady = mutableMapOf<VoiceEngine, Boolean>()
    private val modelFailures = mutableMapOf<VoiceEngine, String>()
    private var modelsChecked = false
    val activeVoiceEngine get() = recognizer.activeEngine
    private val voiceRequestState = MutableStateFlow(false)
    private var voiceRequested = false
        set(value) { field = value; voiceRequestState.value = value }
    lateinit var operationCoordinator: com.cy01.companion.shell.AppOperationCoordinator
        private set
    lateinit var askController: com.cy01.companion.ask.AskController
        private set
    lateinit var observedP2pCheck: com.cy01.companion.shell.ObservedP2pCheck
        private set
    lateinit var glassesViewModel: com.cy01.companion.glasses.GlassesViewModel
        private set
    lateinit var localAudioTests: com.cy01.companion.glasses.LocalAudioTests
        private set
    private var persistVoiceTranscripts = true
    private var voiceStarted = false
    private var importingModel = false
    private val _voiceSetupStatus = MutableStateFlow("Opening encrypted transcript history…")
    val voiceSetupStatus = _voiceSetupStatus.asStateFlow()
    private val _assistantTurns = MutableStateFlow<List<AssistantTurnEntity>>(emptyList())
    val assistantTurns = _assistantTurns.asStateFlow()

    lateinit var session: Cy01Session
        private set

    lateinit var connection: GlassesConnectionController
        private set
    private lateinit var connector: AndroidGlassesConnector

    lateinit var voiceMode: VoiceModeController
        private set

    lateinit var notes: SessionNotes
        private set

    lateinit var gestureRouter: DefaultGestureRouter
        private set

    private lateinit var gestureBridge: AndroidMediaSessionGestureBridge

    lateinit var visionPipeline: VisionNarrationPipeline
        private set
    lateinit var visionSettings: VisionSettings
        private set

    lateinit var assistantPipeline: AssistantPipeline
        private set

    lateinit var assistantSettings: AssistantSettings
        private set
    private lateinit var ttsEngine: AndroidTtsEngine

    lateinit var mediaCoordinator: MediaSyncCoordinator
        private set
    private lateinit var transferNetwork: AndroidTransferNetwork

    /**
     * Phone-only Wi-Fi Direct check. The diagnostic creates and removes its own
     * group. [AndroidTransferNetwork] uses the group formed for the transfer.
     */
    lateinit var p2pDiagnostic: P2pGroupDiagnostic
        private set

    /** Album safety test, started only by the user from the Lab media screen. */
    lateinit var deletionTest: DeletionTestController
        private set
    lateinit var onePhotoImport: OnePhotoImportController
        private set

    private val applicationScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    internal fun hardwareTraceInfo(sessionId: String) = RecordingGattLink.Info(
        sessionId = sessionId,
        startedAt = Instant.now().toString(),
        device = DeviceInfo(name = "owner-selected CY01", fw = "unknown"),
        phone = PhoneInfo(model = Build.MODEL, sdk = Build.VERSION.SDK_INT),
        app = installedVersionName(),
        provenance = Provenance.HARDWARE,
    )

    @Suppress("DEPRECATION") // This overload also works below API 33.
    private fun installedVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    override fun onCreate() {
        super.onCreate()

        applicationScope.launch {
            try {
                database = withContext(Dispatchers.IO) {
                    val passphrase = DatabasePassphraseStore(this@Cy01Application).getOrCreate()
                    try { Cy01DatabaseFactory.openVerified(this@Cy01Application, passphrase) }
                    finally { passphrase.fill(0) }
                }
                storageFailure = null
                applicationScope.launch { try { libraryCleanup.reconcile(); mediaCoordinator.refreshLocalItems(); libraryRepository.refresh() }
                    catch (failure: Exception) { if (failure is CancellationException) throw failure } }
                applicationScope.launch {
                    database!!.assistantTurnDao().observeAll().collect { _assistantTurns.value = it }
                }
            } catch (failure: CancellationException) { throw failure
            } catch (_: Exception) {
                storageFailure = "Encrypted history could not be opened. Recording is disabled; existing data has not been replaced."
            } catch (_: LinkageError) {
                storageFailure = "Encrypted storage native library is unavailable. Recording is disabled."
            }
            _voiceSetupStatus.value = voiceStartupFailure() ?: "On-device transcription ready"
        }

        val liveNotes = LiveSessionNotes()
        notes = liveNotes
        connector = AndroidGlassesConnector(this)
        connection = GlassesConnectionController(
            scope = applicationScope,
            connect = { address, autoConnect ->
                connector.connect(address, autoConnect).mapCatching { link ->
                    val id = UUID.randomUUID().toString()
                    liveNotes.record(link, File(filesDir, "traces/hardware-$id.ndjson"), hardwareTraceInfo(id))
                }
            },
            startService = { bleCapturing ->
                startForegroundService(Cy01LinkService.intent(this,
                    capturing = voiceRequested || (::voiceMode.isInitialized && voiceMode.uiState.value.capturing),
                    bleCapturing = bleCapturing))
            },
            stopService = {
                applicationScope.launch {
                    voiceRequested = false
                    voiceStarted = false
                    if (::voiceMode.isInitialized) voiceMode.stopAndJoin()
                    stopService(Cy01LinkService.intent(this@Cy01Application, capturing = false))
                }
            },
            onDisconnect = {
                if (::assistantPipeline.isInitialized && (assistantPipeline.state.value is AssistantState.Thinking ||
                    assistantPipeline.state.value is AssistantState.Speaking)) {
                    assistantPipeline.cancel("Glasses disconnected")
                }
            },
            beforeDisconnect = {
                if (::onePhotoImport.isInitialized) onePhotoImport.cancelAndJoin()
                if (::voiceMode.isInitialized) voiceMode.stopAndJoin()
            },
        )
        session = connection.session

        // Audio readiness observes the route without changing it.
        val readiness = com.cy01.audio.ObservedAudioRouteReadiness({ connection.deviceContext.value })
        val microphone = com.cy01.companion.voice.DiagnosticMicrophone.wrap(
            noBackupFilesDir,
            AndroidMicrophoneSources.sco(this, CaptureOrigin.USER_INITIATED, { connection.selectedAddress }, readiness),
        )
        voskRecognizer = VoskSpeechRecognizer(modelDirectory, languages = setOf("en"))
        sherpaRecognizer = SherpaSpeechRecognizer(sherpaModelDirectory)
        val storedEngine = getSharedPreferences("voice-engine", MODE_PRIVATE)
            .getString("active", null)
        recognizer = SelectableSpeechRecognizer(voskRecognizer, sherpaRecognizer,
            resolveDefaultVoiceEngine(storedEngine))
        voiceMode = VoiceModeController(
            microphone = microphone,
            recognizer = recognizer,
            utteranceDaoProvider = { database?.utteranceDao() },
            startupFailure = ::voiceStartupFailure,
            captureTrace = liveNotes::recordCapture,
        )
        checkSelectedVoiceModel(recognizer.activeEngine.value)
        applicationScope.launch {
            voiceMode.uiState.collect { state ->
                if (voiceStarted && !state.capturing) {
                    voiceStarted = false
                    voiceRequested = false
                    updateVoiceService()
                }
            }
        }

        gestureRouter = DefaultGestureRouter(bleEvents = session.events)
        gestureBridge = AndroidMediaSessionGestureBridge(this, gestureRouter)

        val apiKeyStore = EncryptedApiKeyStore(this)
        // One client for both OpenAI-compatible vendors; it never retries on a connection failure,
        // to avoid a second billed request after a connection failure.
        val openAiCompatClient = defaultOpenAiCompatHttpClient()
        visionSettings = VisionSettings(apiKeyStore) { provider, key, model ->
            cloudImageUnderstanding(provider, key, model, openAiCompatClient)
        }

        ttsEngine = AndroidTtsEngine(this)
        val speechSynthesizer = EngineSpeechSynthesizer(
            engine = ttsEngine,
            workingDirectory = File(cacheDir, "tts"),
        )
        val speakerSink = com.cy01.companion.ask.SerializedSpeaker(AndroidPcmSpeakerSink(readiness))

        visionPipeline = VisionNarrationPipeline(
            gestureRouter = gestureRouter,
            session = session,
            imageUnderstanding = visionSettings,
            speechPreflight = speechSynthesizer,
            speechSynthesizer = speechSynthesizer,
            speakerSink = speakerSink,
            scope = applicationScope,
            captureAllowed = { visionSettings.enabled.value },
            saveAnswer = libraryMutations::saveVision,
        )

        assistantSettings = AssistantSettings(apiKeyStore) { provider, key, model ->
            cloudTextGenerator(provider, key, model, openAiCompatClient)
        }
        // Nothing subscribes this to the transcript stream: asking is a foreground act from
        // the voice screen, never something the app does on the user's behalf.
        assistantPipeline = AssistantPipeline(
            textGenerator = assistantSettings,
            scope = applicationScope,
            speechSynthesizer = speechSynthesizer,
            speakerSink = speakerSink,
            turnDaoProvider = { database?.assistantTurnDao() },
            cloudAllowed = { assistantSettings.enabled.value },
            // Withdrawal is acted on, not just obeyed next time: turning the assistant off cancels
            // anything in flight and scrubs the transcripts held as conversational context.
            consentGranted = assistantSettings.enabled,
        )

        val mediaDir = File(filesDir, "imported_media")
        transferNetwork = AndroidTransferNetwork(this)
        p2pDiagnostic = P2pGroupDiagnostic(this)
        val mediaSyncService = HttpMediaSyncService(
            destinationDir = mediaDir,
            sessionProvider = { transferNetwork.acquire() },
            connectionFactory = transferNetwork::openConnection,
            sessionRelease = transferNetwork::release,
            commitLock = libraryAssets.coordinator,
        )
        mediaCoordinator = MediaSyncCoordinator(
            mediaSyncService = mediaSyncService,
            storageDir = mediaDir,
            telemetry = session.telemetry,
            scope = applicationScope,
        )
        val deletionDecision = PreferencesDeletionResultStore(this) { connection.selectedAddress }
        deletionTest = DeletionTestController(
            scope = applicationScope,
            openTransfer = { ownerAction -> session.openTransfer(ownerAction) },
            resultStore = deletionDecision,
        ) { capability ->
            // Built per owner action. The adapter is handed the address the flow's rendezvous
            // agreed, so the binding it resolves is for that peer and no other.
            var agreedPeer: String? = null
            val network = AndroidTransferNetwork(this, freshBlePeerIpv4 = { agreedPeer })
            val service = HttpMediaSyncService(
                destinationDir = mediaDir,
                connectionFactory = network::openConnection,
                sessionRelease = network::release,
                commitLock = libraryAssets.coordinator,
            )
            val flow = WifiTransferModeFlow.create(
                context = this,
                session = session,
                scope = applicationScope,
                capability = capability,
                bleMacAddress = { connection.selectedAddress },
                acquireBinding = { address ->
                    agreedPeer = address
                    network.acquire()
                },
                record = { line -> notes.addNote("transfer flow: $line").isSuccess },
            )
            DeletionTriggerProbe(
                session = session,
                capability = capability,
                enterTransfer = flow::enterTransferMode,
                listRemote = service::listRemote,
                release = service::releaseTransfer,
                finishTransfer = flow::finish,
                // Each line is flushed to the session trace; a line that cannot be saved stops
                // the write it announces.
                record = { line -> notes.addNote("deletion test: $line").isSuccess },
            )
        }
        onePhotoImport = OnePhotoImportController(
            scope = applicationScope,
            openTransfer = { ownerAction -> session.openTransfer(ownerAction) },
            resultStore = deletionDecision,
            session = session,
            deviceKey = connection.deviceContext.map { context ->
                context.selectedAddress?.let { "$it:${context.epoch}" }
            }.stateIn(applicationScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null),
            currentDeviceKey = {
                val context = connection.deviceContext.value
                context.selectedAddress?.let { "$it:${context.epoch}" }
            },
        ) { capability ->
            val acknowledgedRevision = onePhotoImport.decision.value.revision
            var agreedPeer: String? = null
            val network = AndroidTransferNetwork(this, freshBlePeerIpv4 = { agreedPeer })
            val service = HttpMediaSyncService(
                destinationDir = mediaDir,
                connectionFactory = network::openConnection,
                sessionRelease = network::release,
                onFileCommitted = { uri ->
                    onePhotoImport.observe(com.cy01.link.transfer.ImportStage.SavingAndVerifying, File(uri).name)
                    check(inspectImportedPhoto(uri)) { "Local photo verification failed" }
                },
                rejectInvalidListing = true,
                commitLock = libraryAssets.coordinator,
            )
            val flow = WifiTransferModeFlow.create(
                context = this,
                session = session,
                scope = applicationScope,
                capability = capability,
                bleMacAddress = { connection.selectedAddress },
                acquireBinding = { address -> agreedPeer = address; network.acquire() },
                releaseBinding = network::close,
                record = { line -> notes.addNote("transfer flow: $line").isSuccess },
                deferTeardown = true,
            )
            OnePhotoImport(
                session = session,
                capability = capability,
                enterTransfer = flow::enterTransferMode,
                listRemote = service::listRemote,
                fetch = service::fetch,
                release = service::releaseTransfer,
                finishTransfer = flow::finish,
                record = { line -> notes.addNote("one-photo import: $line").isSuccess },
                inspectSaved = { imported -> onePhotoImport.savedPhoto?.file?.toURI() == imported.uri },
                preflight = { onePhotoImport.validateDecision(acknowledgedRevision) },
                observe = onePhotoImport::observe,
            )
        }
        assistantPipeline.providerName = { assistantSettings.provider.value.displayName }
        visionPipeline.providerName = { visionSettings.provider.value.displayName }
        // Ask manages transient review and local replay. All speech shares the same sink.
        val replay = com.cy01.companion.ask.LocalReplayController(applicationScope, speechSynthesizer, speakerSink)
        val stopListening: suspend () -> Unit = {
            voiceRequested = false
            voiceMode.stopAndJoin()
            voiceStarted = false
            updateVoiceService()
        }
        askController = com.cy01.companion.ask.AskController(
            voiceMode, assistantPipeline, replay, applicationScope, stopListening,
            preparePrompt = libraryMutations::preparePrompt,
        )
        localAudioTests = com.cy01.companion.glasses.LocalAudioTests(
            applicationScope, voiceMode,
            com.cy01.companion.ask.LocalReplayController(applicationScope, speechSynthesizer, speakerSink),
            requestTransientCapture = { requestVoiceMode(true, persistTranscripts = false) },
            stopCapture = stopListening,
        )
        glassesViewModel = com.cy01.companion.glasses.GlassesViewModel(
            session, connection.deviceContext, readiness, scope = applicationScope,
        )
        operationCoordinator = com.cy01.companion.shell.AppOperationCoordinator.forControllers(
            applicationScope, voiceMode, assistantPipeline, visionPipeline,
            stopVoiceRequest = stopListening, pendingVoice = voiceRequestState,
            extraOperations = listOf(
                com.cy01.companion.shell.StopOperation(askController.busy, askController::cancelAndJoin),
                com.cy01.companion.shell.StopOperation(replay.busy, replay::cancelAndJoin),
                com.cy01.companion.shell.StopOperation(localAudioTests.micBusy, localAudioTests::cancelAndJoin),
                com.cy01.companion.shell.StopOperation(localAudioTests.playback.busy, localAudioTests.playback::cancelAndJoin),
                com.cy01.companion.shell.StopOperation(onePhotoImport.operationBusy, onePhotoImport::cancelAndJoin),
            ),
        )
        askController.startsAllowed = {
            operationCoordinator.startsAllowed && !localAudioTests.micBusy.value && !localAudioTests.playback.busy.value
        }
        replay.startsAllowed = { operationCoordinator.startsAllowed }
        localAudioTests.startsAllowed = { operationCoordinator.startsAllowed && !operationCoordinator.busy.value && !voiceRequested }
        localAudioTests.playback.startsAllowed = { operationCoordinator.startsAllowed }
        onePhotoImport.startsAllowed = { operationCoordinator.startsAllowed }
        operationCoordinator.observe("Deletion experiment", deletionTest.state.map { it is com.cy01.companion.media.DeletionTestState.Running })
        observedP2pCheck = com.cy01.companion.shell.ObservedP2pCheck(p2pDiagnostic)
        operationCoordinator.observe("P2P experiment", observedP2pCheck.running)
    }

    private suspend fun inspectImportedPhoto(uri: java.net.URI): Boolean {
        val details = com.cy01.companion.media.verifyOriginalPhoto(File(uri)) ?: return false
        if (!notes.addNote("one-photo import: verified ${details.file.name}, ${details.width}x${details.height}, ${details.sizeBytes} bytes, SHA-256 ${details.sha256}").isSuccess) return false
        onePhotoImport.savedPhoto = details
        return true
    }

    /** Own headset-media interception only while the companion UI is in the foreground. */
    fun armGestureBridge() {
        gestureBridge.arm()
    }

    fun disarmGestureBridge() {
        gestureBridge.disarm()
    }

    private fun voiceStartupFailure(): String? = storageFailure ?: when {
        importingModel -> "Model import is in progress"
        !modelsChecked -> "Checking local speech models…"
        modelReady[recognizer.activeEngine.value] != true ->
            modelFailures[recognizer.activeEngine.value]?.takeUnless { it == "Model not imported" }
                ?: "Import a ${recognizer.activeEngine.value.displayName} model ZIP before recording"
        else -> null
    }

    private fun modelDirectoryFor(engine: VoiceEngine) = when (engine) {
        VoiceEngine.VOSK -> modelDirectory
        VoiceEngine.PARAKEET -> sherpaModelDirectory
    }

    private suspend fun validateVoiceModel(engine: VoiceEngine, directory: File) {
        when (engine) {
            VoiceEngine.VOSK -> VoskSpeechRecognizer(directory, setOf("en")).use { validator ->
                validator.transcribe(kotlinx.coroutines.flow.emptyFlow()).collect {}
            }
            VoiceEngine.PARAKEET -> SherpaSpeechRecognizer(directory).use { validator ->
                validator.transcribe(kotlinx.coroutines.flow.emptyFlow()).collect {}
            }
        }
    }

    private fun checkSelectedVoiceModel(engine: VoiceEngine) {
        modelsChecked = false
        _voiceSetupStatus.value = voiceStartupFailure() ?: "On-device transcription ready"
        applicationScope.launch {
            val result = withContext(Dispatchers.IO) {
                val dir = modelDirectoryFor(engine)
                if (!VoiceModelInstaller.looksInstalled(dir, engine)) Result.failure(IllegalStateException("Model not imported"))
                else runCatching { validateVoiceModel(engine, dir) }
            }
            // A switch or import may have superseded this asynchronous check.
            if (recognizer.activeEngine.value != engine || importingModel || modelReady[engine] == true) return@launch
            modelReady[engine] = result.isSuccess
            result.exceptionOrNull()?.let { modelFailures[engine] = it.message ?: "Model could not be loaded" }
            modelsChecked = true
            _voiceSetupStatus.value = voiceStartupFailure() ?: "On-device transcription ready"
        }
    }

    /** Model choice is durable; a capture keeps its original engine until it stops. */
    fun selectVoiceEngine(engine: VoiceEngine) {
        if (importingModel || voiceRequested || voiceMode.uiState.value.capturing) return
        recognizer.select(engine)
        getSharedPreferences("voice-engine", MODE_PRIVATE).edit().putString("active", engine.name).apply()
        if (modelReady[engine] == true) {
            modelsChecked = true
            _voiceSetupStatus.value = voiceStartupFailure() ?: "On-device transcription ready"
        } else checkSelectedVoiceModel(engine)
    }

    fun importVoiceModel(uri: Uri) {
        if (importingModel || voiceRequested || voiceMode.uiState.value.capturing) return
        val engine = recognizer.activeEngine.value
        val destination = modelDirectoryFor(engine)
        importingModel = true
        _voiceSetupStatus.value = "Importing local model…"
        applicationScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(contentResolver.openInputStream(uri)).use { input ->
                        VoiceModelInstaller.install(input, destination, engine) { candidate ->
                            validateVoiceModel(engine, candidate)
                        }
                    }
                }
                modelReady[engine] = true
                modelFailures.remove(engine)
            } catch (failure: CancellationException) { throw failure
            } catch (failure: Exception) {
                voiceMode.reportFailure(failure.message ?: "Could not import model")
            } finally {
                importingModel = false
                modelsChecked = true
                _voiceSetupStatus.value = voiceStartupFailure() ?: "On-device transcription ready"
            }
        }
    }

    fun requestVoiceMode(on: Boolean, persistTranscripts: Boolean = true) {
        if (on && ::operationCoordinator.isInitialized && !operationCoordinator.startsAllowed) return
        if (!on) {
            voiceRequested = false
            applicationScope.launch { voiceMode.stopAndJoin(); voiceStarted = false; updateVoiceService() }
            return
        }
        val failure = voiceStartupFailure()
        if (failure != null) { voiceMode.reportFailure(failure); return }
        if (session.state.value !is Cy01ConnectionState.Ready) {
            voiceMode.reportFailure("Connect the glasses before enabling voice mode")
            return
        }
        if (voiceRequested || voiceMode.uiState.value.capturing) return
        persistVoiceTranscripts = persistTranscripts
        voiceRequested = true
        try { updateVoiceService() } catch (failure: Exception) {
            voiceRequested = false
            voiceMode.reportFailure(failure.message ?: "Could not start microphone service")
        }
    }

    private fun updateVoiceService() {
        if (connection.controls.value.requested) {
            try {
                startForegroundService(Cy01LinkService.intent(this, voiceRequested || voiceMode.uiState.value.capturing,
                    connection.controls.value.bleCapturing))
            } catch (failure: Exception) {
                voiceRequested = false
                applicationScope.launch { stopCaptureForServiceFailure(failure.message ?: "Microphone service unavailable") }
            }
        }
    }

    /** Called by emulated processes/tests; real Android process death releases the MediaSession. */
    override fun onTerminate() {
        if (::gestureBridge.isInitialized) gestureBridge.release()
        if (::connection.isInitialized) connection.session.stop()
        if (::voiceMode.isInitialized) voiceMode.close()
        if (::voskRecognizer.isInitialized) voskRecognizer.close()
        if (::sherpaRecognizer.isInitialized) sherpaRecognizer.close()
        applicationScope.cancel()
        if (::ttsEngine.isInitialized) ttsEngine.shutdown()
        if (::transferNetwork.isInitialized) transferNetwork.close()
        if (::connector.isInitialized) connector.close()
        super.onTerminate()
    }

    override suspend fun stopCaptureForServiceFailure(message: String) {
        voiceRequested = false
        voiceStarted = false
        voiceMode.stopForServiceFailure(message)
        connection.report(message)
    }

    override fun onLinkServiceReady(capturing: Boolean) {
        connection.serviceReady()
        if (capturing && voiceRequested) {
            voiceStarted = true
            voiceMode.setVoiceMode(true, persistTranscripts = persistVoiceTranscripts)
        }
    }

    override fun onLinkServiceStopped(message: String?) {
        voiceRequested = false
        voiceStarted = false
        voiceMode.setVoiceMode(false)
        connection.serviceStopped(message)
    }
}
