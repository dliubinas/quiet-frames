package com.cy01.protocol;

import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Reassembles the CY01 {@code 0xFD} "picture thumbnail" response into one
 * JPEG.
 *
 * <p>This sits one layer above {@link Cy01FrameAssembler}: that class turns a
 * raw fragmented byte stream into whole, CRC-checked {@link Cy01Frame}
 * instances; this class takes those frames — specifically the ones carrying
 * command {@value #RESPONSE_COMMAND} — and reassembles the *application*
 * payload they were split into. The two are kept separate because they solve
 * different problems: one is generic transport framing that applies to every
 * command, the other is a single command's fragment-ordering contract.
 *
 * <h2>Observed response layout</h2>
 * A live capture on one CY01 unit retrieved a complete 24,984-byte 384x288
 * JPEG over BLE in 25 fragments. Every fragment's payload is
 * <pre>01 | photoId LE16 | fragmentIndex LE16 | JPEG bytes</pre>
 * The leading {@code 01} mirrors the request's own discriminator
 * ({@link Cy01CommandFactory#thumbnailFragmentQuery(int)} sends
 * {@code 01 | index LE16}); the photo id is the same id the recognition event
 * carried, which is how a fetch is tied to one specific photo. Fragments
 * carried a flat 1013 JPEG bytes each, except the final fragment's 672 — a
 * firmware-side chunk size independent of the negotiated MTU.
 *
 * <p>Completion is judged from the JPEG itself ending in the EOI marker
 * ({@code FF D9}): no header flag has been confirmed to mean "last fragment",
 * and the capture completed on exactly that signal. Fragment 0's data
 * beginning with the SOI marker ({@code FF D8}) is likewise observed; a run
 * that does not is reported {@link Status#INVALID} rather than assembled.
 *
 * <h2>Bound to one photo</h2>
 * One instance assembles one photo's thumbnail. The first fragment received
 * binds the photo id, exposed on every {@link Result}; fragments arriving for
 * a different photo are counted
 * ({@link #foreignFragmentCount()}) and otherwise ignored, so fetching a new
 * photo's thumbnail means a new instance, never silent discarding of the old
 * assembly.
 *
 * <h2>Device safety</h2>
 * The caller must bound fragment requests with a local counter because
 * the device controls the returned index. A live session showed the device
 * repeating its empty response, so a zero photo id or a fragment with no
 * JPEG bytes yields {@link Status#NO_PENDING_PHOTO} and should stop the loop.
 */
public final class Cy01ThumbnailAssembler {
    /** Command byte the CY01 uses for both the thumbnail request and its fragment responses. */
    public static final int RESPONSE_COMMAND = 0xfd;

    /** Observed fragment header: {@code 01 | photoId LE16 | fragmentIndex LE16}. */
    private static final int HEADER_BYTES = 5;
    private static final int HEADER_DISCRIMINATOR = 0x01;

    private static final int JPEG_SOI_0 = 0xff;
    private static final int JPEG_SOI_1 = 0xd8;
    private static final int JPEG_EOI_0 = 0xff;
    private static final int JPEG_EOI_1 = 0xd9;

    private final TreeMap<Integer, byte[]> fragmentsByIndex = new TreeMap<>();

    /** The photo this assembly is bound to; -1 until the first fragment arrives. */
    private int photoId = -1;

    private long ignoredFrameCount;
    private long malformedFragmentCount;
    private long duplicateFragmentCount;
    private long noPendingPhotoCount;
    private long foreignFragmentCount;

    /** Outcome of everything reassembled so far; never thrown, always a value. */
    public enum Status {
        /** Waiting on more fragments: either index 0 has not arrived, or no EOI has been seen yet. */
        INCOMPLETE,
        /** A gap-free run from index 0 concatenates into a byte sequence starting FF D8 and ending FF D9. */
        COMPLETE,
        /** A gap-free run from index 0 exists but does not start with the JPEG SOI marker. */
        INVALID,
        /**
         * The device answered that no recognition photo is pending. Reported
         * by the {@link #accept} call that saw that response; {@link #result}
         * derives purely from stored fragments and reports
         * {@link #INCOMPLETE} until a real fragment arrives, so a polling
         * caller sees this status on the accept return or via
         * {@link #noPendingPhotoCount()}.
         */
        NO_PENDING_PHOTO
    }

    /**
     * The assembly state. {@code photoId} is the id the first fragment bound
     * this assembly to — the same id the recognition event carried — or -1
     * while nothing has bound it yet; it describes the assembly, not the
     * response, so a {@link Status#NO_PENDING_PHOTO} result carries the
     * assembly's id here while its detail reports the id the response itself
     * carried.
     */
    public record Result(Status status, int photoId, byte[] jpeg, int fragmentsReceived,
                          int highestContiguousIndex, String detail) {
        public Result {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(detail, "detail");
            jpeg = jpeg == null ? null : Arrays.copyOf(jpeg, jpeg.length);
        }

        @Override
        public byte[] jpeg() {
            return jpeg == null ? null : Arrays.copyOf(jpeg, jpeg.length);
        }
    }

    /**
     * Incorporates one already-decoded frame and returns the up-to-date
     * result. Frames whose command is not {@value #RESPONSE_COMMAND}, or
     * whose payload does not carry the observed fragment header, are counted
     * as ignored/malformed and otherwise have no effect — this method never
     * throws regardless of what it is given.
     */
    public synchronized Result accept(Cy01Frame frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.command() != RESPONSE_COMMAND) {
            ignoredFrameCount++;
            return currentResult();
        }
        Fragment fragment = parseFragment(frame);
        if (fragment == null) {
            malformedFragmentCount++;
            return currentResult();
        }
        if (fragment.photoId() == 0 || fragment.chunk().length == 0) {
            noPendingPhotoCount++;
            return new Result(Status.NO_PENDING_PHOTO, photoId, null, fragmentsByIndex.size(),
                    highestContiguousIndex(),
                    String.format(Locale.ROOT,
                            "Device reports no pending photo (photo id %d in the response)",
                            fragment.photoId()));
        }
        if (photoId < 0) {
            photoId = fragment.photoId();
        }
        if (fragment.photoId() != photoId) {
            foreignFragmentCount++;
            return currentResult();
        }
        if (fragmentsByIndex.containsKey(fragment.index())
                && !Arrays.equals(fragmentsByIndex.get(fragment.index()), fragment.chunk())) {
            duplicateFragmentCount++;
        }
        // Last write for a given index wins. Nothing observed says a resend
        // supersedes the original, but a resend is the only plausible reason a
        // real device would repeat an index, so treating it as authoritative
        // is the safer default.
        fragmentsByIndex.put(fragment.index(), fragment.chunk());
        return currentResult();
    }

    /** The current result without incorporating a new fragment; safe to call at any time. */
    public synchronized Result result() {
        return currentResult();
    }

    /** Frames handed to {@link #accept} whose command was not {@value #RESPONSE_COMMAND}. */
    public synchronized long ignoredFrameCount() {
        return ignoredFrameCount;
    }

    /** Fragments too short to carry the observed header, or without its {@code 01} discriminator. */
    public synchronized long malformedFragmentCount() {
        return malformedFragmentCount;
    }

    /** Fragment indices received more than once with different bytes. */
    public synchronized long duplicateFragmentCount() {
        return duplicateFragmentCount;
    }

    /** Responses reporting no pending photo: a zero photo id or an empty fragment. */
    public synchronized long noPendingPhotoCount() {
        return noPendingPhotoCount;
    }

    /** Fragments that arrived for a photo other than the one this assembly is bound to. */
    public synchronized long foreignFragmentCount() {
        return foreignFragmentCount;
    }

    private Result currentResult() {
        byte[] contiguous = concatenateContiguousFromZero();
        int highestContiguous = highestContiguousIndex();
        int fragmentsReceived = fragmentsByIndex.size();

        if (contiguous == null) {
            return new Result(Status.INCOMPLETE, photoId, null, fragmentsReceived, -1,
                    "Waiting for fragment 0");
        }
        if (!startsWithSoi(contiguous)) {
            return new Result(Status.INVALID, photoId, null, fragmentsReceived, highestContiguous,
                    "Fragment 0 does not start with the JPEG SOI marker (FF D8)");
        }
        if (endsWithEoi(contiguous)) {
            return new Result(Status.COMPLETE, photoId, contiguous, fragmentsReceived,
                    highestContiguous,
                    "Reassembled " + contiguous.length + " JPEG bytes for photo " + photoId
                            + " from " + (highestContiguous + 1) + " fragment(s)");
        }
        return new Result(Status.INCOMPLETE, photoId, null, fragmentsReceived, highestContiguous,
                "Have fragments 0.." + highestContiguous + "; no JPEG EOI marker (FF D9) yet");
    }

    private int highestContiguousIndex() {
        return contiguousRunLength() - 1;
    }

    /** Number of fragments in the gap-free run starting at index 0 (0 if fragment 0 is missing). */
    private int contiguousRunLength() {
        int count = 0;
        for (Integer index : fragmentsByIndex.keySet()) {
            if (index != count) {
                break;
            }
            count++;
        }
        return count;
    }

    private byte[] concatenateContiguousFromZero() {
        int runLength = contiguousRunLength();
        if (runLength == 0) {
            return null;
        }
        int totalBytes = 0;
        for (int index = 0; index < runLength; index++) {
            totalBytes += fragmentsByIndex.get(index).length;
        }
        byte[] result = new byte[totalBytes];
        int offset = 0;
        for (int index = 0; index < runLength; index++) {
            byte[] chunk = fragmentsByIndex.get(index);
            System.arraycopy(chunk, 0, result, offset, chunk.length);
            offset += chunk.length;
        }
        return result;
    }

    private static boolean startsWithSoi(byte[] data) {
        return data.length >= 2
                && (data[0] & 0xff) == JPEG_SOI_0
                && (data[1] & 0xff) == JPEG_SOI_1;
    }

    private static boolean endsWithEoi(byte[] data) {
        return data.length >= 4
                && (data[data.length - 2] & 0xff) == JPEG_EOI_0
                && (data[data.length - 1] & 0xff) == JPEG_EOI_1;
    }

    private record Fragment(int photoId, int index, byte[] chunk) {}

    /** Parses the observed {@code 01 | photoId LE16 | fragmentIndex LE16 | jpeg} header. */
    private static Fragment parseFragment(Cy01Frame frame) {
        byte[] payload = frame.payload();
        if (payload.length < HEADER_BYTES || (payload[0] & 0xff) != HEADER_DISCRIMINATOR) {
            return null;
        }
        return new Fragment(
                Cy01FrameCodec.littleEndianUnsignedShort(payload, 1),
                Cy01FrameCodec.littleEndianUnsignedShort(payload, 3),
                Arrays.copyOfRange(payload, HEADER_BYTES, payload.length));
    }
}
