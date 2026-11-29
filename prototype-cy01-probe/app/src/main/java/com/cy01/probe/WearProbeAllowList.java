package com.cy01.probe;

import java.util.Map;
import java.util.UUID;

/** Passive wear test subscriptions only. No characteristic-value writes are allowed. */
final class WearProbeAllowList {
    private static UUID standard(String shortId) {
        return UUID.fromString("0000" + shortId + "-0000-1000-8000-00805f9b34fb");
    }

    static final Map<UUID, UUID> CHARACTERISTIC_SERVICES = Map.of(
            standard("ae02"), standard("ae30"),
            standard("ae04"), standard("ae30"),
            standard("ae05"), standard("ae30"),
            UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
                UUID.fromString("6e40fff0-b5a3-f393-e0a9-e50e24dcca9e"),
            standard("ae3c"), standard("ae3a"),
            standard("fee3"), standard("fee1"));

    static boolean allows(UUID service, UUID characteristic) {
        return service.equals(CHARACTERISTIC_SERVICES.get(characteristic));
    }

    private WearProbeAllowList() {}
}
