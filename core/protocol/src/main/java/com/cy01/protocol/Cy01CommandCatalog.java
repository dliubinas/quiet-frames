package com.cy01.protocol;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The trusted answer to "what does this frame do?", decided from its <b>exact bytes</b>.
 *
 * <p>{@link Cy01Command#risk()} is a label the caller supplies, and {@link Cy01Command}
 * has a public constructor, so a session that gates on that label can be handed any
 * frame marked {@code READ_ONLY}. An offline regression test covers a transfer-mode
 * entry frame with that label. The session consults this catalogue and requires an exact
 * match before it sends a frame.
 *
 * <p>It is built from {@link Cy01CommandFactory} itself, so the two cannot drift: a new
 * factory command is catalogued by being added to {@link #FIXED}, and
 * {@code Cy01CommandCatalogTest} fails until it is.
 */
public final class Cy01CommandCatalog {
    private Cy01CommandCatalog() {}

    /** Every fixed-payload command the factory can build. Thumbnail fragments are parametric. */
    static final List<Cy01Command> FIXED = List.of(
            Cy01CommandFactory.batteryQueryCommand(),
            Cy01CommandFactory.deviceInfoQueryCommand(),
            Cy01CommandFactory.mediaCountsQueryCommand(),
            Cy01CommandFactory.volumeQueryCommand(),
            Cy01CommandFactory.transferModeEnterCommand(),
            Cy01CommandFactory.transferHeartbeatCommand(),
            Cy01CommandFactory.transferModeExitCommand(),
            Cy01CommandFactory.transferP2pResetCommand());

    private static final int THUMBNAIL_OPCODE = 0xfd;

    /**
     * The risk of {@code frame}, or empty if it is not a frame this project may send.
     *
     * <p>Thumbnail fragment requests are the one parametric command: any index is
     * {@code READ_ONLY}, but only in the exact encoding the factory produces, checksum
     * included, so a malformed or padded variant is refused.
     */
    public static Optional<Cy01CommandRisk> classify(byte[] frame) {
        if (frame == null) {
            return Optional.empty();
        }
        for (Cy01Command command : FIXED) {
            if (Arrays.equals(command.frame(), frame)) {
                return Optional.of(command.risk());
            }
        }
        if (frame.length == 9 && (frame[1] & 0xff) == THUMBNAIL_OPCODE) {
            int index = (frame[7] & 0xff) | (frame[8] & 0xff) << 8;
            if (Arrays.equals(Cy01CommandFactory.thumbnailFragmentQuery(index), frame)) {
                return Optional.of(Cy01CommandRisk.READ_ONLY);
            }
        }
        return Optional.empty();
    }
}
