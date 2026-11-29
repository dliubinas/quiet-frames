package com.cy01.protocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import org.junit.Test;

/** Generated replies exercise the structure recorded during transfer entry. */
public final class Cy01TransferModeReplyCandidateTest {
    @Test
    public void onlyTheRecordedMarkerWithACompleteTailIsAccepted() {
        var reply = match(acceptedPayload());
        assertTrue(reply instanceof Cy01TransferModeReplyCandidate.Accepted);
        assertTrue(reply.accepted());
        assertEquals("Glasses accepted Wi-Fi transfer mode", reply.toString());

        for (int marker : new int[]{0x00, 0x02, 0x80, 0xff}) {
            byte[] payload = acceptedPayload();
            payload[3] = (byte) marker;
            assertUnconfirmed(payload);
        }
    }

    @Test
    public void aMatchingPrefixWithTruncatedLengthsOrTailIsUnconfirmed() {
        byte[] complete = acceptedPayload();
        for (int length = 3; length < complete.length; length++) {
            assertUnconfirmed(Arrays.copyOf(complete, length));
        }
    }

    @Test
    public void bothFieldsMustBeNonemptyAndConsumeTheEntireTail() {
        byte[] complete = acceptedPayload();
        assertUnconfirmed(Arrays.copyOf(complete, complete.length + 1));

        byte[] emptyFirstField = acceptedPayload();
        emptyFirstField[4] = 0;
        emptyFirstField[6] = 5;
        assertUnconfirmed(emptyFirstField);

        byte[] emptySecondField = acceptedPayload();
        emptySecondField[4] = 5;
        emptySecondField[6] = 0;
        assertUnconfirmed(emptySecondField);

        byte[] oversizedField = acceptedPayload();
        oversizedField[5] = (byte) 0xff;
        assertUnconfirmed(oversizedField);
    }

    @Test
    public void checksBothLengthBytesForEachField() {
        byte[] payload = Arrays.copyOf(acceptedPayload(), 8 + 257 + 258);
        payload[4] = 1;
        payload[5] = 1;
        payload[6] = 2;
        payload[7] = 1;
        assertTrue(match(payload).accepted());
    }

    @Test
    public void acceptanceKeepsTheOpaqueTailPrivateAndOwnsItsCopy() {
        byte[] payload = acceptedPayload();
        Cy01Frame frame = new Cy01Frame(0x41, payload);
        var original = Cy01TransferModeReplyCandidate.match(frame).orElseThrow();
        payload[8] = 'Z';
        assertEquals(match(acceptedPayload()), original);
        assertFalse(original.equals(match(payload)));
        assertEquals(original.describe(), match(payload).describe());
    }

    @Test
    public void anotherOpcodeIsNotThisReply() {
        assertEquals(Optional.empty(),
                Cy01TransferModeReplyCandidate.match(new Cy01Frame(0x73, acceptedPayload())));
    }

    @Test
    public void anotherModeIsNotThisReply() {
        byte[] payload = acceptedPayload();
        payload[2] = 0x55;
        assertEquals(Optional.empty(),
                Cy01TransferModeReplyCandidate.match(new Cy01Frame(0x41, payload)));
    }

    @Test
    public void aMediaCountResponseOnTheSharedOpcodeIsNotThisReply() {
        byte[] generatedCounts = {0x02, 0x04, 0x08, 0, 0x04, 7, 0, 2, 0, 4, 0};
        Cy01Frame frame = new Cy01Frame(0x41, generatedCounts);
        assertEquals(Cy01Event.Kind.MEDIA_COUNTS, Cy01EventDecoder.decode(frame).kind());
        assertEquals(Optional.empty(), Cy01TransferModeReplyCandidate.match(frame));
    }

    @Test
    public void aFrameWithoutTheControlMarkerIsNotThisReply() {
        byte[] payload = acceptedPayload();
        payload[0] = 0x01;
        assertEquals(Optional.empty(),
                Cy01TransferModeReplyCandidate.match(new Cy01Frame(0x41, payload)));
    }

    @Test
    public void theGeneralDecoderLeavesTheAcceptedReplyUnknown() {
        assertEquals(Cy01Event.Kind.UNKNOWN,
                Cy01EventDecoder.decode(new Cy01Frame(0x41, acceptedPayload())).kind());
    }

    private static void assertUnconfirmed(byte[] payload) {
        var reply = match(payload);
        assertTrue(reply instanceof Cy01TransferModeReplyCandidate.Unconfirmed);
        assertFalse(reply.accepted());
    }

    private static Cy01TransferModeReplyCandidate.Reply match(byte[] payload) {
        return Cy01TransferModeReplyCandidate.match(new Cy01Frame(0x41, payload)).orElseThrow();
    }

    private static byte[] acceptedPayload() {
        return new byte[]{0x02, 0x01, 0x04, 0x01, 0x03, 0x00, 0x02, 0x00, 'A', 'B', 'C', 'X', 'Y'};
    }
}
