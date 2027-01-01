package dev.tvtimer.controller;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

final class AdbDiscovery {
    interface Listener {
        void onEndpoint(DeviceEndpoint endpoint);

        void onFinished();
    }

    private static final String ADB_TCP = "_adb._tcp";
    private static final String ADB_TLS_CONNECT = "_adb-tls-connect._tcp";
    private static final String ADB_TLS_PAIRING = "_adb-tls-pairing._tcp";
    static final long RESTART_INTERVAL_MS = 6_000;
    static final long RESOLUTION_GRACE_MS = 3_000;

    private final NsdManager nsdManager;
    private final WifiManager.MulticastLock multicastLock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Handler registrationHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final List<DiscoveryListener> discoveryListeners = new ArrayList<>();
    private final Queue<PendingResolution> pendingResolutions = new ArrayDeque<>();
    private volatile boolean stopped;
    private boolean closing;
    private PendingResolution activeResolution;
    private long resolutionGeneration;

    AdbDiscovery(Context context, Listener listener) {
        nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        WifiManager wifiManager = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        multicastLock = wifiManager == null ? null
                : wifiManager.createMulticastLock("android-screen-timer-adb-discovery");
        if (multicastLock != null) {
            multicastLock.setReferenceCounted(false);
        }
        this.listener = listener;
    }

    void start(long durationMs) {
        stopped = false;
        closing = false;
        if (multicastLock != null && !multicastLock.isHeld()) {
            try {
                multicastLock.acquire();
                ControllerLog.info("NSD", "Wi-Fi multicast lock acquired");
            } catch (RuntimeException exception) {
                ControllerLog.warning("NSD", "Unable to acquire Wi-Fi multicast lock", exception);
            }
        }
        ControllerLog.info("NSD", "Discovery started durationMs=" + durationMs
                + " types=" + ADB_TCP + "," + ADB_TLS_CONNECT + "," + ADB_TLS_PAIRING);
        registerAll();
        scheduleRestart(durationMs);
        handler.postDelayed(this::finishScanning, durationMs);
    }

    static boolean shouldRestart(long elapsedMs, long durationMs) {
        return elapsedMs > 0 && elapsedMs < durationMs;
    }

    private void registerAll() {
        discover(ADB_TCP, false, true);
        discover(ADB_TLS_CONNECT, false, true);
        discover(ADB_TLS_PAIRING, true, false);
    }

    private void scheduleRestart(long remainingMs) {
        if (!shouldRestart(RESTART_INTERVAL_MS, remainingMs)) return;
        handler.postDelayed(() -> {
            if (stopped || closing) return;
            retireListeners();
            registerAll();
            scheduleRestart(remainingMs - RESTART_INTERVAL_MS);
        }, RESTART_INTERVAL_MS);
    }

    private void finishScanning() {
        if (stopped) return;
        closing = true;
        retireListeners();
        // Allow already delivered service and resolution callbacks to reach the main queue.
        handler.postDelayed(this::stop, RESOLUTION_GRACE_MS);
    }

    void stop() {
        if (stopped) {
            ControllerLog.info("NSD", "Stop ignored because discovery is already stopped");
            return;
        }
        ControllerLog.info("NSD", "Stopping discovery listeners=" + discoveryListeners.size());
        stopped = true;
        // The separate registration handler still unregisters a late onDiscoveryStarted.
        handler.removeCallbacksAndMessages(null);
        retireListeners();
        pendingResolutions.clear();
        activeResolution = null;
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
                ControllerLog.info("NSD", "Wi-Fi multicast lock released");
            } catch (RuntimeException exception) {
                ControllerLog.warning("NSD", "Unable to release Wi-Fi multicast lock", exception);
            }
        }
        dispatchFinished();
        ControllerLog.info("NSD", "Discovery stopped");
    }

    private void retireListeners() {
        for (DiscoveryListener discovery : discoveryListeners) {
            discovery.retired = true;
            if (discovery.started) stopListener(discovery);
        }
        discoveryListeners.clear();
    }

    private void stopListener(DiscoveryListener discovery) {
        try {
            nsdManager.stopServiceDiscovery(discovery);
        } catch (RuntimeException exception) {
            ControllerLog.warning("NSD", "stopServiceDiscovery failed type="
                    + discovery.type, exception);
        }
    }

    private void discover(String type, boolean pairing, boolean connection) {
        DiscoveryListener discovery = new DiscoveryListener(type, pairing, connection);
        discoveryListeners.add(discovery);
        try {
            ControllerLog.info("NSD", "discoverServices request type=" + type);
            nsdManager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (RuntimeException exception) {
            ControllerLog.error("NSD", "discoverServices threw type=" + type, exception);
            // The manual address and legacy scan remain available.
        }
    }

    private void enqueue(NsdServiceInfo info, boolean pairing, boolean connection) {
        if (stopped) return;
        ControllerLog.info("NSD", "Service queued name=" + info.getServiceName()
                + " type=" + info.getServiceType() + " pairing=" + pairing
                + " connection=" + connection);
        pendingResolutions.add(new PendingResolution(info, pairing, connection));
        resolveNext();
    }

    private void resolveNext() {
        // All queue mutations and delivery run on the main looper.
        if (stopped || activeResolution != null) return;
        PendingResolution pending = pendingResolutions.poll();
        if (pending == null) return;
        activeResolution = pending;
        long generation = ++resolutionGeneration;
        handler.postDelayed(() -> {
            if (generation == resolutionGeneration) finishResolution(pending);
        }, RESOLUTION_GRACE_MS);
        try {
            nsdManager.resolveService(pending.info, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    handler.post(() -> {
                        ControllerLog.warning("NSD", "resolveService failed name="
                                + serviceInfo.getServiceName() + " errorCode=" + errorCode, null);
                        if (generation == resolutionGeneration) retryResolution(pending);
                    });
                }

                @Override
                public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    handler.post(() -> {
                        if (stopped || generation != resolutionGeneration || activeResolution != pending) return;
                        ControllerLog.info("NSD", "resolveService response name="
                                + serviceInfo.getServiceName() + " host=" + serviceInfo.getHost()
                                + " port=" + serviceInfo.getPort());
                        if (serviceInfo.getHost() != null && serviceInfo.getPort() > 0) {
                            String host = serviceInfo.getHost().getHostAddress();
                            int pairingPort = pending.pairing ? serviceInfo.getPort() : -1;
                            int connectionPort = pending.connection ? serviceInfo.getPort() : -1;
                            listener.onEndpoint(new DeviceEndpoint(
                                    host,
                                    cleanName(serviceInfo.getServiceName(), host),
                                    pairingPort,
                                    connectionPort));
                        }
                        finishResolution(pending);
                    });
                }
            });
        } catch (RuntimeException exception) {
            ControllerLog.error("NSD", "resolveService threw name="
                    + pending.info.getServiceName(), exception);
            retryResolution(pending);
        }
    }

    private void retryResolution(PendingResolution pending) {
        if (stopped || activeResolution != pending) return;
        if (pending.retries++ < 2) {
            handler.postDelayed(() -> {
                if (stopped) return;
                pendingResolutions.add(pending);
                resolveNext();
            }, 1_000);
        }
        finishResolution(pending);
    }

    private void finishResolution(PendingResolution pending) {
        if (stopped || activeResolution != pending) return;
        activeResolution = null;
        resolveNext();
    }

    private void dispatchFinished() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onFinished();
        } else {
            handler.post(listener::onFinished);
        }
    }

    private static String cleanName(String serviceName, String fallback) {
        if (serviceName == null || serviceName.isBlank()) {
            return fallback;
        }
        return serviceName.replace("adb-", "Android ");
    }

    private final class DiscoveryListener implements NsdManager.DiscoveryListener {
        final String type;
        final boolean pairing;
        final boolean connection;
        volatile boolean started;
        boolean retired;

        DiscoveryListener(String type, boolean pairing, boolean connection) {
            this.type = type;
            this.pairing = pairing;
            this.connection = connection;
        }

        @Override
        public void onDiscoveryStarted(String serviceType) {
            registrationHandler.post(() -> {
                started = true;
                ControllerLog.info("NSD", "onDiscoveryStarted type=" + serviceType);
                if (stopped || retired) stopListener(this);
            });
        }

        @Override
        public void onStartDiscoveryFailed(String serviceType, int errorCode) {
            handler.post(() -> {
                started = false;
                ControllerLog.warning("NSD", "onStartDiscoveryFailed type=" + serviceType
                        + " errorCode=" + errorCode, null);
            });
        }

        @Override
        public void onDiscoveryStopped(String serviceType) {
            handler.post(() -> {
                started = false;
                ControllerLog.info("NSD", "onDiscoveryStopped type=" + serviceType);
            });
        }

        @Override
        public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            handler.post(() -> {
                started = false;
                ControllerLog.warning("NSD", "onStopDiscoveryFailed type=" + serviceType
                        + " errorCode=" + errorCode, null);
            });
        }

        @Override
        public void onServiceFound(NsdServiceInfo serviceInfo) {
            ControllerLog.info("NSD", "onServiceFound name=" + serviceInfo.getServiceName()
                    + " type=" + serviceInfo.getServiceType());
            handler.post(() -> {
                if (!retired || closing) enqueue(serviceInfo, pairing, connection);
            });
        }

        @Override
        public void onServiceLost(NsdServiceInfo serviceInfo) {
            ControllerLog.info("NSD", "onServiceLost name=" + serviceInfo.getServiceName()
                    + " type=" + serviceInfo.getServiceType());
            // A short pairing advertisement disappearing is normal when its dialog closes.
        }
    }

    private static final class PendingResolution {
        final NsdServiceInfo info;
        final boolean pairing;
        final boolean connection;
        int retries;

        PendingResolution(NsdServiceInfo info, boolean pairing, boolean connection) {
            this.info = info;
            this.pairing = pairing;
            this.connection = connection;
        }
    }
}
