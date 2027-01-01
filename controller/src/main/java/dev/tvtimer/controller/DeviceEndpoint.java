package dev.tvtimer.controller;

import java.util.Objects;

final class DeviceEndpoint {
    static final int UNKNOWN_PORT = -1;

    final String host;
    final String name;
    final int pairingPort;
    final int connectionPort;

    DeviceEndpoint(String host, String name, int pairingPort, int connectionPort) {
        this.host = Objects.requireNonNull(host);
        this.name = name == null || name.isBlank() ? host : name;
        this.pairingPort = pairingPort;
        this.connectionPort = connectionPort;
    }

    DeviceEndpoint merge(DeviceEndpoint other) {
        if (!host.equals(other.host)) {
            throw new IllegalArgumentException("Cannot merge different hosts");
        }
        // Prefer a stable connection advertisement over a temporary pairing name.
        String mergedName = name.equals(host) || (other.canConnect() && !other.name.equals(host))
                ? other.name : name;
        int mergedPairing = other.pairingPort > 0 ? other.pairingPort : pairingPort;
        // A late legacy probe must not replace the advertised Wireless debugging port.
        int mergedConnection = other.connectionPort > 0
                && !(other.connectionPort == 5555 && connectionPort > 0)
                ? other.connectionPort : connectionPort;
        return new DeviceEndpoint(host, mergedName, mergedPairing, mergedConnection);
    }

    boolean canPair() {
        return pairingPort > 0 && pairingPort <= 65535;
    }

    boolean canConnect() {
        return connectionPort > 0 && connectionPort <= 65535 && connectionPort != pairingPort;
    }

    boolean needsPairingFirst() {
        return canPair() && !canConnect();
    }

    boolean matchesSelection(String selectedHost, String currentHost) {
        return host.equals(selectedHost) && host.equals(currentHost);
    }

    String identityKey() {
        // Never associate a cached type with a potentially reassigned address or a pairing code.
        return canConnect() && !name.equals(host) && name.startsWith("Android ")
                && name.length() >= 16 && name.length() <= 128 ? name : null;
    }
}
