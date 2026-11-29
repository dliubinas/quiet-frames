package com.cy01.audio

import com.cy01.link.AudioRouteArbiter
import com.cy01.link.MicQuality
import com.cy01.link.MicrophoneSource
import com.cy01.model.CaptureOrigin
import com.cy01.model.PcmChunk
import com.cy01.model.Provenance
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.delay

/**
 * [MicrophoneSource] over Bluetooth Classic SCO, normalized to 16 kHz PCM.
 * Neither that sample rate nor the legacy [MicQuality.NARROWBAND_SCO] label
 * measures the negotiated codec or speech bandwidth. See [MicrophoneSource]'s
 * KDoc for how this differs from the BLE Opus path beyond fidelity.
 *
 * Lifted from the device-verified capture in the CY01 probe
 * (`MainActivity#monitorMicrophone` / `#runMicrophoneMeasurement`): pick a
 * Bluetooth communication device, enter communication mode, wait for the
 * route to settle, then record `VOICE_COMMUNICATION` at 16 kHz mono. That
 * sequencing now lives in [AndroidAudioRouteArbiter]; this class adds audio
 * focus, typed [PcmChunk]/[Provenance] output and the actual-input checks below.
 *
 * Actual input must be a reported SCO source. Each read is bracketed by
 * observations matching the initial port and routing revision. A changed or
 * unknown observation stops capture; the affected read is not emitted.
 * Android routing queries/callbacks are not sample-accurate attribution and
 * an SCO port alone cannot identify the peer.
 *
 * ### Provenance is a constructor parameter, not a guess
 *
 * [origin] is supplied by whoever constructs this instance, and every chunk
 * this source ever emits is tagged with it. This class deliberately does not
 * try to infer whether a given `open()` call is ambient listening or a
 * deliberate press-to-talk — that distinction lives in *why* the caller is
 * capturing, which this class has no way to observe. Getting it wrong in
 * either direction breaks the app's central privacy property: tagging a
 * press-to-talk utterance as [CaptureOrigin.AMBIENT] would misrepresent
 * consent, and (should a future origin ever resolve to
 * [com.cy01.model.Residency.CLOUD_ALLOWED]) tagging ambient audio as
 * something else could let it leave the device. Construct one instance per
 * capture *reason*, not one shared instance reused across reasons.
 *
 * ### Cancellation and cleanup
 *
 * The capture loop, the recorder, the audio-focus request and the route lease
 * are nested try/finally blocks by design: a `CancellationException` from the
 * collecting coroutine being cancelled unwinds through all of them exactly
 * like a thrown failure would, so `AudioRecord.stop/release`,
 * [AudioFocusGateway.abandonFocus] and
 * [AudioRouteArbiter.withCommunication]'s own restore all run every time,
 * with no separate cancellation-handling path to keep in sync.
 */
class ScoMicrophoneSource(
    private val origin: CaptureOrigin,
    private val routeArbiter: AudioRouteArbiter,
    private val focusGateway: AudioFocusGateway,
    private val recorderFactory: MicRecorderFactory,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val chunkSamples: Int = DEFAULT_CHUNK_SAMPLES,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val readiness: ObservedAudioRouteReadiness? = null,
) : MicrophoneSource {

    override val quality: MicQuality = MicQuality.NARROWBAND_SCO

    override val requiresForegroundMicType: Boolean = true

    override fun open(): Flow<PcmChunk> = flow {
        val observationContext = readiness?.captureContext()
        if (!focusGateway.requestVoiceCommunicationFocus()) {
            readiness?.input(SpeechInputAvailability.NOT_AVAILABLE, active = false, context = checkNotNull(observationContext))
            throw ScoMicrophoneException.AudioFocusDenied
        }
        try {
            routeArbiter.withCommunication(reason = ROUTE_REASON) {
                val recorder = recorderFactory.create()
                try {
                    if (!recorder.start()) throw ScoMicrophoneException.RecorderFailedToInitialize
                    val expectedInput = recorder.routedInput()
                        ?: throw ScoMicrophoneException.InputRouteUnverified
                    if (!expectedInput.isSource || expectedInput.type != RouteDeviceType.BLUETOOTH_SCO) {
                        throw ScoMicrophoneException.InputRouteUnverified
                    }
                    readiness?.input(SpeechInputAvailability.AVAILABLE, active = true, context = checkNotNull(observationContext))
                    val buffer = ShortArray(chunkSamples)
                    while (true) {
                        // The native read is synchronous/nonblocking; explicitly
                        // check cancellation and the input before each attempt.
                        currentCoroutineContext().ensureActive()
                        val beforeRead = recorder.routedInput()
                        if (beforeRead != expectedInput) {
                            throw ScoMicrophoneException.InputRouteChanged(expectedInput.traceLabel(), beforeRead?.traceLabel() ?: "unknown")
                        }
                        val read = recorder.read(buffer)
                        val afterRead = recorder.routedInput()
                        if (afterRead != expectedInput) {
                            buffer.fill(0)
                            throw ScoMicrophoneException.InputRouteChanged(expectedInput.traceLabel(), afterRead?.traceLabel() ?: "unknown")
                        }
                        if (read > 0) {
                            emit(
                                PcmChunk(
                                    samples = buffer.copyOf(read),
                                    sampleRateHz = PcmChunk.SAMPLE_RATE_HZ,
                                    channels = 1,
                                    provenance = Provenance(origin = origin, capturedAtEpochMs = nowEpochMs()),
                                ),
                            )
                        } else if (read == 0) {
                            // No data this pass. Without a real suspension point the
                            // loop spins: it burns CPU on a device, and it starves
                            // the consumer so cancellation is never delivered.
                            // delay() rather than yield() because yield() on an
                            // unconfined dispatcher resumes immediately in place and
                            // hands control to nobody. Costs nothing while audio is
                            // flowing, since that branch emits instead.
                            delay(IDLE_POLL_MS)
                        } else {
                            throw ScoMicrophoneException.RecorderReadFailed(read)
                        }
                    }
                } finally {
                    // Mirrors the probe's finally block: stop() before release(),
                    // both safe to call even if start() never succeeded.
                    try {
                        recorder.stop()
                    } finally {
                        recorder.release()
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            readiness?.input(SpeechInputAvailability.NOT_AVAILABLE, active = false, context = checkNotNull(observationContext))
            throw failure
        } finally {
            if (readiness?.observations?.value?.input?.active == true) {
                readiness.input(SpeechInputAvailability.AVAILABLE, active = false, context = checkNotNull(observationContext))
            }
            focusGateway.abandonFocus()
        }
    }.flowOn(dispatcher)

    private fun RecordingInput.traceLabel(): String =
        "${type.name}(id=$deviceId,revision=$routingRevision)"

    companion object {
        /** Backoff when the recorder reports no samples; short enough to be inaudible. */
        const val IDLE_POLL_MS = 5L

        private const val ROUTE_REASON = "sco-microphone-capture"

        /** 20 ms at 16 kHz mono: small enough for low-latency VAD/ASR, large enough not to spam collectors. */
        private const val DEFAULT_CHUNK_SAMPLES = 320
    }
}
