package com.cy01.protocol;

/**
 * Builds the captured query, thumbnail and transfer command shapes.
 *
 * <p>Queries have raw and risk-typed builders. Sessions check the entire encoded frame against
 * {@link Cy01CommandCatalog}, since commands with the same opcode can have different effects.
 */
public final class Cy01CommandFactory {
    private Cy01CommandFactory() {}

    public static byte[] batteryQuery() {
        return Cy01FrameCodec.encode(0x42, new byte[]{0x00, 0x00});
    }

    public static byte[] deviceInfoQuery() {
        return Cy01FrameCodec.encode(0x43, new byte[]{0x00, 0x00});
    }

    public static byte[] mediaCountsQuery() {
        return Cy01FrameCodec.encode(0x41, new byte[]{0x02, 0x04});
    }

    public static byte[] volumeQuery() {
        return Cy01FrameCodec.encode(0x51, new byte[]{0x01});
    }

    public static byte[] thumbnailFragmentQuery(int index) {
        if (index < 0 || index > 0xffff) {
            throw new IllegalArgumentException("Thumbnail fragment index must fit in two bytes");
        }
        return Cy01FrameCodec.encode(0xfd,
                new byte[]{0x01, (byte) index, (byte) (index >>> 8)});
    }

    /** {@link #batteryQuery()}, typed as a {@link Cy01CommandRisk#READ_ONLY} command. */
    public static Cy01Command batteryQueryCommand() {
        return new Cy01Command("Battery query", 0x42, batteryQuery(), Cy01CommandRisk.READ_ONLY);
    }

    /** {@link #deviceInfoQuery()}, typed as a {@link Cy01CommandRisk#READ_ONLY} command. */
    public static Cy01Command deviceInfoQueryCommand() {
        return new Cy01Command("Device info query", 0x43, deviceInfoQuery(), Cy01CommandRisk.READ_ONLY);
    }

    /** Media-count query with the read-only payload on the shared opcode {@code 0x41}. */
    public static Cy01Command mediaCountsQueryCommand() {
        return new Cy01Command("Media counts query", 0x41, mediaCountsQuery(), Cy01CommandRisk.READ_ONLY);
    }

    /** {@link #volumeQuery()}, typed as a {@link Cy01CommandRisk#READ_ONLY} command. */
    public static Cy01Command volumeQueryCommand() {
        return new Cy01Command("Volume query", 0x51, volumeQuery(), Cy01CommandRisk.READ_ONLY);
    }

    /** {@link #thumbnailFragmentQuery(int)}, typed as a read-only command. */
    public static Cy01Command thumbnailFragmentQueryCommand(int index) {
        return new Cy01Command(
                "Thumbnail fragment " + index,
                0xfd,
                thumbnailFragmentQuery(index),
                Cy01CommandRisk.READ_ONLY);
    }

    /**
     * Enters Wi-Fi transfer mode using the four-byte payload observed in a passive capture
     * and in two companion runs. This is the first step of the session's transfer capability.
     */
    public static Cy01Command transferModeEnterCommand() {
        return new Cy01Command("Enter Wi-Fi transfer mode", 0x41,
                Cy01FrameCodec.encode(0x41, new byte[]{0x02, 0x01, 0x04, 0x01}),
                Cy01CommandRisk.CHANGES_MODE);
    }

    /**
     * Sends the single transfer heartbeat observed after accepted entry. The glasses echoed it
     * during the recorded runs. Sending it requires the same transfer capability.
     */
    public static Cy01Command transferHeartbeatCommand() {
        return new Cy01Command("Transfer-mode heartbeat", 0x45,
                Cy01FrameCodec.encode(0x45, new byte[]{0x04, 0x01}),
                Cy01CommandRisk.CHANGES_MODE);
    }

    /**
     * Resets the Wi-Fi Direct subsystem during scoped cleanup, as observed after transfer exit.
     * The guarded one-original import requires an observed exit reply and a settling interval.
     */
    public static Cy01Command transferP2pResetCommand() {
        return new Cy01Command("Reset the glasses' Wi-Fi Direct", 0x41,
                Cy01FrameCodec.encode(0x41, new byte[]{0x02, 0x01, 0x0F}),
                Cy01CommandRisk.CHANGES_MODE);
    }

    /**
     * Leaves Wi-Fi transfer mode. The recorded exit produced a reply and left BLE connected.
     * Sending it requires the session's transfer capability.
     */
    public static Cy01Command transferModeExitCommand() {
        return new Cy01Command("Leave Wi-Fi transfer mode", 0x41,
                Cy01FrameCodec.encode(0x41, new byte[]{0x02, 0x01, 0x09}),
                Cy01CommandRisk.CHANGES_MODE);
    }
}
