package com.cy01.protocol;

import java.util.Arrays;
import java.util.Optional;

/** Recognizes the transfer-entry reply recorded in the passive capture and companion runs. */
public final class Cy01TransferModeReplyCandidate {
    public static final int COMMAND = 0x41;

    private static final int ENTRY_PREFIX_LENGTH = 3;
    private static final int ACCEPTED_HEADER_LENGTH = 8;
    private static final int ACCEPTED_MARKER = 0x01;

    private Cy01TransferModeReplyCandidate() {}

    /**
     * Returns empty for unrelated frames. A matching prefix with unexpected bytes or
     * lengths is unconfirmed. The observed form has marker {@code 01}, two little-endian
     * 16-bit lengths and two nonempty opaque fields. Both fields must fit the frame exactly.
     */
    public static Optional<Reply> match(Cy01Frame frame) {
        if (frame.command() != COMMAND) {
            return Optional.empty();
        }
        byte[] payload = frame.payload();
        if (payload.length < ENTRY_PREFIX_LENGTH
                || payload[0] != 0x02 || payload[1] != 0x01 || payload[2] != 0x04) {
            return Optional.empty();
        }
        if (payload.length < ACCEPTED_HEADER_LENGTH || payload[3] != ACCEPTED_MARKER) {
            return Optional.of(new Unconfirmed());
        }
        int firstLength = Cy01FrameCodec.littleEndianUnsignedShort(payload, 4);
        int secondLength = Cy01FrameCodec.littleEndianUnsignedShort(payload, 6);
        if (firstLength == 0 || secondLength == 0
                || firstLength + secondLength != payload.length - ACCEPTED_HEADER_LENGTH) {
            return Optional.of(new Unconfirmed());
        }
        return Optional.of(new Accepted(Arrays.copyOfRange(payload, ENTRY_PREFIX_LENGTH + 1, payload.length)));
    }

    public sealed interface Reply permits Accepted, Unconfirmed {
        boolean accepted();

        /** An owner-visible description that exposes no reply bytes. */
        String describe();
    }

    public static final class Accepted implements Reply {
        private final byte[] tail;

        private Accepted(byte[] tail) {
            this.tail = tail;
        }

        @Override
        public boolean accepted() {
            return true;
        }

        @Override
        public String describe() {
            return "Glasses accepted Wi-Fi transfer mode";
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Accepted that && Arrays.equals(tail, that.tail);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(tail);
        }

        @Override
        public String toString() {
            return describe();
        }
    }

    public record Unconfirmed() implements Reply {
        @Override
        public boolean accepted() {
            return false;
        }

        @Override
        public String describe() {
            return "The reply did not confirm Wi-Fi transfer mode";
        }
    }
}
