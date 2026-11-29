package com.cy01.protocol;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Reassembles CY01 frames out of an arbitrary, MTU-fragmented byte stream.
 *
 * {@link Cy01FrameCodec#decode} is a strict whole-packet decoder: it throws
 * unless {@code packet.length == 6 + declaredLength}. That contract is
 * correct and well tested, but the length field is LE16, admitting up to
 * 65535 payload bytes, and a single BLE notification is nowhere near that
 * large. A {@code 0xFD} thumbnail-fragment response routinely exceeds one
 * notification's MTU, so it arrives as several {@link #accept} calls whose
 * byte boundaries have nothing to do with frame boundaries. This class turns
 * that fragmented stream back into whole packets and hands each one to
 * {@code Cy01FrameCodec.decode} unchanged, rather than duplicating its
 * marker/length/CRC logic.
 *
 * <p><b>Resync policy.</b> Whenever the buffered bytes do not begin with the
 * {@code 0xBC} marker, every byte up to the next marker is discarded as
 * garbage (never scanned for inside a payload we are already committed to,
 * since payload bytes may legitimately contain {@code 0xBC}). Once a frame's
 * header has been read, its declared length is trusted for the rest of that
 * frame; the assembler does not second-guess it by looking for another
 * marker earlier than the declared boundary.
 *
 * <p><b>Recovering from a frame that will never complete.</b> A bit-flipped
 * length field, or a transport that simply stops mid-frame, would otherwise
 * wedge the assembler forever waiting for bytes that are never coming. Two
 * independent backstops guard against that:
 * <ul>
 *   <li>a bounded buffer ({@link #MAX_BUFFERED_BYTES}, the largest possible
 *       frame plus modest slack) that is dropped wholesale if ever exceeded;
 *       and</li>
 *   <li>a staleness timeout: if the oldest buffered byte has been waiting
 *       longer than the configured timeout without its frame completing,
 *       the buffer is dropped and the assembler resyncs.</li>
 * </ul>
 * Both paths count as a resync and add to {@link #droppedByteCount()}, so a
 * caller can see that recovery happened even though no exception was thrown.
 *
 * <p><b>Transport discontinuities.</b> If the caller knows the underlying
 * connection dropped and was re-established (a GATT disconnect/reconnect),
 * call {@link #reset()} before feeding the next chunk. Nothing in the byte
 * stream itself can safely signal "a different frame started here" — that
 * would require scanning payload bytes for a marker, which is exactly the
 * ambiguity this class avoids — so a genuine transport boundary must be
 * reported explicitly instead of inferred.
 *
 * <p>A CRC failure is a fully-formed frame candidate (marker matched, and
 * exactly {@code 6 + declaredLength} bytes were collected) that merely fails
 * {@code Cy01FrameCodec.decode}'s checksum check. That is reported as a
 * failed {@link Outcome}, not thrown and not treated as garbage: the framing
 * itself was sound, so the stream stays in sync for the next frame.
 *
 * <p>Not thread-safe by contract, though every method is {@code synchronized}
 * defensively; the expected usage is a single BLE notification callback
 * feeding one instance.
 */
public final class Cy01FrameAssembler {
    private static final int MARKER = 0xbc;
    private static final int HEADER_SIZE = 6;
    private static final int MAX_PAYLOAD_BYTES = 0xffff;

    /** No CY01 frame can ever exceed this: a six-byte header plus the largest LE16 payload. */
    private static final int MAX_FRAME_BYTES = HEADER_SIZE + MAX_PAYLOAD_BYTES;

    /**
     * Headroom above {@link #MAX_FRAME_BYTES} before the buffer is considered
     * corrupt and dropped outright. This is "modest slack" for bookkeeping,
     * not room for a second frame: legitimate accumulation never needs more
     * than one frame's worth of bytes, so anything past this margin can only
     * mean something is wrong upstream.
     */
    private static final int SLACK_BYTES = 512;

    private static final int MAX_BUFFERED_BYTES = MAX_FRAME_BYTES + SLACK_BYTES;

    private static final int INITIAL_CAPACITY = 256;

    /** Backing array is released back to this size after a drop, so one oversized input doesn't linger in memory. */
    private static final int SHRINK_THRESHOLD_BYTES = 4096;

    private static final Duration DEFAULT_STALE_TIMEOUT = Duration.ofSeconds(5);

    private final LongSupplier nanoClock;
    private final long staleTimeoutNanos;

    private byte[] buffer = new byte[INITIAL_CAPACITY];
    private int length;
    private long oldestPendingByteAtNanos;

    private long resyncCount;
    private long droppedByteCount;

    /** Uses a five-second staleness timeout and the system clock. */
    public Cy01FrameAssembler() {
        this(System::nanoTime, DEFAULT_STALE_TIMEOUT);
    }

    /** Uses the system clock with a caller-chosen staleness timeout. */
    public Cy01FrameAssembler(Duration staleTimeout) {
        this(System::nanoTime, staleTimeout);
    }

    /** Package-private: lets tests advance time deterministically instead of sleeping for real seconds. */
    Cy01FrameAssembler(LongSupplier nanoClock, Duration staleTimeout) {
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        Objects.requireNonNull(staleTimeout, "staleTimeout");
        if (staleTimeout.isNegative() || staleTimeout.isZero()) {
            throw new IllegalArgumentException("Stale timeout must be positive");
        }
        this.staleTimeoutNanos = staleTimeout.toNanos();
    }

    /**
     * A single decode attempt for one fully-collected candidate frame.
     *
     * <p>Exactly one of {@link #frame()} / {@code crcFailed} is meaningful:
     * a successful outcome carries the decoded frame, a failed one carries
     * only the raw bytes that failed to check out.
     */
    public record Outcome(boolean crcFailed, Cy01Frame frame, byte[] rawPacket) {
        public Outcome {
            Objects.requireNonNull(rawPacket, "rawPacket");
            if (crcFailed == (frame != null)) {
                throw new IllegalArgumentException(
                        "Exactly one of crcFailed / frame must be set");
            }
            rawPacket = Arrays.copyOf(rawPacket, rawPacket.length);
        }

        @Override
        public byte[] rawPacket() {
            return Arrays.copyOf(rawPacket, rawPacket.length);
        }

        private static Outcome decoded(Cy01Frame frame, byte[] rawPacket) {
            return new Outcome(false, frame, rawPacket);
        }

        private static Outcome crcFailure(byte[] rawPacket) {
            return new Outcome(true, null, rawPacket);
        }
    }

    /**
     * Feeds newly-arrived bytes and returns every frame that became complete
     * as a result, in arrival order. Most calls return an empty list (still
     * waiting on more bytes) or a single entry; a chunk that happens to
     * contain the tail of one frame and the whole of the next can return
     * more than one.
     */
    public synchronized List<Outcome> accept(byte[] chunk) {
        Objects.requireNonNull(chunk, "chunk");
        // Checked first, against whatever was left pending from earlier calls, and before
        // this chunk's bytes are appended: that is what lets a frame abandoned mid-stream
        // be dropped cleanly before a later, unrelated valid frame is mixed into it.
        dropIfStale();
        append(chunk);
        if (length > MAX_BUFFERED_BYTES) {
            dropBuffered();
        }

        List<Outcome> outcomes = new ArrayList<>();
        while (length > 0) {
            if ((buffer[0] & 0xff) != MARKER) {
                resyncToNextMarker();
                continue;
            }
            if (length < HEADER_SIZE) {
                break; // Header not fully here yet; wait for the next chunk.
            }
            int payloadLength = ((buffer[2] & 0xff) | ((buffer[3] & 0xff) << 8));
            int frameLength = HEADER_SIZE + payloadLength;
            if (length < frameLength) {
                break; // Payload not fully here yet; wait for the next chunk.
            }
            byte[] packet = Arrays.copyOfRange(buffer, 0, frameLength);
            consumeFront(frameLength);
            outcomes.add(decodeCandidate(packet));
        }
        return List.copyOf(outcomes);
    }

    /**
     * Discards any partially-buffered frame. Call this when the caller knows
     * the transport itself was interrupted (BLE disconnect/reconnect) so a
     * stale fragment from before the gap is never stitched to bytes from
     * after it.
     */
    public synchronized void reset() {
        if (length > 0) {
            dropBuffered();
        }
    }

    /** Number of times the assembler discarded buffered bytes to recover synchronization. */
    public synchronized long resyncCount() {
        return resyncCount;
    }

    /** Total bytes discarded as garbage, corrupt framing, or stale/abandoned partial frames. */
    public synchronized long droppedByteCount() {
        return droppedByteCount;
    }

    private Outcome decodeCandidate(byte[] packet) {
        try {
            return Outcome.decoded(Cy01FrameCodec.decode(packet), packet);
        } catch (IllegalArgumentException malformed) {
            // The marker matched and the byte count matches the declared length exactly
            // (that is how `packet` was sliced), so the only way Cy01FrameCodec.decode can
            // still refuse it is a CRC mismatch. Framing was sound; only the payload is bad.
            return Outcome.crcFailure(packet);
        }
    }

    private void resyncToNextMarker() {
        int markerIndex = -1;
        for (int i = 1; i < length; i++) {
            if ((buffer[i] & 0xff) == MARKER) {
                markerIndex = i;
                break;
            }
        }
        if (markerIndex < 0) {
            dropBuffered();
            return;
        }
        droppedByteCount += markerIndex;
        resyncCount++;
        length -= markerIndex;
        System.arraycopy(buffer, markerIndex, buffer, 0, length);
        oldestPendingByteAtNanos = nanoClock.getAsLong();
    }

    private void dropIfStale() {
        if (length > 0 && nanoClock.getAsLong() - oldestPendingByteAtNanos > staleTimeoutNanos) {
            dropBuffered();
        }
    }

    private void dropBuffered() {
        droppedByteCount += length;
        resyncCount++;
        length = 0;
        if (buffer.length > SHRINK_THRESHOLD_BYTES) {
            buffer = new byte[INITIAL_CAPACITY];
        }
    }

    private void append(byte[] chunk) {
        if (chunk.length == 0) {
            return;
        }
        if (length == 0) {
            oldestPendingByteAtNanos = nanoClock.getAsLong();
        }
        if (length + chunk.length > buffer.length) {
            buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, length + chunk.length));
        }
        System.arraycopy(chunk, 0, buffer, length, chunk.length);
        length += chunk.length;
    }

    private void consumeFront(int count) {
        length -= count;
        System.arraycopy(buffer, count, buffer, 0, length);
        if (length > 0) {
            // Restarts the staleness clock for whatever is left (the start of the next
            // frame, or nothing meaningful yet). This measures how long the *current*
            // candidate has been stuck, not the age of the underlying connection.
            oldestPendingByteAtNanos = nanoClock.getAsLong();
        }
    }
}
