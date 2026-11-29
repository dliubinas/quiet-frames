package com.cy01.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Produces readable control events while batching high-rate Opus notifications. */
public final class Cy01TrafficSummarizer {
    private final int opusFlushEveryFrames;
    private int opusFrames;
    private int opusBytes;

    public Cy01TrafficSummarizer(int opusFlushEveryFrames) {
        if (opusFlushEveryFrames < 1) {
            throw new IllegalArgumentException("Opus flush threshold must be positive");
        }
        this.opusFlushEveryFrames = opusFlushEveryFrames;
    }

    public synchronized List<String> accept(byte[] packet) {
        Cy01NotificationDecoder.Result result = Cy01NotificationDecoder.decode(packet);
        if (result.valid() && result.event().kind() == Cy01Event.Kind.OPUS_AUDIO) {
            opusFrames++;
            opusBytes += result.event().values().getOrDefault("bytes", 0);
            return opusFrames >= opusFlushEveryFrames ? flush() : List.of();
        }

        List<String> summaries = new ArrayList<>(flush());
        summaries.add(result.summary());
        return List.copyOf(summaries);
    }

    public synchronized List<String> flush() {
        if (opusFrames == 0) {
            return List.of();
        }
        String summary = String.format(Locale.ROOT,
                "Microphone Opus stream: frames=%d, bytes=%d",
                opusFrames, opusBytes);
        opusFrames = 0;
        opusBytes = 0;
        return List.of(summary);
    }
}
