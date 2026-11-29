package com.cy01.link.session

import com.cy01.link.Cy01TransferCapability
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01Telemetry
import com.cy01.link.DisconnectCause
import com.cy01.link.GattLink
import com.cy01.link.OpusFrame
import com.cy01.link.SendResult
import com.cy01.link.WriteResult
import com.cy01.link.domain.EventMapping
import com.cy01.protocol.Cy01Command
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01CommandCatalog
import com.cy01.protocol.Cy01CommandRisk
import com.cy01.protocol.Cy01Event
import com.cy01.protocol.Cy01EventDecoder
import com.cy01.protocol.Cy01FrameAssembler
import com.cy01.protocol.Cy01Frame
import com.cy01.protocol.Cy01ThumbnailAssembler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns one glasses connection: its lifecycle, its decoding, and the fan-out.
 *
 * Takes a `connect` function rather than constructing transports itself, which
 * is what lets the whole state machine — including reconnection and GATT 133 —
 * be driven from a plain JVM test against a recorded session, with no Android
 * and no hardware. Given how scarce device access is, that is the single most
 * valuable property this class has.
 *
 * Intended to be a process-scoped singleton owned by the Application, not by
 * the foreground service. The service only keeps the process alive and declares
 * foreground types; if the session lived inside it, every rebind would be a
 * lifecycle hazard.
 */
class Cy01SessionImpl(
    private val scope: CoroutineScope,
    private val connect: suspend (autoConnect: Boolean) -> Result<GattLink>,
    private val policy: ReconnectPolicy = ReconnectPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /**
     * Which command classes this session will send.
     *
     * Defaults to read-only. Capture writes a file to the glasses, so it should
     * be an explicit grant from a code path that knows the owner asked for it,
     * rather than something any caller can do by default.
     */
    private val permittedRisks: Set<Cy01CommandRisk> = setOf(Cy01CommandRisk.READ_ONLY),
) : Cy01Session {

    private val _state = MutableStateFlow<Cy01ConnectionState>(Cy01ConnectionState.Idle)
    override val state: StateFlow<Cy01ConnectionState> = _state.asStateFlow()

    // replay = 0: these are facts, not state. A replayed RecognitionPhotoReady on
    // rotation would double-fire a thumbnail request.
    private val _events = MutableSharedFlow<Cy01DomainEvent>(
        replay = 0,
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<Cy01DomainEvent> = _events.asSharedFlow()

    private val _telemetry = MutableStateFlow(Cy01Telemetry.Empty)
    override val telemetry: StateFlow<Cy01Telemetry> = _telemetry.asStateFlow()

    // Opus gets its own flow and its own buffer. Measured on hardware at 50
    // frames a second (20 ms frames, 40 bytes, 15.8 kbps), so it would swamp a
    // shared buffer in seconds and, under DROP_OLDEST, silently eat a button
    // press.
    private val _opus = MutableSharedFlow<OpusFrame>(
        replay = 0,
        extraBufferCapacity = OPUS_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val opus: Flow<OpusFrame> = _opus.asSharedFlow()

    private val _thumbnailFrames = MutableSharedFlow<Cy01Frame>(
        replay = 0,
        extraBufferCapacity = THUMBNAIL_FRAME_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val thumbnailFrames: Flow<Cy01Frame> = _thumbnailFrames.asSharedFlow()

    private val assembler = Cy01FrameAssembler()

    @Volatile
    private var activeLink: GattLink? = null

    override val writeCallbackTimedOut: Boolean get() = activeLink?.writeCallbackTimedOut == true

    private var loop: Job? = null

    /** Starts the connect/reconnect loop. Idempotent. */
    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch { runConnectionLoop() }
    }

    /** Stops the loop and closes any live link. A deliberate stop never retries. */
    fun stop() {
        loop?.cancel()
        loop = null
        closeActiveLink()
        _state.value = Cy01ConnectionState.Failed(DisconnectCause.LocalRequest, retryable = false)
    }

    /** A production disconnect must finish cleanup before another selected device can start. */
    suspend fun stopAndJoin() {
        val previous = loop
        stop()
        previous?.join()
    }

    override suspend fun send(command: Cy01Command): SendResult = write(command, capability = null)

    // The wire has no transaction ID. Permit only one outstanding count query, including
    // Lab queries. A timed-out/canceled write remains outstanding until its response or
    // disconnect: a late response must never answer a later request.
    private val countLock = Any()
    private var pendingCount: Any? = null
    private val countVersion = java.util.concurrent.atomic.AtomicLong(0)
    override val mediaCountsVersion: Long get() = countVersion.get()
    private val countResponses = MutableSharedFlow<Triple<Any, Cy01DomainEvent.MediaCounts, Long>>(extraBufferCapacity = 16)

    override suspend fun freshMediaCounts(timeoutMs: Long): Result<Cy01DomainEvent.MediaCounts> = supervisorScope {
        val token = Any()
        val link = activeLink
        val sent = CompletableDeferred<SendResult>()
        val response = async {
            countResponses.onSubscription {
                try { sent.complete(write(Cy01CommandFactory.mediaCountsQueryCommand(), null, token)) }
                catch (failure: Throwable) { sent.completeExceptionally(failure); throw failure }
            }.first { it.first === token }
        }
        try {
            val result = sent.await()
            check(result is SendResult.Sent) { "Fresh album query was not sent: $result" }
            val receipt = withTimeoutOrNull(timeoutMs) { response.await() }
                ?: error("No fresh correlated album response within $timeoutMs ms")
            check(activeLink === link && state.value is Cy01ConnectionState.Ready) { "Controls connection changed during album check" }
            check(mediaCountsVersion == receipt.third) { "Album counts changed during the fresh query" }
            Result.success(receipt.second)
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { Result.failure(failure) }
        finally { response.cancel() }
    }

    /** The one transfer capability this session has issued, if any. */
    private class IssuedTransfer(val capability: Cy01TransferCapability, link: GattLink?) {
        // Transport affinity only: neither reconnect nor a failed write grants another step.
        val link = java.util.concurrent.atomic.AtomicReference(link)
    }
    private val issuedTransfer = java.util.concurrent.atomic.AtomicReference<IssuedTransfer?>(null)

    override fun openTransfer(ownerAction: String): Cy01TransferCapability? {
        val capability = Cy01TransferCapability(ownerAction)
        val issued = IssuedTransfer(capability, activeLink)
        return if (issuedTransfer.compareAndSet(null, issued)) capability else null
    }

    override fun transferWriteCallbackTimedOut(capability: Cy01TransferCapability): Boolean {
        val issued = issuedTransfer.get()?.takeIf { it.capability === capability } ?: return false
        return issued.link.get()?.writeCallbackTimedOut == true
    }

    /**
     * Sends one of the four transfer commands under the capability this session issued.
     * See [Cy01TransferCapability]: order is enforced, each step once, and a capability this
     * session did not issue is refused.
     */
    override suspend fun send(command: Cy01Command, capability: Cy01TransferCapability): SendResult =
        write(command, capability)

    private suspend fun write(command: Cy01Command, capability: Cy01TransferCapability?, countToken: Any = Any()): SendResult {
        // The risk is decided from the frame's exact bytes, never from the caller's label:
        // Cy01Command has a public constructor, so a label alone let any frame through as
        // READ_ONLY. The gate rejects any frame outside the catalogue.
        val trustedRisk = Cy01CommandCatalog.classify(command.frame()).orElse(null)
            ?: return SendResult.Rejected(
                "${command.name()} is not a catalogued command frame, so it is never sent",
            )
        if (trustedRisk != command.risk()) {
            return SendResult.Rejected(
                "${command.name()} is labelled ${command.risk()} but its bytes are $trustedRisk",
            )
        }
        // The four transfer frames need this session's own capability, in order, whatever
        // risk classes the session otherwise permits. Everything else needs its
        // risk permitted, and a capability widens nothing else.
        val transfer = Cy01TransferCapability.isTransferCommand(command)
        if (transfer) {
            if (capability == null || capability !== issuedTransfer.get()?.capability) {
                return SendResult.Rejected(
                    "${command.name()} needs the transfer capability this session issued",
                )
            }
            if (!capability.permits(command)) {
                return SendResult.Rejected(
                    "${command.name()} is out of order or already sent for this transfer",
                )
            }
        } else if (trustedRisk !in permittedRisks) {
            return SendResult.Rejected(
                "${command.name()} is ${command.risk()}, which this session does not permit",
            )
        }
        val link = activeLink
        if (link == null || _state.value !is Cy01ConnectionState.Ready) {
            return SendResult.Rejected("not connected")
        }
        if (command.frame().contentEquals(Cy01CommandFactory.mediaCountsQuery())) {
            synchronized(countLock) {
                if (pendingCount != null) return SendResult.Rejected("An earlier album query is still outstanding")
                pendingCount = countToken
            }
        }
        // Claimed before the write, never after: a write that reports failure may
        // still have reached the glasses, and re-sending a mode change on the
        // strength of a local error would be a guess about hardware.
        if (transfer && capability?.claim(command) != true) {
            return SendResult.Rejected("${command.name()} is out of order or already sent for this transfer")
        }
        if (transfer) {
            val issued = checkNotNull(issuedTransfer.get())
            // Capabilities issued before connection bind on their first write. Once bound,
            // they can never migrate, including while NonCancellable cleanup awaits evidence.
            issued.link.compareAndSet(null, link)
            if (issued.link.get() !== link || issued.link.get()?.writeCallbackTimedOut == true) {
                return SendResult.Failed(DisconnectCause.LinkLoss)
            }
        }
        return when (val result = link.write(command.frame())) {
            is WriteResult.Success -> SendResult.Sent
            is WriteResult.TimedOut -> SendResult.Failed(DisconnectCause.Timeout)
            is WriteResult.NotConnected -> SendResult.Failed(DisconnectCause.LinkLoss)
            is WriteResult.Failed -> SendResult.Failed(DisconnectCause.GattError(result.status))
        }
    }

    private suspend fun runConnectionLoop() {
        var failureStreak = 0

        while (scope.isActive) {
            val autoConnect = policy.useAutoConnect(failureStreak + 1)
            _state.value = Cy01ConnectionState.Connecting(attempt = failureStreak + 1)

            val cause = attemptSession(autoConnect)

            if (!policy.isRetryable(cause)) {
                _state.value = Cy01ConnectionState.Failed(cause, retryable = false)
                return
            }

            failureStreak = if (policy.countsAsFailure(cause)) failureStreak + 1 else 1
            val waitMs = policy.delayMsFor(failureStreak)
            _state.value = Cy01ConnectionState.Reconnecting(
                attempt = failureStreak,
                nextAttemptAtEpochMs = clock() + waitMs,
                cause = cause,
            )
            pause(waitMs)
        }
    }

    /** One connection attempt, from connect to teardown. Returns why it ended. */
    private suspend fun attemptSession(autoConnect: Boolean): DisconnectCause {
        val link = connect(autoConnect).getOrElse { return it.toDisconnectCause() }

        activeLink = link
        // A capability issued while disconnected belongs to the first connection, too.
        // Reconnect never replaces an already-bound link or its timeout evidence.
        issuedTransfer.get()?.link?.compareAndSet(null, link)
        assembler.reset()

        // The MTU matters enough to surface: 0xFD thumbnail throughput is a direct
        // function of it, and a fixture recorded without it is not reproducible.
        _state.value = Cy01ConnectionState.NegotiatingMtu(requested = REQUESTED_MTU)
        _state.value = Cy01ConnectionState.Subscribing

        val connectedAt = clock()
        _state.value = Cy01ConnectionState.Ready(mtu = link.mtu.value, sinceEpochMs = connectedAt)

        return try {
            link.notifications.collect { chunk -> ingest(chunk) }
            // The notification flow completing means the peer went away.
            DisconnectCause.RemoteDisconnect
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            failure.toDisconnectCause()
        } finally {
            closeActiveLink()
            if (policy.wasStable(clock() - connectedAt)) {
                // A connection that held is evidence the link is fine, so the next
                // drop should not inherit a long backoff from earlier trouble.
                _state.value = Cy01ConnectionState.Idle
            }
        }
    }

    /**
     * Feeds raw notification bytes through reassembly and decoding.
     *
     * Reassembly is required, not optional: a frame declares an LE16 length, so
     * anything larger than the MTU arrives split across notifications and the
     * strict codec would reject every piece of it.
     */
    private suspend fun ingest(chunk: ByteArray) {
        for (outcome in assembler.accept(chunk)) {
            val frame = outcome.frame()
            if (outcome.crcFailed() || frame == null) {
                // Report rather than drop: a CRC failure is a fact about the link,
                // and the raw bytes are worth keeping for the recorder.
                _events.emit(Cy01DomainEvent.Unknown(command = -1, rawPayload = outcome.rawPacket()))
                continue
            }

            val event = Cy01EventDecoder.decode(frame)
            if (event.kind() == Cy01Event.Kind.OPUS_AUDIO) {
                _opus.emit(OpusFrame(bytes = frame.payload(), receivedAtEpochMs = clock()))
                continue
            }

            if (frame.command() == Cy01ThumbnailAssembler.RESPONSE_COMMAND) {
                _thumbnailFrames.emit(frame)
                continue
            }

            val domainEvent = EventMapping.toDomainEvent(event, frame)
            updateTelemetry(domainEvent)
            // Only the captured 0x41 / 02 04 solicited layout decoded above can
            // answer a count query; 0x73 reports remain telemetry only.
            if (domainEvent is Cy01DomainEvent.MediaCounts && frame.command() == 0x41) {
                val token = synchronized(countLock) { pendingCount.also { pendingCount = null } }
                if (token != null) countResponses.emit(Triple(token, domainEvent, mediaCountsVersion))
            }
            _events.emit(domainEvent)
        }
    }

    private fun updateTelemetry(event: Cy01DomainEvent) {
        when (event) {
            is Cy01DomainEvent.BatteryReport -> _telemetry.update {
                it.copy(batteryPercent = event.percent, charging = event.charging)
            }

            is Cy01DomainEvent.MediaCounts -> {
                val old = _telemetry.value
                if (old.photos != event.photos || old.videos != event.videos || old.recordings != event.recordings) countVersion.incrementAndGet()
                _telemetry.update { it.copy(photos = event.photos, videos = event.videos, recordings = event.recordings) }
            }

            is Cy01DomainEvent.VolumeReport -> _telemetry.update {
                it.copy(musicVolume = event.music)
            }

            else -> Unit
        }
    }

    private fun closeActiveLink() {
        val link = activeLink ?: return
        activeLink = null
        synchronized(countLock) { pendingCount = null }
        runCatching { link.close() }
    }

    private fun Throwable.toDisconnectCause(): DisconnectCause = when (this) {
        is Cy01LinkException -> disconnectCause
        is SecurityException -> DisconnectCause.PermissionLost
        else -> DisconnectCause.LinkLoss
    }

    private companion object {
        const val REQUESTED_MTU = 517

        /** Control events are low-rate; this is generous for a burst during connect. */
        const val EVENT_BUFFER = 128

        /** ~5 s of Opus at the measured 50 fps, so a brief consumer stall does not lose speech. */
        const val OPUS_BUFFER = 256

        /** More than twice the 25 fragments observed for a 384x288 thumbnail. */
        const val THUMBNAIL_FRAME_BUFFER = 64
    }
}

/**
 * Carries a typed [DisconnectCause] out of the transport layer.
 *
 * The property is named `disconnectCause` rather than `cause` so it does not
 * collide with [Throwable.cause], which means something different.
 */
class Cy01LinkException(val disconnectCause: DisconnectCause) :
    Exception(disconnectCause.toString())
