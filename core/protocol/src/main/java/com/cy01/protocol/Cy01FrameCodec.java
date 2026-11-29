package com.cy01.protocol;

import java.util.Arrays;

public final class Cy01FrameCodec {
    private static final int HEADER_SIZE = 6;
    private static final int MARKER = 0xbc;

    private Cy01FrameCodec() {}

    public static byte[] encode(int command, byte[] payload) {
        if (command < 0 || command > 0xff) {
            throw new IllegalArgumentException("Command must fit in one byte");
        }
        if (payload == null || payload.length > 0xffff) {
            throw new IllegalArgumentException("Payload must contain at most 65535 bytes");
        }
        byte[] packet = new byte[HEADER_SIZE + payload.length];
        packet[0] = (byte) MARKER;
        packet[1] = (byte) command;
        packet[2] = (byte) payload.length;
        packet[3] = (byte) (payload.length >>> 8);
        int crc = crc16Modbus(payload);
        packet[4] = (byte) crc;
        packet[5] = (byte) (crc >>> 8);
        System.arraycopy(payload, 0, packet, HEADER_SIZE, payload.length);
        return packet;
    }

    public static Cy01Frame decode(byte[] packet) {
        if (packet == null || packet.length < HEADER_SIZE) {
            throw new IllegalArgumentException("CY01 packet is shorter than its six-byte header");
        }
        if ((packet[0] & 0xff) != MARKER) {
            throw new IllegalArgumentException("CY01 packet has an invalid marker");
        }
        int payloadLength = (packet[2] & 0xff) | ((packet[3] & 0xff) << 8);
        if (packet.length != HEADER_SIZE + payloadLength) {
            throw new IllegalArgumentException("CY01 packet length does not match its header");
        }
        byte[] payload = Arrays.copyOfRange(packet, HEADER_SIZE, packet.length);
        int expectedCrc = (packet[4] & 0xff) | ((packet[5] & 0xff) << 8);
        if (crc16Modbus(payload) != expectedCrc) {
            throw new IllegalArgumentException("CY01 packet CRC does not match its payload");
        }
        return new Cy01Frame(packet[1] & 0xff, payload);
    }

    public static int crc16Modbus(byte[] payload) {
        int crc = 0xffff;
        for (byte value : payload) {
            crc ^= value & 0xff;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xa001 : crc >>> 1;
            }
        }
        return crc & 0xffff;
    }

    /** Reads the little-endian unsigned 16-bit field at {@code offset} in {@code bytes}. */
    static int littleEndianUnsignedShort(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
    }
}
