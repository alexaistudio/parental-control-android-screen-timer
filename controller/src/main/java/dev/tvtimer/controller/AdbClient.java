package dev.tvtimer.controller;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.AdbPairingRequiredException;

final class AdbClient {
    enum DeviceKind { TV, TABLET, PHONE, UNKNOWN }

    static final class TimerUnavailableException extends IllegalStateException {
        final boolean needsInstall;

        TimerUnavailableException(boolean needsInstall, String message) {
            super(message);
            this.needsInstall = needsInstall;
        }
    }
    static final String BLOCKER_PACKAGE = "dev.tvtimer.app";
    static final String ACCESSIBILITY_SERVICE =
            "dev.tvtimer.app/dev.tvtimer.app.LimiterAccessibilityService";
    private static final String DEVICE_ADMIN =
            "dev.tvtimer.app/dev.tvtimer.app.TimerDeviceAdminReceiver";
    private static final String ASSET_APK = "android-screen-timer.apk";
    private static final String END_MARKER = "__AST_COMMAND_DONE__";
    private static final String REMOTE_URI = "content://dev.tvtimer.app.parentcontrol";

    interface ProgressListener {
        void onProgress(int percent);

        void onWaitingForPackageManager(int elapsedSeconds);

        void onConfiguring();
    }

    private static final class ApkIdentity {
        final String versionName;
        final long versionCode;

        ApkIdentity(String versionName, long versionCode) {
            this.versionName = versionName;
            this.versionCode = versionCode;
        }
    }

    static final class InstallResult {
        final boolean accessibilityEnabled;
        final boolean deviceOwnerRequested;
        final boolean deviceOwnerEnabled;
        final boolean debuggingDisabled;
        final String deviceLabel;

        InstallResult(boolean accessibilityEnabled, boolean deviceOwnerRequested,
                      boolean deviceOwnerEnabled, boolean debuggingDisabled, String deviceLabel) {
            this.accessibilityEnabled = accessibilityEnabled;
            this.deviceOwnerRequested = deviceOwnerRequested;
            this.deviceOwnerEnabled = deviceOwnerEnabled;
            this.debuggingDisabled = debuggingDisabled;
            this.deviceLabel = deviceLabel;
        }
    }

    private final Context context;
    private final AdbConnectionManager manager;
    private String connectedHost;
    private int connectedPort = -1;
    private String connectedId;
    private boolean verifiedIdentity;
    private final String localSalt;
    private DeviceKind deviceKind = DeviceKind.UNKNOWN;

    synchronized DeviceKind deviceKind() { return deviceKind; }
    synchronized String connectedId() { return connectedId; }
    synchronized boolean hasVerifiedIdentity() { return verifiedIdentity; }

    static final class DifferentDeviceException extends IllegalStateException { }

    static String localKey(String salt, String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((salt + "\n" + value).getBytes(StandardCharsets.UTF_8));
            return DeviceRegistry.hex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    String serviceKey(DeviceEndpoint endpoint) {
        String name = endpoint == null ? null : endpoint.identityKey();
        return name == null ? null : localKey(localSalt, "service:" + name);
    }

    private String readDeviceId() throws Exception {
        // A DHCP address can be reassigned. Never log or persist the raw Android ID.
        return deviceToken(localSalt, runShell("settings get secure android_id", true));
    }

    static String deviceToken(String salt, String response) {
        String value = response == null ? "" : response.trim();
        return value.matches("(?i)[0-9a-f]{1,16}") && !value.matches("0+")
                ? localKey(salt, "device:" + value.toLowerCase(java.util.Locale.ROOT)) : null;
    }

    static boolean isPairingRequired(Throwable error) {
        for (int depth = 0; error != null && depth < 32; depth++, error = error.getCause()) {
            if (error instanceof AdbPairingRequiredException) return true;
        }
        return false;
    }

    AdbClient(Context context) {
        this.context = context.getApplicationContext();
        android.content.SharedPreferences prefs = this.context.getSharedPreferences(
                "controller_settings", Context.MODE_PRIVATE);
        String salt = prefs.getString("device_salt", null);
        if (salt == null) {
            salt = java.util.UUID.randomUUID().toString();
            prefs.edit().putString("device_salt", salt).apply();
        }
        localSalt = salt;
        manager = AdbConnectionManager.get(context);
        ControllerLog.info("ADB/Client", "Client initialized");
    }

    synchronized boolean isConnectedTo(String host, int port) {
        return manager.isConnected() && host.equals(connectedHost) && port == connectedPort;
    }

    synchronized void pair(String host, int port, String pairingCode) throws Exception {
        if (!pairingCode.matches("\\d{6}")) {
            throw new IllegalArgumentException("Pairing code must contain six digits");
        }
        long requestId = ControllerLog.request("ADB/Pair",
                "host=" + host + " port=" + port + " pairingCode=<redacted>");
        try {
            disconnect();
            ExecutorService pairingWorker = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "adb-pairing");
                thread.setDaemon(true);
                return thread;
            });
            Future<Boolean> result = pairingWorker.submit(
                    () -> manager.pair(host, port, pairingCode));
            try {
                if (!result.get(25, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The target device rejected the pairing code");
                }
            } catch (TimeoutException exception) {
                result.cancel(true);
                throw new IllegalStateException(
                        "Pairing timed out. Open a new code on the target device.", exception);
            } finally {
                pairingWorker.shutdownNow();
            }
            ControllerLog.response("ADB/Pair", requestId, "paired=true");
            ControllerLog.result("ADB/Pair", ControllerResultMessages.paired(host, port));
        } catch (Exception exception) {
            ControllerLog.failure("ADB/Pair", requestId, "Pairing failed", exception);
            ControllerLog.result("ADB/Pair",
                    ControllerResultMessages.failed("PAIR", host, port, exception));
            throw exception;
        }
    }

    synchronized String connect(String host, int port) throws Exception {
        long requestId = ControllerLog.request("ADB/Connect", "host=" + host + " port=" + port);
        try {
            disconnect();
            manager.setThrowOnUnauthorised(false);
            boolean connected = manager.connect(host, port);
            if (!connected && !manager.isConnected()) {
                // One automatic retry: some TVs need a brief pause after the first attempt.
                ControllerLog.info("ADB/Connect", "First attempt failed, retrying in 500 ms");
                Thread.sleep(500);
                connected = manager.connect(host, port);
            }
            if (!connected && !manager.isConnected()) {
                throw new IllegalStateException("ADB did not accept the connection");
            }
            connectedHost = host;
            connectedPort = port;
            String manufacturer = cleanProperty(runShell("getprop ro.product.manufacturer"));
            String model = cleanProperty(runShell("getprop ro.product.model"));
            String android = cleanProperty(runShell("getprop ro.build.version.release"));
            deviceKind = classifyDevice(runShell("getprop ro.build.characteristics; "
                    + "pm list features | grep -E '^feature:android\\.(software\\.leanback|"
                    + "hardware\\.(type\\.(television|watch|automotive)|telephony))'; "
                    + "wm size; wm density"));
            String label = (manufacturer + " " + model).trim();
            if (label.isBlank()) {
                label = host;
            }
            String result = android.isBlank() ? label : label + " · Android " + android;
            connectedId = readDeviceId();
            verifiedIdentity = connectedId != null;
            if (!verifiedIdentity) connectedId = localKey(localSalt, "address:" + host + "\n" + label);
            ControllerLog.response("ADB/Connect", requestId,
                    "connected=true device=" + result);
            ControllerLog.result("ADB/Connect",
                    ControllerResultMessages.connected(host, port, result));
            return result;
        } catch (Exception exception) {
            disconnect();
            ControllerLog.failure("ADB/Connect", requestId, "Connection failed", exception);
            ControllerLog.result("ADB/Connect",
                    ControllerResultMessages.failed("CONNECT", host, port, exception));
            throw exception;
        }
    }

    synchronized InstallResult installAndConfigure(boolean configureAccessibility,
                                                    boolean requestDeviceOwner,
                                                    boolean disableDebugging,
                                                    ProgressListener progress) throws Exception {
        if (!manager.isConnected()) {
            throw new IllegalStateException("Connect to the target device first");
        }
        long requestId = ControllerLog.request("ADB/Install",
                "accessibility=" + configureAccessibility
                        + " deviceOwner=" + requestDeviceOwner
                        + " disableWirelessDebug=" + disableDebugging);
        String targetHost = connectedHost;
        int targetPort = connectedPort;
        try {
            boolean wasInstalled = runShell("pm path " + BLOCKER_PACKAGE)
                    .contains("package:");
            File apk = materializeEmbeddedApk();
            String packageManagerResponse;
            try {
                ApkIdentity identity = readApkIdentity(apk);
                boolean canVerifyByVersion = !wasInstalled || InstalledPackageProbe.isDifferentVersion(
                        installedVersionDump(), identity.versionName, identity.versionCode);
                packageManagerResponse = installApk(apk, identity, progress, canVerifyByVersion);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                apk.delete();
            }
            ControllerLog.result("ADB/PackageManager", ControllerResultMessages.installed(
                    targetHost, targetPort, BLOCKER_PACKAGE, packageManagerResponse));
            progress.onConfiguring();

            boolean ownerEnabled = false;
            if (requestDeviceOwner) {
                String ownerOutput = runShell("dpm set-device-owner --user 0 " + DEVICE_ADMIN);
                ownerEnabled = ownerOutput.toLowerCase(java.util.Locale.ROOT).contains("success");
            }

            boolean accessibilityEnabled = !configureAccessibility;
            if (configureAccessibility) {
                try {
                    runShell("cmd appops set " + BLOCKER_PACKAGE
                            + " ACCESS_RESTRICTED_SETTINGS allow");
                    String restrictedState = runShell("cmd appops get " + BLOCKER_PACKAGE
                            + " ACCESS_RESTRICTED_SETTINGS");
                    ControllerLog.result("ADB/RestrictedSettings",
                            (restrictedState.toLowerCase(java.util.Locale.ROOT).contains("allow")
                                    ? "SUCCESS: RESTRICTED SETTINGS ALLOWED target="
                                    : "WARNING: RESTRICTED SETTINGS NOT ALLOWED target=")
                                    + targetHost + ":" + targetPort
                                    + " response=" + restrictedState);
                } catch (Exception unsupportedAppOp) {
                    ControllerLog.warning("ADB/Configure",
                            "ACCESS_RESTRICTED_SETTINGS app-op unavailable", unsupportedAppOp);
                    ControllerLog.result("ADB/RestrictedSettings",
                            "WARNING: RESTRICTED SETTINGS APP-OP UNAVAILABLE target="
                                    + targetHost + ":" + targetPort
                                    + " error=" + unsupportedAppOp.getClass().getSimpleName()
                                    + ": " + unsupportedAppOp.getMessage());
                    // This app-op does not exist on older Android versions.
                }
                String current = runShell(
                        "settings get secure enabled_accessibility_services").trim();
                String updated = AccessibilityServices.add(current, ACCESSIBILITY_SERVICE);
                runShell("settings put secure enabled_accessibility_services " + updated);
                runShell("settings put secure accessibility_enabled 1");
                String verified = runShell(
                        "settings get secure enabled_accessibility_services").trim();
                accessibilityEnabled = AccessibilityServices.contains(
                        verified, ACCESSIBILITY_SERVICE);
            }

            String packageCheck = runShell("pm list packages " + BLOCKER_PACKAGE);
            if (!packageCheck.contains("package:" + BLOCKER_PACKAGE)) {
                throw new IllegalStateException("Android did not report the installed package");
            }

            // Opening settings over a child’s video is appropriate only after the first install.
            // An in-place update preserves the current foreground app (for example, YouTube).
            if (!wasInstalled) {
                runShell("am start -n " + BLOCKER_PACKAGE + "/.MainActivity");
            }

            String manufacturer = cleanProperty(runShell("getprop ro.product.manufacturer"));
            String model = cleanProperty(runShell("getprop ro.product.model"));
            String deviceLabel = (manufacturer + " " + model).trim();

            boolean debugDisabled = false;
            if (disableDebugging) {
                String wireless = runShell("settings get global adb_wifi_enabled").trim();
                if ("1".equals(wireless)) {
                    try {
                        runShell("settings put global adb_wifi_enabled 0");
                        debugDisabled = "0".equals(
                                runShell("settings get global adb_wifi_enabled").trim());
                    } catch (Exception unverified) {
                        ControllerLog.warning("ADB/Configure",
                                "Wireless debugging state could not be verified after the request",
                                unverified);
                    }
                }
            }

            InstallResult result = new InstallResult(accessibilityEnabled, requestDeviceOwner,
                    ownerEnabled, debugDisabled, deviceLabel);
            ControllerLog.response("ADB/Install", requestId,
                    "complete=true accessibility=" + accessibilityEnabled
                            + " deviceOwner=" + ownerEnabled
                            + " wirelessDebugDisabled=" + debugDisabled
                            + " device=" + deviceLabel);
            ControllerLog.result("ADB/Install", ControllerResultMessages.setupComplete(
                    targetHost, targetPort, accessibilityEnabled, ownerEnabled, debugDisabled));
            return result;
        } catch (Exception exception) {
            ControllerLog.failure("ADB/Install", requestId, "Install or setup failed", exception);
            ControllerLog.result("ADB/Install", ControllerResultMessages.failed(
                    "INSTALL", targetHost, targetPort, exception));
            throw exception;
        }
    }

    synchronized void disconnect() {
        long requestId = ControllerLog.request("ADB/Disconnect",
                "connectedHost=" + connectedHost + " connectedPort=" + connectedPort);
        try {
            manager.disconnect();
            ControllerLog.response("ADB/Disconnect", requestId, "disconnected=true");
        } catch (Exception exception) {
            ControllerLog.failure("ADB/Disconnect", requestId,
                    "Socket already dead or disconnect failed", exception);
            // A dead socket is already disconnected for our purposes.
        }
        connectedHost = null;
        connectedPort = -1;
        connectedId = null;
        verifiedIdentity = false;
        deviceKind = DeviceKind.UNKNOWN;
    }

    static DeviceKind classifyDevice(String metadata) {
        String text = metadata == null ? "" : metadata.toLowerCase(java.util.Locale.ROOT);
        if (text.contains("feature:android.software.leanback")
                || text.contains("feature:android.hardware.type.television")
                || Pattern.compile("(?m)^(?:[^\\n]*,)?(?:tv|television)(?:,.*)?$").matcher(text).find()) {
            return DeviceKind.TV;
        }
        if (text.contains("feature:android.hardware.type.watch")
                || text.contains("feature:android.hardware.type.automotive")) return DeviceKind.UNKNOWN;
        if (Pattern.compile("(?m)^(?:[^\\n]*,)?tablet(?:,.*)?$").matcher(text).find()) {
            return DeviceKind.TABLET;
        }
        if (Pattern.compile("(?m)^(?:[^\\n]*,)?phone(?:,.*)?$").matcher(text).find()) {
            return DeviceKind.PHONE;
        }
        Matcher sizes = Pattern.compile("(?m)^(?:physical|override) size: (\\d+)x(\\d+)\\s*$").matcher(text);
        int width = 0, height = 0, density = 0;
        while (sizes.find()) {
            try { width = Integer.parseInt(sizes.group(1)); height = Integer.parseInt(sizes.group(2)); }
            catch (NumberFormatException ignored) { return DeviceKind.UNKNOWN; }
        }
        Matcher densities = Pattern.compile("(?m)^(?:physical|override) density: (\\d+)\\s*$").matcher(text);
        while (densities.find()) {
            try { density = Integer.parseInt(densities.group(1)); }
            catch (NumberFormatException ignored) { return DeviceKind.UNKNOWN; }
        }
        if (density > 0 && width > 0 && height > 0
                && Math.min(width, height) * 160L / density >= 600) return DeviceKind.TABLET;
        if (density > 0 && width > 0 && height > 0
                && Math.min(width, height) * 160L / density >= 320
                && text.contains("feature:android.hardware.telephony")) return DeviceKind.PHONE;
        return DeviceKind.UNKNOWN;
    }

    synchronized boolean isTimerInstalled() throws Exception {
        if (!manager.isConnected() || connectedHost == null || connectedPort < 1)
            throw new IllegalStateException("Connect to the target device first");
        return parsePackagePath(runShell("pm path " + BLOCKER_PACKAGE));
    }

    static boolean parsePackagePath(String response) {
        if (response == null) throw new IllegalStateException("Missing package manager response");
        String value = response.trim();
        if (value.isEmpty() || value.equals("Error: package " + BLOCKER_PACKAGE + " not found")) return false;
        if (value.matches("package:/[^\\r\\n]+(?:\\r?\\npackage:/[^\\r\\n]+)*")) return true;
        throw new IllegalStateException("Unexpected package manager response: " + value);
    }

    synchronized void changePin(String pin) throws Exception {
        validatePin(pin);
        if (!manager.isConnected() || connectedHost == null || connectedPort < 1) {
            throw new IllegalStateException("Connect to the target device first");
        }
        String challenge = runShell("content call --uri " + REMOTE_URI
                + " --method pinChallenge", true);
        String publicKey = bundleValue(challenge, "pinPublicKey");
        if (publicKey == null) {
            throw new UnsupportedOperationException("The TV does not support remote PIN changes");
        }
        if (!"true".equals(bundleValue(challenge, "ok"))) {
            throw new IllegalStateException("PIN challenge was rejected");
        }
        byte[] ciphertext;
        try {
            if (!publicKey.matches("[A-Za-z0-9_-]+") || publicKey.length() > 4096) {
                throw new IllegalArgumentException();
            }
            byte[] encodedKey = Base64.decode(publicKey, Base64.URL_SAFE | Base64.NO_WRAP);
            ciphertext = sealPin(pin, encodedKey);
        } catch (Exception exception) {
            throw new IllegalStateException("Invalid PIN challenge");
        }
        String sealed = Base64.encodeToString(ciphertext,
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        String response = runShell("content call --uri " + REMOTE_URI
                + " --method changePin --extra " + shellQuote("sealed:s:" + sealed), true);
        requirePinChanged(response);
    }

    static void validatePin(String pin) {
        if (pin == null || !pin.matches("[0-9]{4,8}")) {
            throw new IllegalArgumentException("PIN must contain 4 to 8 digits");
        }
    }

    static byte[] sealPin(String pin, byte[] encodedKey) throws Exception {
        validatePin(pin);
        java.security.PublicKey key = java.security.KeyFactory.getInstance("RSA")
                .generatePublic(new java.security.spec.X509EncodedKeySpec(encodedKey));
        if (!(key instanceof java.security.interfaces.RSAPublicKey)
                || ((java.security.interfaces.RSAPublicKey) key).getModulus().bitLength() != 2048) {
            throw new IllegalArgumentException("Invalid PIN challenge key");
        }
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance(
                "RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key,
                new javax.crypto.spec.OAEPParameterSpec("SHA-256", "MGF1",
                        java.security.spec.MGF1ParameterSpec.SHA1,
                        javax.crypto.spec.PSource.PSpecified.DEFAULT));
        return cipher.doFinal(pin.getBytes(StandardCharsets.US_ASCII));
    }

    static String bundleValue(String response, String key) {
        if (response == null) return null;
        Matcher matcher = Pattern.compile("(?:^|[\\s\\[{,])" + Pattern.quote(key)
                + "=([^,}\\]\\s]+)(?=[,}\\]\\s]|$)").matcher(response);
        return matcher.find() ? matcher.group(1) : null;
    }

    static void requirePinChanged(String response) {
        if (!"true".equals(bundleValue(response, "ok"))
                || !"true".equals(bundleValue(response, "pinChanged"))) {
            throw new IllegalStateException("TV did not confirm the PIN change");
        }
    }
    synchronized TimerState readTimerState() throws Exception {
        boolean existingConnection = manager.isConnected();
        ensureControlConnection();
        String query = "content call --uri " + REMOTE_URI + " --method state";
        String response;
        try {
            response = runShell(query);
        } catch (Exception failure) {
            // A sleeping TV can leave a stale socket. Only the read-only poll is safe to replay.
            if (!existingConnection || failure instanceof InterruptedException
                    || Thread.currentThread().isInterrupted()) throw failure;
            ensureControlConnection();
            response = runShell(query);
        }
        return parseTimerState(response);
    }

    static TimerState parseTimerState(String response) {
        String value = response == null ? "" : response.trim();
        if (value.equals("Error: Could not find provider: " + REMOTE_URI)
                || value.equals("Error: Could not find provider: dev.tvtimer.app.parentcontrol")
                || value.equals("No content provider: " + REMOTE_URI)
                || value.matches("(?s)Error while accessing provider: [^\\r\\n]*\\r?\\n"
                + "java\\.lang\\.IllegalStateException: Could not find provider: "
                + "(?:content://)?dev\\.tvtimer\\.app\\.parentcontrol"
                + "(?:\\r?\\n[ \\t]*at [^\\r\\n]+)*")
                || value.equals("Result: null")) {
            throw new TimerUnavailableException(true, "Timer provider is unavailable");
        }
        if ("false".equals(bundleValue(value, "ok"))
                && Pattern.compile("(?:^|[\\s\\[{,])error=Timer has not been configured on the TV(?=[,}\\]]|$)")
                .matcher(value).find()) {
            throw new TimerUnavailableException(false, "Timer has not been configured on the TV");
        }
        return TimerState.parse(response);
    }

    synchronized TimerState adjustTimer(int minutes, String comment) throws Exception {
        if (minutes == 0 || Math.abs((long) minutes) > 1_440L) {
            throw new IllegalArgumentException("Enter from 1 to 1440 minutes");
        }
        ensureControlConnection();
        String command = "content call --uri " + REMOTE_URI
                + " --method adjust --extra " + shellQuote("minutes:i:" + minutes);
        String safeComment = compactComment(comment);
        if (!safeComment.isEmpty()) command += " --extra " + shellQuote("comment:s:" + safeComment);
        return TimerState.parse(runShell(command));
    }

    synchronized TimerState setGlobalLimit(int minutes) throws Exception {
        return callWithMinutes("setGlobalLimit", minutes, null);
    }

    synchronized TimerState setAppLimit(String packageName, int minutes) throws Exception {
        return callWithMinutes("setAppLimit", minutes, packageName);
    }

    synchronized TimerState removeAppLimit(String packageName) throws Exception {
        ensureControlConnection();
        return TimerState.parse(runShell("content call --uri " + REMOTE_URI
                + " --method removeAppLimit --extra " + shellQuote("package:s:" + packageName)));
    }

    synchronized TimerState adjustAppBonus(String packageName, int minutes) throws Exception {
        if (minutes == 0 || Math.abs((long) minutes) > 1_440L) {
            throw new IllegalArgumentException("Enter from 1 to 1440 minutes");
        }
        ensureControlConnection();
        return TimerState.parse(runShell("content call --uri " + REMOTE_URI
                + " --method adjustAppBonus --extra " + shellQuote("minutes:i:" + minutes)
                + " --extra " + shellQuote("package:s:" + packageName)));
    }

    private TimerState callWithMinutes(String method, int minutes, String packageName) throws Exception {
        if (minutes < 1 || minutes > 1440) throw new IllegalArgumentException("Enter from 1 to 1440 minutes");
        ensureControlConnection();
        String command = "content call --uri " + REMOTE_URI + " --method " + method
                + " --extra " + shellQuote("minutes:i:" + minutes);
        if (packageName != null) command += " --extra " + shellQuote("package:s:" + packageName);
        return TimerState.parse(runShell(command));
    }

    private void ensureControlConnection() throws Exception {
        if (manager.isConnected()) return;
        if (connectedHost == null || connectedPort < 1)
            throw new IllegalStateException("TV is no longer available over Wi-Fi ADB");
        if (!verifiedIdentity) throw new DifferentDeviceException();
        boolean reconnected = manager.connect(connectedHost, connectedPort);
        if (!reconnected && !manager.isConnected()) {
            Thread.sleep(500);
            reconnected = manager.connect(connectedHost, connectedPort);
        }
        if (!reconnected && !manager.isConnected())
            throw new IllegalStateException("TV is no longer available over Wi-Fi ADB");
        if (!connectedId.equals(readDeviceId())) {
            disconnect();
            throw new DifferentDeviceException();
        }
    }

    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    /** libadb has a small OPEN-command frame on some parent phones. */
    static String compactComment(String comment) {
        if (comment == null || comment.isBlank()) return "";
        StringBuilder result = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < comment.length();) {
            int codePoint = comment.codePointAt(offset);
            String character = new String(Character.toChars(codePoint));
            int characterBytes = character.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + characterBytes > 64) break;
            result.append(character);
            bytes += characterBytes;
            offset += Character.charCount(codePoint);
        }
        return result.toString();
    }

    static final class TimerState {
        private static final Pattern LONG_VALUE = Pattern.compile(
                "(dailyLimitMillis|usedMillis|bonusMillis|remainingMillis)=(-?\\d+)"
        );
        private static final Pattern ENABLED_VALUE = Pattern.compile("enforcementEnabled=(true|false)");
        private static final Pattern APPS_VALUE = Pattern.compile("appsPayload=([^,} ]*)");
        private final long dailyLimitMillis;
        private final long usedMillis;
        private final long bonusMillis;
        private final long remainingMillis;
        private final boolean enforcementEnabled;
        private final List<AppTimerState> apps;

        private TimerState(long dailyLimitMillis, long usedMillis, long bonusMillis,
                           long remainingMillis, boolean enforcementEnabled, List<AppTimerState> apps) {
            this.dailyLimitMillis = dailyLimitMillis;
            this.usedMillis = usedMillis;
            this.bonusMillis = bonusMillis;
            this.remainingMillis = remainingMillis;
            this.enforcementEnabled = enforcementEnabled;
            this.apps = apps;
        }

        static TimerState parse(String response) {
            if (response == null || !response.contains("ok=true")) {
                throw new IllegalStateException("TV rejected the request: " + cleanProperty(response));
            }
            long daily = -1L;
            long used = -1L;
            long bonus = 0L;
            long remaining = -1L;
            Matcher matcher = LONG_VALUE.matcher(response);
            while (matcher.find()) {
                long value = Long.parseLong(matcher.group(2));
                switch (matcher.group(1)) {
                    case "dailyLimitMillis": daily = value; break;
                    case "usedMillis": used = value; break;
                    case "bonusMillis": bonus = value; break;
                    case "remainingMillis": remaining = value; break;
                    default: break;
                }
            }
            Matcher enabled = ENABLED_VALUE.matcher(response);
            if (daily < 0L || used < 0L || remaining < 0L || !enabled.find()) {
                throw new IllegalStateException("TV returned an incomplete timer state");
            }
            List<AppTimerState> apps = new ArrayList<>();
            Matcher appsMatcher = APPS_VALUE.matcher(response);
            if (appsMatcher.find() && !appsMatcher.group(1).isEmpty()) {
                String decoded = new String(Base64.decode(appsMatcher.group(1), Base64.URL_SAFE), StandardCharsets.UTF_8);
                for (String line : decoded.split("\\n")) {
                    String[] values = line.split("\\t", -1);
                    if (values.length >= 4) {
                        long appBonus = values.length >= 5 ? Long.parseLong(values[4]) : 0L;
                        apps.add(new AppTimerState(values[0], values[1],
                                Long.parseLong(values[2]), Long.parseLong(values[3]), appBonus));
                    }
                }
            }
            return new TimerState(daily, used, bonus, remaining,
                    Boolean.parseBoolean(enabled.group(1)), Collections.unmodifiableList(apps));
        }

        long getDailyLimitMillis() { return dailyLimitMillis; }
        long getRemainingMillis() { return remainingMillis; }
        long getUsedMillis() { return usedMillis; }
        long getBonusMillis() { return bonusMillis; }
        boolean isEnforcementEnabled() { return enforcementEnabled; }
        List<AppTimerState> getApps() { return apps; }
    }

    static final class AppTimerState {
        final String packageName, label;
        final long limitMillis, usedMillis, bonusMillis;
        AppTimerState(String packageName, String label, long limitMillis, long usedMillis) {
            this(packageName, label, limitMillis, usedMillis, 0L);
        }
        AppTimerState(String packageName, String label, long limitMillis, long usedMillis,
                      long bonusMillis) {
            this.packageName = packageName; this.label = label;
            this.limitMillis = limitMillis; this.usedMillis = usedMillis;
            this.bonusMillis = bonusMillis;
        }
        long getBonusMillis() { return bonusMillis; }
        @Override public String toString() {
            if (bonusMillis == 0L) return label;
            long minutes = Math.abs(bonusMillis) / 60_000L;
            return label + String.format(java.util.Locale.getDefault(), " (%s%02d:%02d)",
                    bonusMillis > 0L ? "+" : "−", minutes / 60L, minutes % 60L);
        }
    }

    private File materializeEmbeddedApk() throws Exception {
        File output = new File(context.getCacheDir(), ASSET_APK);
        try (InputStream input = context.getAssets().open(ASSET_APK);
             OutputStream file = new FileOutputStream(output, false)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                file.write(buffer, 0, read);
            }
        }
        if (output.length() <= 0) {
            throw new IllegalStateException("Embedded blocker APK is empty");
        }
        ControllerLog.info("ADB/Install", "Embedded APK materialized size=" + output.length());
        return output;
    }

    private String installedVersionDump() throws Exception {
        return runShell("dumpsys package " + BLOCKER_PACKAGE
                + " | grep -E 'versionCode=|versionName='");
    }

    private String installApk(File apk, ApkIdentity identity,
                              ProgressListener progress, boolean canVerifyByVersion) throws Exception {
        long size = apk.length();
        long requestId = ControllerLog.request("ADB/PackageManager",
                "exec:cmd package install -r -S " + size + " binary=<omitted>");
        try (AdbStream stream = manager.openStream("exec:cmd package install -r -S " + size);
             InputStream input = new java.io.FileInputStream(apk)) {
            OutputStream output = stream.openOutputStream();
            byte[] buffer = new byte[64 * 1024];
            long sent = 0;
            int lastPercent = -1;
            int lastLoggedPercent = -10;
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
                sent += read;
                int percent = (int) Math.min(100, (sent * 100L) / size);
                if (percent != lastPercent) {
                    lastPercent = percent;
                    progress.onProgress(percent);
                }
                if (percent >= lastLoggedPercent + 10 || percent == 100) {
                    lastLoggedPercent = percent;
                    ControllerLog.info("ADB/PackageManager",
                            "#" + requestId + " uploadProgress=" + percent + "% bytes="
                                    + sent + "/" + size);
                }
            }
            output.flush();
            ControllerLog.result("ADB/PackageManager",
                    "IN PROGRESS: APK UPLOADED target=" + connectedHost + ":" + connectedPort
                            + " bytes=" + size
                            + " expectedVersion=" + identity.versionName
                            + " expectedVersionCode=" + identity.versionCode
                            + "; waiting for the target Package Manager");
            progress.onWaitingForPackageManager(0);
            String response = readInstallResponse(stream, requestId, identity, progress, canVerifyByVersion);
            ControllerLog.response("ADB/PackageManager", requestId, response);
            if (!InstalledPackageProbe.isSuccess(response)) {
                throw new IllegalStateException(response.isBlank()
                        ? "Package Manager returned no installation result"
                        : response.trim());
            }
            return response.trim();
        } catch (Exception exception) {
            ControllerLog.failure("ADB/PackageManager", requestId,
                    "APK install request failed", exception);
            throw exception;
        }
    }

    private String readInstallResponse(AdbStream stream, long requestId, ApkIdentity identity,
                                       ProgressListener progress, boolean canVerifyByVersion) throws Exception {
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "adb-install-response");
            thread.setDaemon(true);
            return thread;
        });
        Future<String> future = reader.submit(() -> {
            StringBuilder output = new StringBuilder();
            InputStream input = stream.openInputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) > 0) {
                output.append(new String(buffer, 0, count, StandardCharsets.UTF_8));
                // Some OEMs send the final status line but never close the stream.
                if (buffer[count - 1] == '\n' && InstalledPackageProbe.isSuccess(output.toString())) {
                    break;
                }
            }
            return output.toString();
        });
        long startedNanos = System.nanoTime();
        long deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(120);
        try {
            while (System.nanoTime() < deadlineNanos) {
                try {
                    return future.get(3, TimeUnit.SECONDS);
                } catch (TimeoutException timeout) {
                    int elapsedSeconds = (int) TimeUnit.NANOSECONDS.toSeconds(
                            System.nanoTime() - startedNanos
                    );
                    progress.onWaitingForPackageManager(elapsedSeconds);
                    // A matching version cannot prove that a same-version reinstall succeeded.
                    if (!canVerifyByVersion) continue;
                    ControllerLog.info("ADB/PackageManager",
                            "#" + requestId + " final response still open after "
                                    + elapsedSeconds + "s; probing installed package version");
                    try {
                        String packageDump = installedVersionDump();
                        if (InstalledPackageProbe.matches(
                                packageDump,
                                identity.versionName,
                                identity.versionCode
                        )) {
                            ControllerLog.warning("ADB/PackageManager",
                                    "#" + requestId + " target kept the install response open, "
                                            + "but the requested package version is installed; "
                                            + "continuing configuration", null);
                            return "Success (verified installed version=" + identity.versionName
                                    + " versionCode=" + identity.versionCode
                                    + "; OEM Package Manager kept the response stream open)";
                        }
                    } catch (Exception probeFailure) {
                        ControllerLog.warning("ADB/PackageManager",
                                "#" + requestId + " installed-version probe failed; "
                                        + "continuing to wait for the original response",
                                probeFailure);
                    }
                } catch (ExecutionException executionException) {
                    Throwable cause = executionException.getCause();
                    if (cause instanceof Exception) {
                        throw (Exception) cause;
                    }
                    throw executionException;
                }
            }
            throw new IllegalStateException(
                    "Package Manager returned no final response for 120 seconds and the "
                            + "requested app version could not be verified"
            );
        } finally {
            future.cancel(true);
            reader.shutdownNow();
        }
    }

    private ApkIdentity readApkIdentity(File apk) {
        PackageInfo archive = context.getPackageManager().getPackageArchiveInfo(
                apk.getAbsolutePath(), 0
        );
        if (archive == null || archive.versionName == null || archive.versionName.isBlank()) {
            throw new IllegalStateException("Unable to read embedded blocker APK version");
        }
        long versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? archive.getLongVersionCode()
                : archive.versionCode;
        ControllerLog.info("ADB/Install", "Embedded APK identity package=" + BLOCKER_PACKAGE
                + " version=" + archive.versionName + " versionCode=" + versionCode);
        return new ApkIdentity(archive.versionName, versionCode);
    }

    private String runShell(String command) throws Exception {
        return runShell(command, false);
    }

    private String runShell(String command, boolean sensitive) throws Exception {
        String safeCommand = shellCommandForLog(command, sensitive);
        long requestId = ControllerLog.request("ADB/Shell", safeCommand);
        // libadb-android 3.1.1 overflows while opening destinations longer than
        // roughly 104 bytes. Open only the short interactive shell destination,
        // then write the actual command through that stream.
        try (AdbStream stream = manager.openStream("shell:sh")) {
            OutputStream output = stream.openOutputStream();
            output.write((command + "; echo " + END_MARKER + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            output.flush();
            String response = readResponse(stream, 20, TimeUnit.SECONDS, END_MARKER, sensitive);
            ShellCompletion.requireComplete(response, END_MARKER);
            String cleaned = sanitizeShellOutput(response);
            ControllerLog.response("ADB/Shell", requestId, shellResponseForLog(cleaned, sensitive));
            return cleaned;
        } catch (Exception exception) {
            try {
                manager.disconnect();
            } catch (Exception ignored) {
                // Preserve the original failure; a later operation may reconnect.
            }
            ControllerLog.failure("ADB/Shell", requestId, "Command failed",
                    sensitive ? null : exception);
            if (sensitive) {
                throw new IllegalStateException("Private ADB request failed; outcome may be unknown");
            }
            throw exception;
        }
    }

    static String shellCommandForLog(String command, boolean sensitive) {
        return sensitive || command.contains(REMOTE_URI)
                ? "<parent-control arguments redacted>" : command;
    }

    static String shellResponseForLog(String response, boolean sensitive) {
        return sensitive ? "<sensitive response redacted>" : redactBulkPayload(response);
    }

    /**
     * Removes interactive shell echoes (prompt + repeated command) from responses.
     * Some firmware echoes every written command line, which polluted device labels
     * and diagnostic entries like {@code device=daan:/ $ getprop ...}.
     */
    private static final Pattern SHELL_PROMPT_LINE = Pattern.compile(
            "^[^\\n$#]{0,64}:/[^\\n$#]*\\s*[$#]\\s?.*$");

    static String sanitizeShellOutput(String raw) {
        String cleaned = raw == null ? "" : raw;
        StringBuilder filtered = new StringBuilder(cleaned.length());
        for (String line : cleaned.split("\n", -1)) {
            String trimmed = line.replace("\r", "").trim();
            // Stop at the actual end-marker line (not the echoed command that contains it).
            if (trimmed.equals(END_MARKER)) {
                break;
            }
            if (trimmed.isEmpty() || isPromptEcho(trimmed)) {
                continue;
            }
            if (filtered.length() > 0) {
                filtered.append('\n');
            }
            filtered.append(trimmed);
        }
        return filtered.toString().trim();
    }

    private static boolean isPromptEcho(String line) {
        if (line.endsWith("$") || line.endsWith("#")) {
            return true;
        }
        return SHELL_PROMPT_LINE.matcher(line).matches();
    }

    /** The apps payload is a multi-kilobyte base64 blob; keep diagnostics readable. */
    private static final Pattern APPS_PAYLOAD = Pattern.compile("appsPayload=[A-Za-z0-9+/=\\-_]+");

    static String redactBulkPayload(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return APPS_PAYLOAD.matcher(value).replaceAll("appsPayload=<redacted>");
    }

    private static String readResponse(AdbStream stream, long timeout, TimeUnit unit,
                                       String completionMarker, boolean sensitive) throws Exception {
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "adb-response");
            thread.setDaemon(true);
            return thread;
        });
        Future<String> future = reader.submit(() -> {
            StringBuilder output = new StringBuilder();
            InputStream input = stream.openInputStream();
            byte[] buffer = new byte[4096];
            while (true) {
                int count = input.read(buffer);
                if (count <= 0) {
                    break;
                }
                output.append(new String(buffer, 0, count, StandardCharsets.UTF_8));
                if (completionMarker != null && ShellCompletion.isComplete(output.toString(), completionMarker)) {
                    break;
                }
            }
            return output.toString();
        });
        try {
            return future.get(timeout, unit);
        } catch (TimeoutException exception) {
            try {
                stream.close();
            } catch (Exception closeException) {
                ControllerLog.warning("ADB/Response",
                        "Unable to close timed-out ADB stream", sensitive ? null : closeException);
            }
            future.cancel(true);
            throw new IllegalStateException("ADB command timed out", exception);
        } finally {
            reader.shutdownNow();
        }
    }

    private static String cleanProperty(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
