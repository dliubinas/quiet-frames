package com.cy01.protocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class Cy01TrafficSummarizerTest {
    @Test
    public void batchesHighRateOpusPacketsButEmitsControlEventsImmediately() {
        Cy01TrafficSummarizer summarizer = new Cy01TrafficSummarizer(2);
        byte[] opus = GeneratedOpusFrame.packet();

        assertTrue(summarizer.accept(opus).isEmpty());
        assertEquals(List.of("Microphone Opus stream: frames=2, bytes=80"),
                summarizer.accept(opus));
        assertEquals(List.of("Battery: 50% (not charging)"),
                summarizer.accept(hex("BC 73 03 00 74 A1 05 32 00")));
    }

    @Test
    public void flushesPartialOpusBatchBeforeTheNextControlEvent() {
        Cy01TrafficSummarizer summarizer = new Cy01TrafficSummarizer(25);
        byte[] opus = GeneratedOpusFrame.packet();

        summarizer.accept(opus);

        assertEquals(List.of(
                        "Microphone Opus stream: frames=1, bytes=40",
                        "Device status report: code 0x24"),
                summarizer.accept(hex("BC 73 02 00 06 9B 0B 24")));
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
