package com.cy01.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Optional;
import org.junit.Test;

public class Cy01CommandCatalogTest {

    /**
     * Frames captured live between HeyCyan 1.0.162 and one CY01 unit on 23 September 2026.
     * The BTSnoop capture has valid checksums. The factory must produce these bytes exactly.
     */
    @Test
    public void transferCommandsMatchTheFramesHeyCyanSentOnTheWire() {
        assertArrayEquals(hex("BC 41 04 00 93 5C 02 01 04 01"),
                Cy01CommandFactory.transferModeEnterCommand().frame());
        assertArrayEquals(hex("BC 45 02 00 C2 B0 04 01"),
                Cy01CommandFactory.transferHeartbeatCommand().frame());
        assertArrayEquals(hex("BC 41 03 00 11 96 02 01 09"),
                Cy01CommandFactory.transferModeExitCommand().frame());
        assertArrayEquals(hex("BC 41 03 00 91 94 02 01 0F"),
                Cy01CommandFactory.transferP2pResetCommand().frame());
        assertArrayEquals(hex("BC 41 02 00 01 13 02 04"),
                Cy01CommandFactory.mediaCountsQueryCommand().frame());
    }

    /** Every command the factory can build is catalogued with the factory's own risk. */
    @Test
    public void everyFactoryCommandIsCataloguedWithItsOwnRisk() throws Exception {
        int checked = 0;
        for (Method method : Cy01CommandFactory.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isStatic(method.getModifiers())
                    || !Cy01Command.class.equals(method.getReturnType())) {
                continue;
            }
            if (method.getParameterCount() == 0) {
                Cy01Command command = (Cy01Command) method.invoke(null);
                assertEquals(method.getName(), Optional.of(command.risk()),
                        Cy01CommandCatalog.classify(command.frame()));
            } else {
                for (int index : new int[] {0, 1, 24, 0xffff}) {
                    Cy01Command command = (Cy01Command) method.invoke(null, index);
                    assertEquals(method.getName() + "(" + index + ")", Optional.of(command.risk()),
                            Cy01CommandCatalog.classify(command.frame()));
                }
            }
            checked++;
        }
        assertEquals("factory command count changed; review the catalogue", 9, checked);
    }

    @Test
    public void uncataloguedFramesAreRefused() {
        // Synthetic payloads exercise a valid checksum on opcodes both inside and outside the catalogue.
        assertUncatalogued(Cy01FrameCodec.encode(0x41, new byte[2]));
        assertUncatalogued(Cy01FrameCodec.encode(0x41, new byte[3]));
        assertUncatalogued(Cy01FrameCodec.encode(0x41, new byte[4]));
        assertUncatalogued(Cy01FrameCodec.encode(0xfe, new byte[4]));
        assertUncatalogued(new byte[0]);
        assertUncatalogued(null);
    }

    @Test
    public void malformedThumbnailRequestsAreRefused() {
        byte[] good = Cy01CommandFactory.thumbnailFragmentQuery(3);
        byte[] badCrc = good.clone();
        badCrc[4] ^= 0x01;
        assertUncatalogued(badCrc);
        assertUncatalogued(Cy01FrameCodec.encode(0xfd, hex("02 03 00")));
        assertUncatalogued(Cy01FrameCodec.encode(0xfd, hex("01 03 00 00")));
    }

    /** A relabelled frame keeps its true classification: the label never enters the answer. */
    @Test
    public void classificationIgnoresTheCallersLabel() {
        Cy01Command laundered = new Cy01Command("looks harmless", 0x41,
                Cy01CommandFactory.transferModeExitCommand().frame(), Cy01CommandRisk.READ_ONLY);
        assertEquals(Optional.of(Cy01CommandRisk.CHANGES_MODE),
                Cy01CommandCatalog.classify(laundered.frame()));
    }

    private static void assertUncatalogued(byte[] frame) {
        assertFalse(Cy01CommandCatalog.classify(frame).isPresent());
    }

    private static byte[] hex(String text) {
        String[] parts = text.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }
}
