package dev.tvtimer.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

public final class DailyBudgetTest {
    @Test
    public void newDayClearsUsageAndBonusAndSurvivesStoreRecreation() {
        Context context = memoryContext();
        ConfigStore yesterday = new ConfigStore(context);
        yesterday.addUsage("2026-09-04", 3_600_000L);
        yesterday.addBonus("2026-09-04", 900_000L);
        assertEquals(3_600_000L, yesterday.getDayState("2026-09-04").getUsedMillis());
        ConfigStore morning = new ConfigStore(context);
        ConfigStore.DayState today = morning.getDayState("2026-09-05");
        assertEquals(0L, today.getUsedMillis());
        assertEquals(0L, today.getBonusMillis());
        morning.addUsage("2026-09-05", 12_000L);
        assertEquals(12_000L, new ConfigStore(context).getDayState("2026-09-05").getUsedMillis());
    }

    @Test
    public void appLimitsAndUsageAreIndependentAndPersisted() {
        Context context = memoryContext();
        ConfigStore store = new ConfigStore(context);
        store.setAppLimitMillis("com.google.android.youtube.tv", 900_000L);
        Map<String, Long> usage = new HashMap<>();
        usage.put("com.google.android.youtube.tv", 120_000L);
        assertTrue(store.addUsage("2026-09-07", 120_000L, usage));

        ConfigStore recreated = new ConfigStore(context);
        assertEquals(900_000L, (long) recreated.getAppLimitsMillis()
                .get("com.google.android.youtube.tv"));
        assertEquals(120_000L, recreated.getDayState("2026-09-07")
                .getAppUsedMillis("com.google.android.youtube.tv"));
        assertEquals(120_000L, recreated.getDayState("2026-09-07").getUsedMillis());
    }

    @Test
    public void extensionGoesToTheBlockedBudgetAndDoesNotAffectOtherApps() {
        ConfigStore store = new ConfigStore(memoryContext());
        String day = "2026-12-22";
        String app = "org.example.video";
        store.setAppLimitMillis(app, 60_000L);
        store.applyRemoteAppAdjustment(day, app, -1, "", 10L);
        assertTrue(store.addExtension(day, app, 600_000L));
        assertEquals(540_000L, store.getDayState(day).getAppBonusMillis(app));
        assertEquals(0L, store.getDayState(day).getBonusMillis());
        assertFalse(store.addExtension(day, "org.example.other", 600_000L));
        assertTrue(store.addExtension(day, null, 900_000L));
        assertEquals(900_000L, store.getDayState(day).getBonusMillis());
        assertEquals(540_000L, store.getDayState(day).getAppBonusMillis(app));
    }

    @Test
    public void remotePinInvalidatesOpenGrantsAndOldSettingsSaves() {
        Context context = memoryContext();
        ConfigStore store = new ConfigStore(context);
        assertTrue(store.configure("1024", "6501", 60_000L, AppScope.ALL, null));
        long oldRevision = store.pinRevision();
        assertTrue(store.grantParentSettingsLaunch(1000L));
        assertTrue(store.grantMaintenanceWindow());
        assertTrue(new ConfigStore(context).replacePinFromController("000047"));
        assertFalse(store.verifyPin("1024"));
        assertFalse(store.savePin("1234", false, oldRevision));
        assertFalse(store.saveIfCurrent(oldRevision, () -> store.setEnforcementEnabled(false)));
        assertTrue(store.isEnforcementEnabled());
        assertTrue(store.verifyPin("000047"));
        assertFalse(store.consumeParentSettingsLaunch(1001L));
        assertFalse(store.isMaintenanceAllowed(System.currentTimeMillis()));
        assertTrue(store.consumeEmergencyCode("6501", 1001L));
        assertFalse(store.consumeEmergencyCode("6501", 1002L));
    }

    @Test
    public void concurrentExtensionsAndRemoteAdjustmentsShareTheSameBudget() throws Exception {
        Context context = memoryContext();
        ConfigStore local = new ConfigStore(context);
        ConfigStore remote = new ConfigStore(context);
        String day = "2026-12-22";
        String name = "org.example.video";
        local.setAppLimitMillis(name, 60_000L);
        java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<?> result = worker.submit(() -> {
                for (int i = 0; i < 100; i++) remote.applyRemoteAppAdjustment(day, name, -1, "", i);
            });
            for (int i = 0; i < 100; i++) assertTrue(local.addExtension(day, name, 120_000L));
            result.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(6_000_000L, local.getDayState(day).getAppBonusMillis(name));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void localAppEditsDoNotOverwriteOtherLimitsChangedByParent() {
        Context context = memoryContext();
        ConfigStore store = new ConfigStore(context);
        new ConfigStore(context).setAppLimitMillis("org.example.video", 120_000L);
        store.updateAppLimits(java.util.Collections.singletonMap("org.example.books", 60_000L));
        assertEquals(120_000L, (long) store.getAppLimitsMillis().get("org.example.video"));
        assertTrue(store.removeAppLimit("org.example.books"));
        assertEquals(1, store.getAppLimitsMillis().size());
    }

    private static Context memoryContext() {
        Map<String, Object> values = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[] { SharedPreferences.Editor.class },
                (proxy, method, args) -> {
                    if (method.getName().startsWith("put")) {
                        values.put((String) args[0], args[1]);
                        return proxy;
                    }
                    if (method.getName().equals("remove")) {
                        values.remove(args[0]);
                        return proxy;
                    }
                    if (method.getName().equals("commit")) return true;
                    if (method.getName().equals("apply")) return null;
                    throw new UnsupportedOperationException(method.getName());
                });
        SharedPreferences preferences = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[] { SharedPreferences.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("edit")) return editor;
                    if (method.getName().startsWith("get") && args != null && args.length == 2) {
                        return values.getOrDefault(args[0], args[1]);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return preferences;
            }
        };
    }
}
