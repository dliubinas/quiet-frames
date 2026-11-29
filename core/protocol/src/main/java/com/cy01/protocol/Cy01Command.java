package com.cy01.protocol;

import java.util.Arrays;
import java.util.Objects;

/**
 * A fully encoded command frame together with what it will do.
 *
 * Carrying the {@link Cy01CommandRisk} alongside the bytes lets the session
 * layer refuse anything the current capability grant does not permit, rather
 * than trusting that every caller passed the right literal.
 */
public record Cy01Command(String name, int opcode, byte[] frame, Cy01CommandRisk risk) {
    public Cy01Command {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(risk, "risk");
        Objects.requireNonNull(frame, "frame");
        if (opcode < 0 || opcode > 0xff) {
            throw new IllegalArgumentException("Opcode must fit in one byte");
        }
        frame = Arrays.copyOf(frame, frame.length);
    }

    @Override
    public byte[] frame() {
        return Arrays.copyOf(frame, frame.length);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Cy01Command that)) {
            return false;
        }
        return opcode == that.opcode
                && name.equals(that.name)
                && risk == that.risk
                && Arrays.equals(frame, that.frame);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(name, opcode, risk) + Arrays.hashCode(frame);
    }

    @Override
    public String toString() {
        return "Cy01Command[" + name + ", opcode=0x"
                + String.format("%02X", opcode) + ", risk=" + risk + "]";
    }
}
