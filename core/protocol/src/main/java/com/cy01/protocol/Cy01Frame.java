package com.cy01.protocol;

import java.util.Arrays;

public record Cy01Frame(int command, byte[] payload) {
    public Cy01Frame {
        if (command < 0 || command > 0xff) {
            throw new IllegalArgumentException("Command must fit in one byte");
        }
        payload = Arrays.copyOf(payload, payload.length);
    }

    @Override
    public byte[] payload() {
        return Arrays.copyOf(payload, payload.length);
    }
}
