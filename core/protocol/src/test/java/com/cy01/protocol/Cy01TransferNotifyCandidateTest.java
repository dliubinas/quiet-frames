package com.cy01.protocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.lang.reflect.Method;
import java.util.Optional;
import org.junit.Test;

/** Generated addresses exercise the five-byte BLE report recorded during transfer. */
public final class Cy01TransferNotifyCandidateTest {
    @Test
    public void theAddressReportReadsFourUnsignedOctets() {
        Cy01Frame frame = new Cy01Frame(0x73, new byte[]{0x08, 10, 42, 3, (byte) 254});
        assertEquals("10.42.3.254", Cy01TransferNotifyCandidate.match(frame).orElseThrow().ipv4());
    }

    @Test
    public void theNotifyCandidateExposesNoCommandOfItsOwn() {
        for (Method method : Cy01TransferNotifyCandidate.class.getDeclaredMethods()) {
            assertFalse(method.getName(), Cy01Command.class.equals(method.getReturnType())
                    || Cy01Frame.class.equals(method.getReturnType())
                    || byte[].class.equals(method.getReturnType()));
        }
    }

    @Test
    public void anotherOpcodeIsNotATransferAddress() {
        assertEquals(Optional.empty(), Cy01TransferNotifyCandidate.match(
                new Cy01Frame(0x41, new byte[]{0x08, 10, 42, 3, 7})));
    }

    @Test
    public void anUnknownSubtypeIsNotATransferAddress() {
        Cy01Frame frame = new Cy01Frame(0x73, new byte[]{0x7f, 10, 42, 3, 7});
        assertEquals(Optional.empty(), Cy01TransferNotifyCandidate.match(frame));
        assertEquals(Cy01Event.Kind.UNKNOWN, Cy01EventDecoder.decode(frame).kind());
    }

    @Test
    public void addressesOfTheWrongLengthAreRefused() {
        assertEquals(Optional.empty(), Cy01TransferNotifyCandidate.match(
                new Cy01Frame(0x73, new byte[]{0x08, 10, 42, 3})));
        assertEquals(Optional.empty(), Cy01TransferNotifyCandidate.match(
                new Cy01Frame(0x73, new byte[]{0x08, 10, 42, 3, 7, 0})));
    }

    @Test
    public void theGeneralDecoderLeavesTheTransferAddressUnknown() {
        Cy01Frame frame = new Cy01Frame(0x73, new byte[]{0x08, 10, 42, 3, 7});
        assertEquals(Cy01Event.Kind.UNKNOWN, Cy01EventDecoder.decode(frame).kind());
    }
}
