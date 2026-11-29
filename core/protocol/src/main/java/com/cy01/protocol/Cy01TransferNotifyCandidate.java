package com.cy01.protocol;

import java.util.Locale;
import java.util.Optional;

/**
 * Recognizes the transfer address notification seen in the passive capture and companion runs.
 * The {@code 0x73} payload consists of subtype {@code 08} followed by four unsigned IPv4 octets.
 * The caller checks the address against the current association and interface before binding.
 */
public final class Cy01TransferNotifyCandidate {
    public static final int COMMAND = 0x73;
    private static final int SUBTYPE_ADDRESS = 0x08;
    private static final int ADDRESS_PAYLOAD_LENGTH = 5;

    private Cy01TransferNotifyCandidate() {}

    /** Returns the recorded address shape and leaves other notifications unknown. */
    public static Optional<AddressReport> match(Cy01Frame frame) {
        if (frame.command() != COMMAND) {
            return Optional.empty();
        }
        byte[] payload = frame.payload();
        if (payload.length != ADDRESS_PAYLOAD_LENGTH || payload[0] != SUBTYPE_ADDRESS) {
            return Optional.empty();
        }
        return Optional.of(new AddressReport(String.format(Locale.ROOT, "%d.%d.%d.%d",
                payload[1] & 0xff, payload[2] & 0xff, payload[3] & 0xff, payload[4] & 0xff)));
    }

    public record AddressReport(String ipv4) {}
}
