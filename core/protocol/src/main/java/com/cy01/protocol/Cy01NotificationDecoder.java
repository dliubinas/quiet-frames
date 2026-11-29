package com.cy01.protocol;

/** Converts an untrusted BLE notification into either a decoded event or a safe error. */
public final class Cy01NotificationDecoder {
    private Cy01NotificationDecoder() {}

    public record Result(boolean valid, Cy01Event event, String summary) {}

    public static Result decode(byte[] packet) {
        try {
            Cy01Frame frame = Cy01FrameCodec.decode(packet);
            Cy01Event event = Cy01EventDecoder.decode(frame);
            return new Result(true, event, event.summary());
        } catch (IllegalArgumentException exception) {
            String detail = exception.getMessage();
            if (detail != null && detail.contains("CRC")) {
                detail = "CRC mismatch";
            }
            return new Result(false, null, "Malformed CY01 packet: " + detail);
        }
    }
}
