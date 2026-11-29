package com.cy01.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.Test;

public final class Cy01CommandFactoryTest {
    @Test
    public void batteryQueryMatchesCapturedRequest() {
        assertArrayEquals(hex("BC 42 02 00 01 B0 00 00"), Cy01CommandFactory.batteryQuery());
    }

    @Test
    public void deviceInfoQueryMatchesCapturedRequest() {
        assertArrayEquals(hex("BC 43 02 00 01 B0 00 00"), Cy01CommandFactory.deviceInfoQuery());
    }

    @Test
    public void mediaCountsQueryMatchesCapturedRequest() {
        assertArrayEquals(hex("BC 41 02 00 01 13 02 04"), Cy01CommandFactory.mediaCountsQuery());
    }

    @Test
    public void volumeQueryMatchesCapturedRequest() {
        assertArrayEquals(hex("BC 51 01 00 7E 80 01"), Cy01CommandFactory.volumeQuery());
    }

    @Test
    public void firstThumbnailFragmentQueryMatchesCapturedRequest() {
        assertArrayEquals(hex("BC FD 03 00 20 00 01 00 00"),
                Cy01CommandFactory.thumbnailFragmentQuery(0));
    }

    // --- Cy01Command wrappers (Wave 2 / Track A3): the four read-like queries -----------------

    @Test
    public void batteryQueryCommandIsReadOnlyAndMatchesRawQuery() {
        Cy01Command command = Cy01CommandFactory.batteryQueryCommand();
        assertEquals(Cy01CommandRisk.READ_ONLY, command.risk());
        assertEquals(0x42, command.opcode());
        assertArrayEquals(Cy01CommandFactory.batteryQuery(), command.frame());
    }

    @Test
    public void deviceInfoQueryCommandIsReadOnlyAndMatchesRawQuery() {
        Cy01Command command = Cy01CommandFactory.deviceInfoQueryCommand();
        assertEquals(Cy01CommandRisk.READ_ONLY, command.risk());
        assertEquals(0x43, command.opcode());
        assertArrayEquals(Cy01CommandFactory.deviceInfoQuery(), command.frame());
    }

    @Test
    public void mediaCountsQueryCommandIsReadOnlyAndMatchesRawQuery() {
        Cy01Command command = Cy01CommandFactory.mediaCountsQueryCommand();
        assertEquals(Cy01CommandRisk.READ_ONLY, command.risk());
        assertEquals(0x41, command.opcode());
        assertArrayEquals(Cy01CommandFactory.mediaCountsQuery(), command.frame());
    }

    @Test
    public void volumeQueryCommandIsReadOnlyAndMatchesRawQuery() {
        Cy01Command command = Cy01CommandFactory.volumeQueryCommand();
        assertEquals(Cy01CommandRisk.READ_ONLY, command.risk());
        assertEquals(0x51, command.opcode());
        assertArrayEquals(Cy01CommandFactory.volumeQuery(), command.frame());
    }

    @Test
    public void thumbnailFragmentQueryCommandIsReadOnlyAndMatchesRawQuery() {
        Cy01Command command = Cy01CommandFactory.thumbnailFragmentQueryCommand(7);
        assertEquals(Cy01CommandRisk.READ_ONLY, command.risk());
        assertEquals(0xfd, command.opcode());
        assertArrayEquals(Cy01CommandFactory.thumbnailFragmentQuery(7), command.frame());
    }

    @Test
    public void transferModeEnterCommandHasExactLiteralPayload() {
        Cy01Command command = Cy01CommandFactory.transferModeEnterCommand();
        assertEquals(Cy01CommandRisk.CHANGES_MODE, command.risk());
        assertEquals(0x41, command.opcode());
        Cy01Frame decoded = Cy01FrameCodec.decode(command.frame());
        assertEquals(0x41, decoded.command());
        assertArrayEquals(hex("02 01 04 01"), decoded.payload());
    }

    @Test
    public void transferModeExitCommandHasExactLiteralPayload() {
        Cy01Command command = Cy01CommandFactory.transferModeExitCommand();
        assertEquals(Cy01CommandRisk.CHANGES_MODE, command.risk());
        assertEquals(0x41, command.opcode());
        Cy01Frame decoded = Cy01FrameCodec.decode(command.frame());
        assertEquals(0x41, decoded.command());
        assertArrayEquals(hex("02 01 09"), decoded.payload());
    }

    /** Only the four observed transfer commands have a mode-changing risk. */
    @Test
    public void onlyTheFourD031TransferCommandsChangeMode() {
        Set<String> modeChanging = new TreeSet<>();
        for (Method method : Cy01CommandFactory.class.getDeclaredMethods()) {
            if (!isPublicStatic(method) || !Cy01Command.class.equals(method.getReturnType())) {
                continue;
            }
            try {
                Cy01Command command = (Cy01Command) (method.getParameterCount() == 0
                        ? invoke(method)
                        : invoke(method, 0));
                if (command.risk() == Cy01CommandRisk.CHANGES_MODE) {
                    modeChanging.add(method.getName());
                }
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
        assertEquals(Set.of("transferModeEnterCommand", "transferHeartbeatCommand",
                "transferModeExitCommand", "transferP2pResetCommand"), modeChanging);
    }

    /** Enumerates the entire public factory surface, including the raw query builders. */
    @Test
    public void factoryExposesOnlyItsDocumentedMethods() {
        Set<String> allowedMethodNames = Set.of(
                "batteryQuery", "deviceInfoQuery", "mediaCountsQuery", "volumeQuery",
                "thumbnailFragmentQuery",
                "batteryQueryCommand", "deviceInfoQueryCommand", "mediaCountsQueryCommand",
                "volumeQueryCommand", "thumbnailFragmentQueryCommand",
                "transferModeEnterCommand", "transferHeartbeatCommand",
                "transferModeExitCommand", "transferP2pResetCommand");
        assertEquals(allowedMethodNames, publicStaticMethodNames());
    }

    /** The scoped Wi-Fi Direct cleanup payload has one producer. */
    @Test
    public void onlyTheD031MethodProducesTheWifiResetPayload() throws ReflectiveOperationException {
        Set<String> producers = new TreeSet<>();
        for (Method method : Cy01CommandFactory.class.getDeclaredMethods()) {
            if (!isPublicStatic(method)) {
                continue;
            }
            Object result = method.getParameterCount() == 0 ? invoke(method) : invoke(method, 0);
            byte[] frame = result instanceof Cy01Command command ? command.frame() : (byte[]) result;
            if (Arrays.equals(hex("02 01 0F"), Cy01FrameCodec.decode(frame).payload())) {
                producers.add(method.getName());
            }
        }
        assertEquals(Set.of("transferP2pResetCommand"), producers);
        assertEquals(0x41, Cy01CommandFactory.transferP2pResetCommand().opcode());
    }

    @Test
    public void riskNamesRemainStableForRecordedSessions() {
        Set<String> riskNames = Arrays.stream(Cy01CommandRisk.values())
                .map(Enum::name)
                .collect(Collectors.toCollection(TreeSet::new));
        assertEquals(Set.of("READ_ONLY", "CAPTURES_FILE", "CHANGES_MODE"), riskNames);
    }

    private static Set<String> publicStaticMethodNames() {
        Set<String> names = new TreeSet<>();
        for (Method method : Cy01CommandFactory.class.getDeclaredMethods()) {
            if (isPublicStatic(method)) {
                names.add(method.getName());
            }
        }
        return names;
    }

    private static boolean isPublicStatic(Method method) {
        int modifiers = method.getModifiers();
        return Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers);
    }

    private static Object invoke(Method method, Object... args) throws ReflectiveOperationException {
        try {
            return method.invoke(null, args);
        } catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw wrapped;
        }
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
