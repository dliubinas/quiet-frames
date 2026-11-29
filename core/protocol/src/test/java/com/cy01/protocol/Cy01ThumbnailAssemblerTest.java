package com.cy01.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class Cy01ThumbnailAssemblerTest {
    // A synthetic three-fragment JPEG: SOI ... EOI, split arbitrarily. The exact byte
    // values in the middle are unimportant; only the SOI/EOI boundary matters here.
    // The generated 25-fragment stand-in is exercised in the fixture suite.
    private static final byte[] CHUNK_0 = hex("FF D8 FF E0");
    private static final byte[] CHUNK_1 = hex("00 10 4A 46");
    private static final byte[] CHUNK_2 = hex("49 46 FF D9");
    private static final byte[] FULL_JPEG = concat(CHUNK_0, CHUNK_1, CHUNK_2);

    private static final int PHOTO = 25;

    @Test
    public void reassemblesInOrderFragmentsIntoOneJpeg() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        assembler.accept(fragment(PHOTO, 0, CHUNK_0));
        assembler.accept(fragment(PHOTO, 1, CHUNK_1));
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 2, CHUNK_2));

        assertEquals(Cy01ThumbnailAssembler.Status.COMPLETE, result.status());
        assertEquals(PHOTO, result.photoId());
        assertArrayEquals(FULL_JPEG, result.jpeg());
        assertEquals(3, result.fragmentsReceived());
        assertEquals(2, result.highestContiguousIndex());
    }

    @Test
    public void reassemblesOutOfOrderFragmentsIdentically() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        assembler.accept(fragment(PHOTO, 2, CHUNK_2));
        assembler.accept(fragment(PHOTO, 0, CHUNK_0));
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 1, CHUNK_1));

        assertEquals(Cy01ThumbnailAssembler.Status.COMPLETE, result.status());
        assertArrayEquals(FULL_JPEG, result.jpeg());
    }

    @Test
    public void duplicateIdenticalFragmentDoesNotCountAsAConflict() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        assembler.accept(fragment(PHOTO, 0, CHUNK_0));
        assembler.accept(fragment(PHOTO, 0, CHUNK_0)); // exact resend
        assembler.accept(fragment(PHOTO, 1, CHUNK_1));
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 2, CHUNK_2));

        assertEquals(Cy01ThumbnailAssembler.Status.COMPLETE, result.status());
        assertArrayEquals(FULL_JPEG, result.jpeg());
        assertEquals(0, assembler.duplicateFragmentCount());
    }

    @Test
    public void duplicateConflictingFragmentIsCountedAndLastWriteWins() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        assembler.accept(fragment(PHOTO, 0, CHUNK_0));
        assembler.accept(fragment(PHOTO, 0, hex("FF D8 00 00"))); // same index, different bytes
        assembler.accept(fragment(PHOTO, 1, CHUNK_1));
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 2, CHUNK_2));

        assertEquals(1, assembler.duplicateFragmentCount());
        // Last write wins: the replacement bytes are the ones reassembled.
        assertArrayEquals(concat(hex("FF D8 00 00"), CHUNK_1, CHUNK_2), result.jpeg());
    }

    @Test
    public void missingFragmentNeverCompletesAndNeverThrows() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        assembler.accept(fragment(PHOTO, 0, CHUNK_0));
        // Fragment 1 never arrives.
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 2, CHUNK_2));

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertNull(result.jpeg());
        assertEquals(2, result.fragmentsReceived());
        assertEquals(0, result.highestContiguousIndex()); // only fragment 0 is contiguous
    }

    @Test
    public void gapFreeRunWithNoEoiMarkerNeverCompletes() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        // The real capture's final fragment is both short and EOI-terminated;
        // this pins that shortness alone is not what completes an image. The
        // spec is explicit: completion is signalled by the JPEG ending in
        // FF D9, never by a header flag or chunk shape.
        assembler.accept(fragment(PHOTO, 0, CHUNK_0));
        assembler.accept(fragment(PHOTO, 1, CHUNK_1));
        Cy01ThumbnailAssembler.Result result =
                assembler.accept(fragment(PHOTO, 2, hex("49 46 00 00"))); // no FF D9

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertNull(result.jpeg());
        assertEquals(3, result.fragmentsReceived());
        assertEquals(2, result.highestContiguousIndex());
    }

    @Test
    public void firstFragmentNotLookingLikeJpegIsReportedInvalid() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();

        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 0, hex("00 01 02 03")));

        assertEquals(Cy01ThumbnailAssembler.Status.INVALID, result.status());
        assertNull(result.jpeg());
    }

    @Test
    public void framesWithTheWrongCommandAreIgnoredNotThrown() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        Cy01Frame wrongCommand = new Cy01Frame(0x73, hex("05 32 01"));

        Cy01ThumbnailAssembler.Result result = assembler.accept(wrongCommand);

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertEquals(1, assembler.ignoredFrameCount());
        assertEquals(0, result.fragmentsReceived());
    }

    @Test
    public void fragmentTooShortToCarryTheHeaderIsRejectedNotThrown() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        Cy01Frame tooShort = new Cy01Frame(Cy01ThumbnailAssembler.RESPONSE_COMMAND, hex("01"));

        Cy01ThumbnailAssembler.Result result = assembler.accept(tooShort);

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertEquals(1, assembler.malformedFragmentCount());
        assertEquals(0, result.fragmentsReceived());
    }

    @Test
    public void fragmentWithoutTheObservedDiscriminatorIsRejectedNotAssembled() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        // Same five-byte shape, but byte 0 is not the observed 01. Could be an
        // error code; assembling its bytes as JPEG data would hide that.
        Cy01Frame wrongDiscriminator = new Cy01Frame(
                Cy01ThumbnailAssembler.RESPONSE_COMMAND, hex("02 19 00 00 00 FF D8"));

        Cy01ThumbnailAssembler.Result result = assembler.accept(wrongDiscriminator);

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertEquals(1, assembler.malformedFragmentCount());
        assertEquals(0, result.fragmentsReceived());
    }

    @Test
    public void zeroPhotoIdIsReportedAsNoPendingPhotoAndNotAssembled() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        // Observed live, 6 September 2026: with no recognition photo pending
        // the device answers with a zero photo id. Surfacing that stops the
        // caller from sending more queries after an empty response.
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(0, 0, CHUNK_0));

        assertEquals(Cy01ThumbnailAssembler.Status.NO_PENDING_PHOTO, result.status());
        assertNull(result.jpeg());
        assertEquals(0, result.fragmentsReceived());
        assertEquals(1, assembler.noPendingPhotoCount());
        assertEquals("nothing stored afterwards either",
                Cy01ThumbnailAssembler.Status.INCOMPLETE, assembler.result().status());
    }

    @Test
    public void emptyFragmentIsReportedAsNoPendingPhotoAndNotAssembled() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        // The other observed "nothing here" answer: the header with a photo
        // id but zero JPEG bytes.
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(PHOTO, 0, new byte[0]));

        assertEquals(Cy01ThumbnailAssembler.Status.NO_PENDING_PHOTO, result.status());
        assertNull(result.jpeg());
        assertEquals(1, assembler.noPendingPhotoCount());
        assertEquals(0, result.fragmentsReceived());
    }

    @Test
    public void fragmentForADifferentPhotoIsCountedAndNotAssembled() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        assembler.accept(fragment(PHOTO, 0, CHUNK_0));

        // One instance assembles one photo; a fragment for another photo must
        // not silently mix into (or discard) the bound assembly.
        Cy01ThumbnailAssembler.Result result = assembler.accept(fragment(26, 1, CHUNK_1));

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertEquals(PHOTO, result.photoId());
        assertEquals(1, result.fragmentsReceived());
        assertEquals(1, assembler.foreignFragmentCount());
    }

    @Test
    public void resultCanBeQueriedWithoutAcceptingANewFragment() {
        Cy01ThumbnailAssembler assembler = new Cy01ThumbnailAssembler();
        assembler.accept(fragment(PHOTO, 0, CHUNK_0));

        Cy01ThumbnailAssembler.Result result = assembler.result();

        assertEquals(Cy01ThumbnailAssembler.Status.INCOMPLETE, result.status());
        assertEquals(PHOTO, result.photoId());
        assertEquals(1, result.fragmentsReceived());
    }

    /** Builds a frame with the observed {@code 01 | photoId LE16 | index LE16 | jpeg} header. */
    private static Cy01Frame fragment(int photoId, int index, byte[] chunk) {
        byte[] payload = new byte[5 + chunk.length];
        payload[0] = 0x01;
        payload[1] = (byte) photoId;
        payload[2] = (byte) (photoId >>> 8);
        payload[3] = (byte) index;
        payload[4] = (byte) (index >>> 8);
        System.arraycopy(chunk, 0, payload, 5, chunk.length);
        return new Cy01Frame(Cy01ThumbnailAssembler.RESPONSE_COMMAND, payload);
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part.length;
        }
        byte[] result = new byte[total];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }

    private static byte[] hex(String value) {
        String compact = value.replace(" ", "");
        byte[] bytes = new byte[compact.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(compact.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
