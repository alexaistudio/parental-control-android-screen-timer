package dev.tvtimer.controller;

import android.content.SharedPreferences;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class DeviceRegistry {
    private final Map<String, DeviceEndpoint> byHost = new LinkedHashMap<>();
    private final Map<String, Saved> saved = new LinkedHashMap<>();
    private SharedPreferences preferences;
    private static final String SAVED_KEY = "saved_devices_v1";

    static final class Saved {
        final String id, alias, model, host, service;
        final int port;
        final AdbClient.DeviceKind kind;
        private final boolean customAlias;

        Saved(String id, String alias, String model, AdbClient.DeviceKind kind,
              String host, int port, String service, boolean customAlias) {
            this.id = id;
            this.alias = alias;
            this.model = model;
            this.kind = kind;
            this.host = host;
            this.port = port;
            this.service = service;
            this.customAlias = customAlias;
        }

        boolean hasAddress(String address, int connectionPort) {
            return host.equals(address) && port == connectionPort;
        }

        boolean isNewLocation(DeviceEndpoint endpoint, String serviceKey) {
            return service != null && !service.isEmpty() && service.equals(serviceKey)
                    && endpoint.canConnect() && !hasAddress(endpoint.host, endpoint.connectionPort);
        }
    }

    synchronized void load(SharedPreferences prefs) {
        preferences = prefs;
        saved.clear();
        for (Saved item : decode(prefs.getString(SAVED_KEY, ""))) saved.put(item.id, item);
    }

    synchronized List<Saved> saved() { return new ArrayList<>(saved.values()); }

    synchronized Saved byId(String id) { return saved.get(id); }

    synchronized Saved byService(String service) {
        if (service == null || service.trim().isEmpty()) return null;
        for (Saved item : saved.values()) if (service.equals(item.service)) return item;
        return null;
    }

    synchronized Saved remember(String id, String model, AdbClient.DeviceKind kind,
                                String host, int port, String service) {
        if (id == null || !id.matches("[0-9a-f]{64}") || blank(model) || kind == null
                || blank(host) || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid device");
        }
        Saved previous = saved.get(id);
        String alias = previous == null ? model : previous.alias;
        // A default alias follows updated model information; custom names remain unchanged.
        if (previous != null && !previous.customAlias) alias = model;
        if (blank(service)) service = previous == null ? null : previous.service;
        Saved item = new Saved(id, alias, model, kind, host, port, service,
                previous != null && previous.customAlias);
        saved.put(id, item);
        persist();
        return item;
    }

    synchronized Saved rename(String id, String alias) {
        Saved previous = saved.get(id);
        if (previous == null) return null;
        if (alias != null && hasControls(alias)) throw new IllegalArgumentException("Invalid alias");
        String name = alias == null ? "" : alias.trim();
        if (name.length() > 40) throw new IllegalArgumentException("Invalid alias");
        boolean customAlias = !name.isEmpty();
        if (name.isEmpty()) name = previous.model;
        Saved item = new Saved(id, name, previous.model, previous.kind, previous.host,
                previous.port, previous.service, customAlias);
        saved.put(id, item);
        persist();
        return item;
    }

    synchronized boolean forget(String id) {
        if (saved.remove(id) == null) return false;
        persist();
        return true;
    }

    private void persist() {
        if (preferences != null) preferences.edit().putString(SAVED_KEY, encode(saved())).apply();
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }

    private static boolean hasControls(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) return true;
        }
        return false;
    }

    static String hex(byte[] bytes) {
        String digits = "0123456789abcdef";
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(digits.charAt((value & 255) >>> 4)).append(digits.charAt(value & 15));
        }
        return text.toString();
    }

    // Length-prefixed strings encoded as hex work on Android 23 and in local unit tests.
    static String encode(List<Saved> items) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(items.size());
            for (Saved item : items) {
                out.writeUTF(item.id);
                out.writeUTF(item.alias);
                out.writeBoolean(item.customAlias);
                out.writeUTF(item.model);
                out.writeUTF(item.kind.name());
                out.writeUTF(item.host);
                out.writeInt(item.port);
                out.writeBoolean(item.service != null);
                if (item.service != null) out.writeUTF(item.service);
            }
            return hex(bytes.toByteArray());
        } catch (IOException e) {
            throw new IllegalArgumentException("Device data too large", e);
        }
    }

    static List<Saved> decode(String value) {
        List<Saved> result = new ArrayList<>();
        if (value == null || value.isEmpty() || value.length() % 2 != 0 || value.length() > 2_000_000) return result;
        try {
            byte[] bytes = new byte[value.length() / 2];
            for (int i = 0; i < bytes.length; i++) {
                int high = Character.digit(value.charAt(i * 2), 16);
                int low = Character.digit(value.charAt(i * 2 + 1), 16);
                if (high < 0 || low < 0) return new ArrayList<>();
                bytes[i] = (byte) ((high << 4) | low);
            }
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            int count = in.readInt();
            if (count < 0 || count > 10000) return new ArrayList<>();
            DeviceRegistry parsed = new DeviceRegistry();
            for (int i = 0; i < count; i++) {
                String id = in.readUTF(), alias = in.readUTF();
                boolean customAlias = in.readBoolean();
                String model = in.readUTF();
                AdbClient.DeviceKind kind = AdbClient.DeviceKind.valueOf(in.readUTF());
                String host = in.readUTF();
                int port = in.readInt();
                String service = in.readBoolean() ? in.readUTF() : null;
                if (parsed.byId(id) != null) return new ArrayList<>();
                parsed.remember(id, model, kind, host, port, service);
                if (customAlias) {
                    if (alias.isEmpty() || !alias.equals(alias.trim())) return new ArrayList<>();
                    parsed.rename(id, alias);
                } else if (!alias.equals(model)) return new ArrayList<>();
            }
            if (in.available() != 0) return new ArrayList<>();
            return parsed.saved();
        } catch (IOException | IllegalArgumentException e) {
            return new ArrayList<>();
        }
    }

    synchronized DeviceEndpoint upsert(DeviceEndpoint endpoint) {
        DeviceEndpoint existing = byHost.get(endpoint.host);
        DeviceEndpoint merged = existing == null ? endpoint : existing.merge(endpoint);
        byHost.put(endpoint.host, merged);
        return merged;
    }

    synchronized List<DeviceEndpoint> snapshot() {
        return new ArrayList<>(byHost.values());
    }

    synchronized DeviceEndpoint find(String host) {
        return byHost.get(host);
    }

    synchronized void clear() {
        byHost.clear();
    }
}
