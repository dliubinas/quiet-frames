package com.cy01.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

public final class Cy01FrameAssemblerTest {
    // battery query response-shaped frame: command 0x73, payload "05 32 01" (battery event)
    private static final byte[] FRAME_A = Cy01FrameCodec.encode(0x73, hex("05 32 01"));
    // a second, distinct valid frame: touch/status report
    private static final byte[] FRAME_B = Cy01FrameCodec.encode(0x73, hex("0B 24"));

    @Test
    public void frameSplitAcrossManyNotificationsIsReassembled() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();

        // Split awkwardly: mid-marker/command, mid-length, mid-CRC, mid-payload.
        assertTrue(assembler.accept(slice(FRAME_A, 0, 1)).isEmpty());
        assertTrue(assembler.accept(slice(FRAME_A, 1, 3)).isEmpty());
        assertTrue(assembler.accept(slice(FRAME_A, 3, 5)).isEmpty());
        assertTrue(assembler.accept(slice(FRAME_A, 5, 6)).isEmpty());
        List<Cy01FrameAssembler.Outcome> outcomes =
                assembler.accept(slice(FRAME_A, 6, FRAME_A.length));

        assertEquals(1, outcomes.size());
        assertFalse(outcomes.get(0).crcFailed());
        assertEquals(0x73, outcomes.get(0).frame().command());
        assertArrayEquals(hex("05 32 01"), outcomes.get(0).frame().payload());
        assertEquals(0, assembler.resyncCount());
        assertEquals(0, assembler.droppedByteCount());
    }

    @Test
    public void twoFramesInOneNotificationBothDecode() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        byte[] both = concat(FRAME_A, FRAME_B);

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(both);

        assertEquals(2, outcomes.size());
        assertArrayEquals(hex("05 32 01"), outcomes.get(0).frame().payload());
        assertArrayEquals(hex("0B 24"), outcomes.get(1).frame().payload());
    }

    @Test
    public void tailOfOneFrameAndStartOfNextInOneNotificationIsRetained() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        byte[] both = concat(FRAME_A, FRAME_B);
        int splitPoint = FRAME_A.length + 2; // tail of FRAME_A's boundary, into FRAME_B

        List<Cy01FrameAssembler.Outcome> first = assembler.accept(slice(both, 0, splitPoint));
        assertEquals(1, first.size());
        assertArrayEquals(hex("05 32 01"), first.get(0).frame().payload());

        List<Cy01FrameAssembler.Outcome> second = assembler.accept(slice(both, splitPoint, both.length));
        assertEquals(1, second.size());
        assertArrayEquals(hex("0B 24"), second.get(0).frame().payload());
    }

    @Test
    public void leadingGarbageIsDiscardedAndCounted() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        byte[] garbage = hex("00 11 22 33 44"); // no 0xBC byte in here
        byte[] chunk = concat(garbage, FRAME_A);

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(chunk);

        assertEquals(1, outcomes.size());
        assertArrayEquals(hex("05 32 01"), outcomes.get(0).frame().payload());
        assertEquals(garbage.length, assembler.droppedByteCount());
        assertEquals(1, assembler.resyncCount());
    }

    @Test
    public void pureGarbageWithNoMarkerProducesNoOutcomesAndIsCounted() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        byte[] garbage = hex("00 11 22 33 44 55 66");

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(garbage);

        assertTrue(outcomes.isEmpty());
        assertEquals(garbage.length, assembler.droppedByteCount());
        assertEquals(1, assembler.resyncCount());

        // The assembler must still be usable afterwards.
        List<Cy01FrameAssembler.Outcome> next = assembler.accept(FRAME_A);
        assertEquals(1, next.size());
        assertArrayEquals(hex("05 32 01"), next.get(0).frame().payload());
    }

    @Test
    public void crcFailureIsReportedAndDoesNotDesynchronizeTheStream() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        byte[] corrupted = FRAME_A.clone();
        corrupted[corrupted.length - 1] ^= 0xff; // flip a payload byte so the CRC no longer matches
        byte[] stream = concat(corrupted, FRAME_B);

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(stream);

        assertEquals(2, outcomes.size());
        assertTrue(outcomes.get(0).crcFailed());
        assertArrayEquals(corrupted, outcomes.get(0).rawPacket());
        assertFalse(outcomes.get(1).crcFailed());
        assertArrayEquals(hex("0B 24"), outcomes.get(1).frame().payload());
        // A CRC failure is a sound frame boundary that failed its checksum, not garbage.
        assertEquals(0, assembler.resyncCount());
        assertEquals(0, assembler.droppedByteCount());
    }

    @Test
    public void corruptLengthFieldIsRecoveredByExplicitReset() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        // Marker + command + an implausible declared length (0xFFFE payload bytes) + a few
        // bytes that will never grow into a real frame.
        byte[] bogus = hex("BC 73 FE FF 00 00 01 02 03");
        assertTrue(assembler.accept(bogus).isEmpty());

        assembler.reset(); // caller detected the transport was reset / reconnected

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(FRAME_A);
        assertEquals(1, outcomes.size());
        assertArrayEquals(hex("05 32 01"), outcomes.get(0).frame().payload());
        assertEquals(bogus.length, assembler.droppedByteCount());
        assertEquals(1, assembler.resyncCount());
    }

    @Test
    public void truncatedFrameIsRecoveredByStalenessTimeoutWithoutCorruptingTheNextFrame() {
        AtomicLong nowNanos = new AtomicLong(0);
        Cy01FrameAssembler assembler =
                new Cy01FrameAssembler(nowNanos::get, Duration.ofMillis(100));

        // A plausible-looking, but never-completed, frame: declares 4 payload bytes, only 1 arrives.
        byte[] truncated = hex("BC 73 04 00 AA BB 01");
        assertTrue(assembler.accept(truncated).isEmpty());

        nowNanos.addAndGet(Duration.ofMillis(200).toNanos());

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(FRAME_A);

        assertEquals(1, outcomes.size());
        assertFalse(outcomes.get(0).crcFailed());
        assertArrayEquals(hex("05 32 01"), outcomes.get(0).frame().payload());
        assertEquals(truncated.length, assembler.droppedByteCount());
        assertEquals(1, assembler.resyncCount());
    }

    @Test
    public void bufferBoundIsEnforcedAgainstAnOversizedChunk() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        // Larger than any real BLE notification, and larger than the largest possible
        // 65541-byte frame plus slack; contains no 0xBC marker at all.
        byte[] hugeGarbage = new byte[80_000];

        List<Cy01FrameAssembler.Outcome> outcomes = assembler.accept(hugeGarbage);

        assertTrue(outcomes.isEmpty());
        assertEquals(hugeGarbage.length, assembler.droppedByteCount());
        assertTrue(assembler.resyncCount() >= 1);

        // Still usable afterwards; the drop did not leave the assembler wedged.
        List<Cy01FrameAssembler.Outcome> next = assembler.accept(FRAME_A);
        assertEquals(1, next.size());
        assertArrayEquals(hex("05 32 01"), next.get(0).frame().payload());
    }

    @Test
    public void nullChunkIsRejected() {
        Cy01FrameAssembler assembler = new Cy01FrameAssembler();
        try {
            assembler.accept(null);
            throw new AssertionError("Expected NullPointerException");
        } catch (NullPointerException expected) {
            // expected
        }
    }

    private static byte[] slice(byte[] source, int from, int to) {
        byte[] result = new byte[to - from];
        System.arraycopy(source, from, result, 0, result.length);
        return result;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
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
