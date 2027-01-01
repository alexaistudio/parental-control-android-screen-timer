package dev.tvtimer.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public class DeviceRegistryTest {
    private static final String ID_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ID_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @Test
    public void savedDevicesKeepIdentityThroughAddressChanges() {
        DeviceRegistry registry = new DeviceRegistry();
        registry.remember(ID_A, "TV", AdbClient.DeviceKind.TV, "192.168.1.2", 5555, "service-a");
        registry.rename(ID_A, "  Living room  ");
        registry.remember(ID_B, "Tablet", AdbClient.DeviceKind.TABLET, "192.168.1.2", 5555, null);
        DeviceRegistry.Saved changed = registry.remember(ID_A, "New TV", AdbClient.DeviceKind.TV,
                "192.168.1.3", 4444, null);
        assertEquals("Living room", changed.alias);
        assertEquals("192.168.1.3", changed.host);
        assertEquals(4444, changed.port);
        assertEquals(ID_A, registry.byService("service-a").id);
        assertNull(registry.byService("192.168.1.2"));
        assertNull(registry.byService(" "));
        assertEquals("Tablet", registry.byId(ID_B).alias);
        registry.clear();
        assertEquals(2, registry.saved().size());
        assertEquals("New TV", registry.rename(ID_A, "  ").alias);
        assertTrue(registry.forget(ID_A));
        assertFalse(registry.forget(ID_A));
        assertNull(registry.byId(ID_A));
        assertEquals(ID_B, registry.saved().get(0).id);
    }

    @Test
    public void persistenceRoundTripAndInvalidData() {
        Map<String, String> values = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("putString")) { values.put((String) args[0], (String) args[1]); return proxy; }
                    return null;
                });
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getString")) return values.getOrDefault(args[0], (String) args[1]);
                    if (method.getName().equals("edit")) return editor;
                    return null;
                });
        DeviceRegistry first = new DeviceRegistry();
        first.load(prefs);
        first.remember(ID_A, "A model with a name longer than forty characters total", AdbClient.DeviceKind.TV,
                "192.168.1.2", 5555, "service-a");
        first.remember(ID_B, "Phone", AdbClient.DeviceKind.PHONE, "192.168.1.3", 5556, null);
        first.rename(ID_B, "Phone"); // A custom name can match the old model.
        DeviceRegistry second = new DeviceRegistry();
        second.load(prefs);
        assertEquals(2, second.saved().size());
        assertEquals(first.byId(ID_A).model, second.byId(ID_A).alias);
        assertEquals("service-a", second.byId(ID_A).service);
        DeviceRegistry.Saved saved = second.byId(ID_A);
        assertTrue(saved.isNewLocation(new DeviceEndpoint("new", "TV", -1, 42000), "service-a"));
        assertFalse(saved.isNewLocation(new DeviceEndpoint("new", "TV", -1, 42000), "service-b"));
        assertFalse(saved.isNewLocation(new DeviceEndpoint("new", "TV", 42000, -1), "service-a"));
        assertFalse(saved.isNewLocation(new DeviceEndpoint(saved.host, "TV", -1, saved.port), "service-a"));
        assertEquals(AdbClient.DeviceKind.PHONE, second.byId(ID_B).kind);
        assertNull(second.byId(ID_B).service);
        second.remember(ID_B, "New phone", AdbClient.DeviceKind.PHONE, "192.168.1.4", 5557, null);
        assertEquals("Phone", second.byId(ID_B).alias);
        second.rename(ID_B, "Планшет · детская");
        assertTrue(DeviceRegistry.decode("not hex").isEmpty());
        String encoded = DeviceRegistry.encode(first.saved());
        assertTrue(DeviceRegistry.decode(encoded.substring(0, encoded.length() - 2)).isEmpty());
        assertTrue(DeviceRegistry.decode(encoded + "00").isEmpty());
        second.forget(ID_A);
        DeviceRegistry third = new DeviceRegistry();
        third.load(prefs);
        assertNull(third.byId(ID_A));
        assertEquals("Планшет · детская", third.byId(ID_B).alias);
        assertEquals(1, third.saved().size());
    }

    @Test
    public void rejectsInvalidAliasesAndDevices() {
        DeviceRegistry registry = new DeviceRegistry();
        registry.remember(ID_A, "TV", AdbClient.DeviceKind.TV, "tv", 5555, null);
        for (String invalid : new String[]{"Bad\nname", "12345678901234567890123456789012345678901"}) {
            try { registry.rename(ID_A, invalid); fail(); }
            catch (IllegalArgumentException expected) { assertEquals("TV", registry.byId(ID_A).alias); }
        }
        try { registry.remember(ID_B, "TV", AdbClient.DeviceKind.TV, "tv", 0, null); fail(); }
        catch (IllegalArgumentException expected) { assertNull(registry.byId(ID_B)); }
    }
    @Test
    public void discoveryRestartsOnlyBeforeSearchDeadline() {
        assertTrue(AdbDiscovery.shouldRestart(6_000, 30_000));
        assertTrue(AdbDiscovery.shouldRestart(24_000, 30_000));
        assertFalse(AdbDiscovery.shouldRestart(30_000, 30_000));
        assertFalse(AdbDiscovery.shouldRestart(0, 30_000));
        assertFalse(AdbDiscovery.shouldRestart(6_000, 6_000));
        assertTrue(AdbDiscovery.shouldRestart(54_000, 60_000));
        assertFalse(AdbDiscovery.shouldRestart(60_000, 60_000));
    }

    @Test
    public void wirelessPortWinsRegardlessOfDiscoveryOrderAndMayChange() {
        DeviceEndpoint legacy = new DeviceEndpoint("tv", "tv", -1, 5555);
        DeviceEndpoint tls = new DeviceEndpoint("tv", "Room", 31000, 38000);
        assertEquals(38000, tls.merge(legacy).connectionPort);
        assertEquals(38000, legacy.merge(tls).connectionPort);
        assertEquals(38001, tls.merge(new DeviceEndpoint("tv", "Room", -1, 38001)).connectionPort);
    }

    @Test
    public void combinesPairAndConnectAnnouncementsForSameHost() {
        DeviceRegistry registry = new DeviceRegistry();
        registry.upsert(new DeviceEndpoint("192.168.1.40", "Living room TV", 37123, -1));
        DeviceEndpoint result = registry.upsert(
                new DeviceEndpoint("192.168.1.40", "Living room TV", -1, 41231));

        assertEquals(37123, result.pairingPort);
        assertEquals(41231, result.connectionPort);
        assertTrue(result.canPair());
        assertTrue(result.canConnect());
        assertEquals(1, registry.snapshot().size());
    }
}
