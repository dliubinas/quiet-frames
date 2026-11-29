package com.cy01.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Replays previously captured notifications without requiring a connected device. */
public final class Cy01Replay {
    private Cy01Replay() {}

    public static List<String> summarize(List<byte[]> packets) {
        List<String> summaries = new ArrayList<>();
        int opusFrames = 0;
        int opusBytes = 0;
        for (byte[] packet : packets) {
            Cy01NotificationDecoder.Result result = Cy01NotificationDecoder.decode(packet);
            if (result.valid() && result.event().kind() == Cy01Event.Kind.OPUS_AUDIO) {
                opusFrames++;
                opusBytes += result.event().values().getOrDefault("bytes", 0);
            } else {
                summaries.add(result.summary());
            }
        }
        if (opusFrames > 0) {
            summaries.add(String.format(Locale.ROOT,
                    "Microphone Opus stream: frames=%d, bytes=%d",
                    opusFrames, opusBytes));
        }
        return List.copyOf(summaries);
    }
}
