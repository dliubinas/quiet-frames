package com.cy01.protocol;

import java.util.Map;

/**
 * One decoded CY01 frame, shaped for a diagnostic log rather than for features.
 *
 * <p>{@code values} carries the numeric fields a summary was built from
 * ("percent", "photos", …); {@code text} carries decoded string fields, which
 * so far means the four version strings of a device-information response. The
 * app-facing, exhaustively-matchable form of the same information lives in
 * {@code Cy01DomainEvent} in {@code :core:link}, adapted by {@code EventMapping}
 * in {@code :device:link}.
 */
public record Cy01Event(Kind kind, String summary, Map<String, Integer> values, Map<String, String> text) {
    public Cy01Event {
        values = Map.copyOf(values);
        text = Map.copyOf(text);
    }

    public Cy01Event(Kind kind, String summary, Map<String, Integer> values) {
        this(kind, summary, values, Map.of());
    }

    public Cy01Event(Kind kind, String summary) {
        this(kind, summary, Map.of());
    }

    public enum Kind {
        MICROPHONE_STARTED,
        MICROPHONE_STOPPED,
        MEDIA_COUNTS,
        RECOGNITION_PHOTO_READY,
        DEVICE_INFO,
        OPUS_AUDIO,
        BATTERY,
        DEVICE_STATUS,
        VOLUME,
        UNKNOWN
    }
}
