package dev.tvtimer.app;

import android.accessibilityservice.AccessibilityService;
import android.annotation.SuppressLint;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LimiterAccessibilityService extends AccessibilityService {
    private static final String TAG = "ScreenTimerService";
    private static final long TICK_MILLIS = 1_000L;
    private static final long PERSIST_INTERVAL_MILLIS = 5_000L;
    private static final long PROTECTION_STABILITY_MILLIS = 400L;
    private static final String SYSTEM_DIALOG_REASON_KEY = "reason";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService backgroundExecutor = Executors.newSingleThreadExecutor();
    private final Runnable connector = this::initializeRuntimeSafely;
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            evaluateNow();
            handler.postDelayed(this, TICK_MILLIS);
        }
    };

    private ConfigStore store;
    private WindowManager windowManager;
    private PowerManager powerManager;
    private KeyguardManager keyguardManager;
    private AudioManager audioManager;
    private String activePackage;
    private boolean interactive;
    private boolean dreaming;
    private boolean countedDuringPreviousInterval;
    private boolean countedGlobalDuringPreviousInterval;
    private String countedPackageDuringPreviousInterval;
    private boolean connected;
    private static volatile boolean runtimeConnected;
    private boolean evaluating;
    private String evaluatedDay;
    private boolean configurationPresent;
    private boolean enforcementEnabled;
    private boolean protectedScreenActive;
    private boolean leaveSettingsAfterWake;
    private long protectionEligibleAtElapsed;
    private boolean systemSettingsProtectionEnabled = true;
    private String targetScope = AppScope.ALL;
    private Set<String> targetPackages = Collections.emptySet();
    private Map<String, Long> appLimitsMillis = Collections.emptyMap();
    private Set<String> homePackages = Collections.emptySet();
    private Set<String> launchablePackages = Collections.emptySet();
    private long dailyLimitMillis = ConfigStore.DEFAULT_LIMIT_MILLIS;
    private long lastTickElapsed = -1L;
    private long pendingUsageMillis;
    private final Map<String, Long> pendingAppUsageMillis = new HashMap<>();
    private String pendingUsageDay;
    private TextView timerView;
    private View blockerView;
    private BlockReason blockerReason;
    private int overlayFailureCount;
    private long nextOverlayAttemptElapsed;
    private BroadcastReceiver stateReceiver;
    private SharedPreferences.OnSharedPreferenceChangeListener preferenceListener;
    private int pinPromptGeneration;
    private long pendingWarningMinutes;
    private String pendingWarningDay;
    private int connectionAttempts;
    private boolean parentModeActive;
    private boolean parentModeGestureEnabled = true;
    private ModeSwitchFrameLayout blockerRoot;
    private LinearLayout blockerPanel;
    private LanguageSwitcherView blockerLanguage;
    private View adjustmentNoticeView;
    private long shownAdjustmentNoticeId;
    private Runnable dismissAdjustmentNotice;

    static boolean isRuntimeConnected() {
        return runtimeConnected;
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(AppLanguage.wrap(newBase));
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connectionAttempts = 0;
        handler.removeCallbacks(connector);
        handler.post(connector);
    }

    private void initializeRuntimeSafely() {
        if (connected) {
            return;
        }
        connectionAttempts++;
        DiagnosticLog.info(
                this,
                TAG,
                "Connection attempt " + connectionAttempts + " started"
        );
        try {
            store = new ConfigStore(this);
            if (store.isConfigured()) {
                DeviceOwnerProtection.ensureUninstallBlocked(this);
            }
            windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
            powerManager = (PowerManager) getSystemService(POWER_SERVICE);
            keyguardManager = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            homePackages = loadHomePackages();
            launchablePackages = loadLaunchablePackages();
            interactive = powerManager != null && powerManager.isInteractive();
            refreshRuntimeConfiguration();
            lastTickElapsed = SystemClock.elapsedRealtime();
            registerReceivers();
            preferenceListener = (preferences, key) -> {
                if (ConfigStore.affectsRuntimeConfiguration(key)) {
                    handler.post(() -> {
                        if (!connected) return;
                        if (ConfigStore.isRemotePinChange(key)) {
                            removeBlocker();
                        }
                        boolean parentModeGestureChanged =
                                ConfigStore.isParentModeGesturePreference(key);
                        if (ConfigStore.isLanguagePreference(key)) {
                            AppLanguage.apply(this);
                            rebuildLocalizedOverlays();
                        }
                        refreshRuntimeConfiguration();
                        if (parentModeGestureChanged) {
                            rebuildBlockerForParentModeGesture();
                        }
                        evaluateNow();
                    });
                }
            };
            store.registerListener(preferenceListener);
            connected = true;
            runtimeConnected = true;
            handler.removeCallbacks(ticker);
            handler.post(ticker);
            DiagnosticLog.info(
                    this,
                    TAG,
                    "Connected; configured=" + configurationPresent
                            + ", enforcement=" + enforcementEnabled
                );
        } catch (RuntimeException exception) {
            DiagnosticLog.error(
                    this,
                    TAG,
                    "Connection attempt " + connectionAttempts + " failed",
                    exception
            );
            cleanupRuntimeRegistrations();
            if (connectionAttempts < 3) {
                handler.postDelayed(connector, connectionAttempts * 2_000L);
            }
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !connected
                || (powerManager != null && !powerManager.isInteractive()) || dreaming) {
            return;
        }
        int type = event.getEventType();
        CharSequence packageName = event.getPackageName();
        if (packageName == null) {
            return;
        }
        String nextPackage = packageName.toString();
        CharSequence className = event.getClassName();
        String nextClass = className == null ? null : className.toString();
        if (!ForegroundEventPolicy.isScreenTransition(nextClass,
                type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) return;
        boolean ownScreen = nextPackage.equals(getPackageName());
        if (ownScreen && !MainActivity.class.getName().equals(nextClass)
                && !AppSelectionActivity.class.getName().equals(nextClass)) return;
        boolean sensitive = RemovalProtectionPolicy.isSensitiveScreen(
                nextPackage, nextClass, systemSettingsProtectionEnabled);
        if (!sensitive && !ownScreen && !ForegroundEventPolicy.shouldReplaceActivePackage(
                nextPackage, nextClass, getPackageName(), MainActivity.class.getName(), true)) return;
        boolean protectionWasActive = protectedScreenActive;
        protectedScreenActive = sensitive;
        if (protectionWasActive != protectedScreenActive) {
            if (protectedScreenActive) {
                protectionEligibleAtElapsed = SystemClock.elapsedRealtime()
                        + PROTECTION_STABILITY_MILLIS;
                DiagnosticLog.info(
                        this,
                        TAG,
                        "Sensitive screen detected; protection pending for package="
                                + nextPackage + ", class=" + nextClass
                );
                handler.postDelayed(this::evaluateNow, PROTECTION_STABILITY_MILLIS);
            } else {
                protectionEligibleAtElapsed = 0L;
                DiagnosticLog.info(
                        this,
                        TAG,
                        "Sensitive screen cleared"
                );
            }
        }
        // Account the last interval against its recorded package, but only draw for the new one.
        boolean trackable = !sensitive && (ownScreen || homePackages.contains(nextPackage)
                || targetPackages.contains(nextPackage) || appLimitsMillis.containsKey(nextPackage)
                || launchablePackages.isEmpty() || launchablePackages.contains(nextPackage));
        String foreground = trackable ? nextPackage : null;
        if (!java.util.Objects.equals(foreground, activePackage)
                || protectionWasActive != protectedScreenActive) {
            activePackage = foreground;
            if (parentModeActive && blockerReason != BlockReason.RECOVERY) removeBlocker();
            evaluateNow();
        }
    }

    @Override
    public void onInterrupt() {
        DiagnosticLog.warning(this, TAG, "Service interrupted by Android", null);
        countedDuringPreviousInterval = false;
        flushPendingUsage();
        removeAllOverlays();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        AppLanguage.apply(this);
        if (powerManager == null || !powerManager.isInteractive() || dreaming) {
            removeAllOverlays();
            return;
        }
        boolean hadTimer = timerView != null;
        BlockReason reason = blockerReason;
        boolean restoreParentMode = parentModeActive;
        long warningMinutes = pendingWarningMinutes;
        String warningDay = pendingWarningDay;
        removeTimer();
        if (reason != null) {
            removeBlocker();
            pendingWarningMinutes = warningMinutes;
            pendingWarningDay = warningDay;
            showBlocker(reason);
            if (restoreParentMode && reason != BlockReason.RECOVERY) {
                activateParentMode(reason);
            }
        } else if (hadTimer) {
            evaluateNow();
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // A task dismissal is not a request to disable the system-bound service.
        if (connected) {
            evaluateNow();
            flushPendingUsage();
            handler.removeCallbacks(ticker);
            handler.postDelayed(ticker, TICK_MILLIS);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        shutdown();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        shutdown();
        backgroundExecutor.shutdownNow();
        super.onDestroy();
    }

    private void refreshRuntimeConfiguration() {
        if (store == null) {
            configurationPresent = false;
            enforcementEnabled = false;
            targetScope = AppScope.ALL;
            targetPackages = Collections.emptySet();
            dailyLimitMillis = ConfigStore.DEFAULT_LIMIT_MILLIS;
            parentModeGestureEnabled = true;
            systemSettingsProtectionEnabled = true;
            return;
        }
        configurationPresent = store.isConfigured();
        if (!configurationPresent) {
            protectedScreenActive = false;
            protectionEligibleAtElapsed = 0L;
        }
        enforcementEnabled = store.isEnforcementEnabled();
        targetScope = store.getScope();
        targetPackages = store.getSelectedPackages();
        appLimitsMillis = store.getAppLimitsMillis();
        dailyLimitMillis = store.getDailyLimitMillis();
        parentModeGestureEnabled = store.isParentModeGestureEnabled();
        systemSettingsProtectionEnabled = store.isSystemSettingsProtectionEnabled();
    }

    private void evaluateNow() {
        if (evaluating) {
            return;
        }
        evaluating = true;
        try {
            evaluateRuntime();
        } finally {
            evaluating = false;
        }
    }

    private void evaluateRuntime() {
        if (!connected || store == null) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        String day = DayKey.localDay(System.currentTimeMillis());
        if (!day.equals(evaluatedDay)) {
            // Never write yesterday's pending usage back after initializing today's budget.
            pendingUsageMillis = 0L;
            pendingAppUsageMillis.clear();
            pendingUsageDay = day;
            countedDuringPreviousInterval = false;
            lastTickElapsed = nowElapsed;
            evaluatedDay = day;
            store.getDayState(day);
            DiagnosticLog.info(this, TAG, "Local budget day initialized: " + day);
        }
        long elapsed = LimitMath.elapsedDelta(lastTickElapsed, nowElapsed);
        if (countedDuringPreviousInterval && elapsed > 0L) {
            if (pendingUsageDay != null && !pendingUsageDay.equals(day)) {
                flushPendingUsage();
            }
            pendingUsageDay = day;
            if (countedGlobalDuringPreviousInterval) {
                pendingUsageMillis += elapsed;
            }
            if (countedPackageDuringPreviousInterval != null) {
                Long prior = pendingAppUsageMillis.get(countedPackageDuringPreviousInterval);
                long previous = prior == null ? 0L : prior;
                pendingAppUsageMillis.put(countedPackageDuringPreviousInterval,
                        previous > Long.MAX_VALUE - elapsed ? Long.MAX_VALUE : previous + elapsed);
            }
        }
        lastTickElapsed = nowElapsed;

        boolean appUsageReady = false;
        for (Long value : pendingAppUsageMillis.values()) {
            if (value != null && value >= PERSIST_INTERVAL_MILLIS) { appUsageReady = true; break; }
        }
        if (pendingUsageMillis >= PERSIST_INTERVAL_MILLIS || appUsageReady) {
            flushPendingUsage();
        }

        boolean screenActive = powerManager != null
                && powerManager.isInteractive()
                && (keyguardManager == null || !keyguardManager.isKeyguardLocked())
                && !dreaming;
        interactive = screenActive;
        if (!screenActive) {
            countedDuringPreviousInterval = false;
            removeAllOverlays();
            return;
        }
        if (screenActive && store.isRecoveryModeRequested()) {
            countedDuringPreviousInterval = false;
            showBlocker(BlockReason.RECOVERY);
            if (blockerView != null) {
                store.clearRecoveryModeRequest();
            }
            return;
        }
        if (parentModeActive && blockerView != null) {
            countedDuringPreviousInterval = false;
            return;
        }
        if (configurationPresent
                && screenActive
                && RemovalProtectionPolicy.shouldBlock(
                        protectedScreenActive,
                        nowElapsed,
                        protectionEligibleAtElapsed,
                        store.isMaintenanceAllowed(System.currentTimeMillis())
                )) {
            countedDuringPreviousInterval = false;
            showBlocker(BlockReason.REMOVAL_PROTECTION);
            return;
        }
        boolean globalTargetActive = enforcementEnabled
                && interactive
                && !homePackages.contains(activePackage)
                && AppScope.isTarget(
                        targetScope,
                        activePackage,
                        getPackageName(),
                        targetPackages
                );
        Long appLimit = appLimitsMillis.get(activePackage);
        boolean appTargetActive = enforcementEnabled && interactive && appLimit != null
                && !getPackageName().equals(activePackage) && !homePackages.contains(activePackage);
        globalTargetActive = globalTargetActive && !appTargetActive;
        boolean targetActive = globalTargetActive || appTargetActive;

        ConfigStore.DayState dayState = store.getDayState(day);
        long inMemoryUsage = day.equals(pendingUsageDay) ? pendingUsageMillis : 0L;
        long used = dayState.getUsedMillis() > Long.MAX_VALUE - inMemoryUsage
                ? Long.MAX_VALUE
                : dayState.getUsedMillis() + inMemoryUsage;
        long globalRemaining = globalTargetActive ? LimitMath.remaining(
                dailyLimitMillis,
                dayState.getBonusMillis(),
                used
        ) : Long.MAX_VALUE;
        long storedAppUsed = dayState.getAppUsedMillis(activePackage);
        Long pendingValue = pendingAppUsageMillis.get(activePackage);
        long pendingAppUsed = pendingValue == null ? 0L : pendingValue;
        long appUsed = storedAppUsed > Long.MAX_VALUE - pendingAppUsed
                ? Long.MAX_VALUE : storedAppUsed + pendingAppUsed;
        long appRemaining = appTargetActive ? LimitMath.remaining(appLimit,
                dayState.getAppBonusMillis(activePackage), appUsed) : Long.MAX_VALUE;
        long remaining = Math.min(globalRemaining, appRemaining);

        if (!targetActive) {
            countedDuringPreviousInterval = false;
            removeAllOverlays();
            return;
        }
        if (remaining <= 0L) {
            countedDuringPreviousInterval = false;
            showBlocker(BlockReason.TIME_LIMIT);
            showRemoteAdjustmentNoticeIfNeeded();
        } else {
            long warningMinutes = globalTargetActive
                    ? store.getDueUsageWarningMinutes(day, used) : 0L;
            if (warningMinutes > 0L) {
                countedDuringPreviousInterval = false;
                showUsageWarning(warningMinutes, day);
            } else {
                countedDuringPreviousInterval = true;
                countedGlobalDuringPreviousInterval = globalTargetActive;
                countedPackageDuringPreviousInterval = activePackage;
                showTimer(remaining);
                showRemoteAdjustmentNoticeIfNeeded();
            }
        }
    }

    private void showTimer(long remainingMillis) {
        restoreBlockerVolume();
        removeBlocker();
        if (timerView == null) {
            if (!canAttemptOverlay()) {
                return;
            }
            TextView view = new TextView(this);
            view.setTextColor(Color.WHITE);
            view.setTextSize(18f);
            view.setGravity(Gravity.CENTER);
            view.setPadding(dp(14), dp(8), dp(14), dp(8));
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xcc000000);
            background.setCornerRadius(dp(8));
            view.setBackground(background);
            view.setContentDescription(getString(R.string.timer_remaining_description));

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
            );
            params.gravity = Gravity.TOP | Gravity.END;
            params.x = dp(22);
            params.y = dp(22);
            timerView = view;
            try {
                windowManager.addView(view, params);
                recordOverlaySuccess();
            } catch (RuntimeException exception) {
                if (timerView == view) {
                    timerView = null;
                }
                recordOverlayFailure("timer", exception);
                return;
            }
        }
        String countdown = LimitMath.formatCountdown(remainingMillis);
        if (!countdown.contentEquals(timerView.getText())) {
            timerView.setText(countdown);
        }
    }

    private void showUsageWarning(long warningMinutes, String day) {
        if (blockerView != null && blockerReason != BlockReason.USAGE_WARNING) {
            removeBlocker();
        }
        pendingWarningMinutes = warningMinutes;
        pendingWarningDay = day;
        showBlocker(BlockReason.USAGE_WARNING);
    }

    private void showBlocker(BlockReason reason) {
        if (!connected || powerManager == null || !powerManager.isInteractive() || dreaming) {
            return;
        }
        removeTimer();
        // addView registers a window before attachment. Never discard its ownership
        // just because the first traversal (or a configuration transition) is pending.
        if (blockerView != null && blockerReason == reason) {
            return;
        }
        if (blockerView != null) {
            removeBlocker();
        }
        if (!canAttemptOverlay()) {
            return;
        }

        ModeSwitchFrameLayout root = new ModeSwitchFrameLayout(this);
        root.setBackgroundColor(reason == BlockReason.RECOVERY ? 0xff0b3558 : Color.BLACK);
        root.setFocusable(false);
        root.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        boolean compact = getResources().getDisplayMetrics().widthPixels < dp(600);
        int panelPadding = compact ? dp(8) : dp(14);
        panel.setPadding(panelPadding, dp(8), panelPadding, dp(8));
        View initialFocus;
        if (reason == BlockReason.USAGE_WARNING) {
            initialFocus = renderUsageWarning(panel);
        } else if (reason == BlockReason.RECOVERY) {
            parentModeActive = true;
            initialFocus = renderParentActions(panel, reason);
        } else {
            initialFocus = renderChildPinPrompt(panel, reason);
        }

        ScrollView panelScroll = new ScrollView(this);
        panelScroll.setFillViewport(true);
        panelScroll.setClipToPadding(true);
        panelScroll.setPadding(0, dp(52), 0, dp(10));
        ScrollView.LayoutParams panelContentParams = new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        panelContentParams.gravity = Gravity.CENTER_VERTICAL;
        panelScroll.addView(panel, panelContentParams);
        int outerMargin = compact ? dp(16) : dp(40);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
                Math.max(
                        1,
                        Math.min(
                                dp(560),
                                getResources().getDisplayMetrics().widthPixels - (2 * outerMargin)
                        )
                ),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
        );
        root.addView(panelScroll, panelParams);

        if (reason != BlockReason.USAGE_WARNING && parentModeGestureEnabled) {
            root.setParentModeAction(() -> activateParentMode(reason));
            View parentHotspot = new View(this);
            parentHotspot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            parentHotspot.setOnClickListener(view -> root.recordSecretTap());
            FrameLayout.LayoutParams hotspotParams = new FrameLayout.LayoutParams(
                    dp(56),
                    dp(56),
                    Gravity.TOP | Gravity.START
            );
            root.addView(parentHotspot, hotspotParams);
        }

        LanguageSwitcherView languageSwitcher = new LanguageSwitcherView(this, () -> {
        });
        FrameLayout.LayoutParams languageParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END
        );
        languageParams.setMargins(0, dp(16), dp(18), 0);
        root.addView(languageSwitcher, languageParams);
        blockerLanguage = languageSwitcher;
        linkBlockerFocus(initialFocus);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE
        );
        params.gravity = Gravity.TOP | Gravity.START;
        blockerView = root;
        blockerRoot = root;
        blockerPanel = panel;
        blockerReason = reason;
        try {
            windowManager.addView(root, params);
            if (reason != BlockReason.USAGE_WARNING) {
                muteForBlocker();
            }
            if (initialFocus instanceof PinPadView) {
                PinPadView pinPad = (PinPadView) initialFocus;
                pinPad.post(pinPad::requestInitialFocus);
            } else {
                initialFocus.post(initialFocus::requestFocus);
            }
            recordOverlaySuccess();
            DiagnosticLog.info(this, TAG, "Blocker shown; reason=" + reason);
        } catch (RuntimeException exception) {
            root.cancelParentModeAction();
            removeViewSafely(root);
            if (blockerView == root) {
                blockerView = null;
                blockerRoot = null;
                blockerPanel = null;
                blockerLanguage = null;
                blockerReason = null;
                parentModeActive = false;
            }
            recordOverlayFailure("blocker", exception);
        }
    }

    private void linkBlockerFocus(View target) {
        if (target instanceof PinPadView) {
            PinPadView pad = (PinPadView) target;
            pad.setFocusUpTarget(blockerLanguage.getSelectedFocusTarget());
            target = pad.getInitialFocusTarget();
        }
        blockerLanguage.setFocusDownTarget(target);
    }

    private PinPadView renderChildPinPrompt(LinearLayout panel, BlockReason reason) {
        int generation = ++pinPromptGeneration;
        long pinRevision = store.pinRevision();
        panel.removeAllViews();
        String titleText = reason == BlockReason.TIME_LIMIT
                ? getString(R.string.time_finished_title)
                : getString(R.string.settings_protection_title);
        String instructionText = reason == BlockReason.TIME_LIMIT
                ? getString(R.string.time_finished_instruction)
                : getString(R.string.settings_protection_instruction);
        TextView title = overlayText(titleText, 24f, Color.WHITE);
        title.setGravity(Gravity.CENTER);
        panel.addView(title, wrapParams(dp(8)));
        TextView instructions = overlayText(instructionText, 16f, 0xffeeeeee);
        instructions.setGravity(Gravity.CENTER);
        panel.addView(instructions, wrapParams(dp(12)));

        final PinPadView[] holder = new PinPadView[1];
        holder[0] = new PinPadView(this, pin -> {
            holder[0].setBusy(true);
            backgroundExecutor.execute(() -> {
                boolean verified;
                try {
                    verified = store != null
                            && store.verifyAnyAccessCode(pin, System.currentTimeMillis());
                } catch (RuntimeException exception) {
                    Log.e(TAG, "Unable to verify parent code", exception);
                    verified = false;
                }
                boolean result = verified;
                handler.post(() -> {
                    if (!connected
                            || blockerView == null
                            || pinRevision != store.pinRevision()
                            || generation != pinPromptGeneration) {
                        recoverStalePinPrompt(holder[0], reason, generation);
                        return;
                    }
                    if (result) {
                        if (reason == BlockReason.REMOVAL_PROTECTION) {
                            if (store.grantMaintenanceWindow()) {
                                removeBlocker();
                                evaluateNow();
                            }
                        } else {
                            grantExtension(store.getDefaultExtensionMinutes());
                        }
                    } else {
                        holder[0].showError(getString(R.string.parent_code_invalid));
                    }
                });
            });
        });
        panel.addView(holder[0], wrapParams(0));
        if (reason == BlockReason.REMOVAL_PROTECTION) {
            Button home = overlayButton(getString(R.string.return_home));
            home.setOnClickListener(view -> leaveProtectedSettings());
            panel.addView(home, buttonParams());
        }
        holder[0].post(holder[0]::requestInitialFocus);
        return holder[0];
    }

    private void leaveProtectedSettings() {
        if (performGlobalAction(GLOBAL_ACTION_HOME)) {
            protectedScreenActive = false;
            protectionEligibleAtElapsed = 0L;
            activePackage = null;
            countedDuringPreviousInterval = false;
            removeBlocker();
            DiagnosticLog.info(this, TAG, "Left protected settings through Home");
        }
    }

    private void activateParentMode(BlockReason reason) {
        if (blockerRoot == null || blockerPanel == null || reason == BlockReason.USAGE_WARNING) {
            return;
        }
        parentModeActive = true;
        blockerRoot.setBackgroundColor(0xff0b3558);
        PinPadView pinPad = renderParentPinPrompt(blockerPanel, reason);
        linkBlockerFocus(pinPad);
        pinPad.post(pinPad::requestInitialFocus);
    }

    private PinPadView renderParentPinPrompt(LinearLayout panel, BlockReason reason) {
        int generation = ++pinPromptGeneration;
        panel.removeAllViews();
        TextView title = overlayText(getString(R.string.parent_mode_title), 22f, Color.WHITE);
        title.setGravity(Gravity.CENTER);
        panel.addView(title, wrapParams(dp(6)));
        TextView instructions = overlayText(
                getString(R.string.parent_mode_instruction),
                15f,
                0xffe3f2fd
        );
        instructions.setGravity(Gravity.CENTER);
        panel.addView(instructions, wrapParams(dp(10)));

        long pinRevision = store.pinRevision();
        final PinPadView[] holder = new PinPadView[1];
        holder[0] = new PinPadView(this, pin -> {
            holder[0].setBusy(true);
            backgroundExecutor.execute(() -> {
                boolean verified = false;
                try {
                    if (store != null) {
                        verified = store.verifyAnyAccessCode(pin, System.currentTimeMillis());
                    }
                } catch (RuntimeException exception) {
                    Log.e(TAG, "Unable to verify parent PIN", exception);
                }
                boolean result = verified;
                handler.post(() -> {
                    if (!connected || blockerView == null || generation != pinPromptGeneration
                            || pinRevision != store.pinRevision()) {
                        recoverStalePinPrompt(holder[0], reason, generation);
                        return;
                    }
                    if (result) {
                        linkBlockerFocus(renderParentActions(panel, reason));
                    } else {
                        holder[0].showError(getString(R.string.parent_pin_invalid));
                    }
                });
            });
        });
        panel.addView(holder[0], wrapParams(0));
        return holder[0];
    }

    private void recoverStalePinPrompt(
            PinPadView pinPad,
            BlockReason reason,
            int generation
    ) {
        DiagnosticLog.warning(
                this,
                TAG,
                "Discarded stale PIN result; reason=" + reason
                        + ", generation=" + generation
                        + ", currentGeneration=" + pinPromptGeneration,
                null
        );
        View staleRoot = pinPad == null ? null : pinPad.getRootView();
        if (staleRoot != null
                && staleRoot != blockerView
                && staleRoot.isAttachedToWindow()) {
            removeViewSafely(staleRoot);
        }
    }

    private View renderUsageWarning(LinearLayout panel) {
        pinPromptGeneration++;
        panel.removeAllViews();
        TextView title = overlayText(getString(R.string.usage_pause_title), 24f, Color.WHITE);
        title.setGravity(Gravity.CENTER);
        panel.addView(title, wrapParams(dp(10)));

        TextView message = overlayText(
                getResources().getQuantityString(
                        R.plurals.usage_warning_message,
                        (int) pendingWarningMinutes,
                        pendingWarningMinutes
                ),
                18f,
                0xffeeeeee
        );
        message.setGravity(Gravity.CENTER);
        panel.addView(message, wrapParams(dp(20)));

        Button continueButton = overlayButton(getString(R.string.continue_yes));
        continueButton.setOnClickListener(view -> acknowledgeUsageWarning(false));
        panel.addView(continueButton, buttonParams());

        Button finishButton = overlayButton(getString(R.string.finish_no));
        finishButton.setOnClickListener(view -> acknowledgeUsageWarning(true));
        panel.addView(finishButton, buttonParams());
        return continueButton;
    }

    private void acknowledgeUsageWarning(boolean finishWatching) {
        if (pendingWarningDay == null
                || !store.acknowledgeUsageWarning(pendingWarningDay, pendingWarningMinutes)) {
            return;
        }
        removeBlocker();
        countedDuringPreviousInterval = false;
        lastTickElapsed = SystemClock.elapsedRealtime();
        if (finishWatching) {
            if (!performGlobalAction(GLOBAL_ACTION_HOME)) {
                performGlobalAction(GLOBAL_ACTION_BACK);
            }
        } else {
            evaluateNow();
        }
    }

    private View renderParentActions(LinearLayout panel, BlockReason reason) {
        pinPromptGeneration++;
        panel.removeAllViews();
        TextView title = overlayText(getString(R.string.parent_actions_title), 22f, Color.WHITE);
        title.setGravity(Gravity.CENTER);
        panel.addView(title, wrapParams(dp(18)));

        if (reason == BlockReason.REMOVAL_PROTECTION) {
            Button allow = overlayButton(getString(R.string.allow_changes_two_minutes));
            allow.setOnClickListener(view -> {
                if (store.grantMaintenanceWindow()) {
                    removeBlocker();
                    evaluateNow();
                }
            });
            panel.addView(allow, buttonParams());

            Button home = overlayButton(getString(R.string.return_home));
            home.setOnClickListener(view -> {
                protectedScreenActive = false;
                protectionEligibleAtElapsed = 0L;
                removeBlocker();
                performGlobalAction(GLOBAL_ACTION_HOME);
            });
            panel.addView(home, buttonParams());

            Button back = overlayButton(getString(R.string.back));
            back.setOnClickListener(view -> returnToChildMode(reason));
            panel.addView(back, buttonParams());
            allow.post(allow::requestFocus);
            return allow;
        }

        title.setText(R.string.extension_prompt);
        final int[] selectedIndex = new int[]{4};
        TextView valueView = overlayText(
                extensionLabel(ExtensionDurationPolicy.CHOICES_MINUTES[selectedIndex[0]]),
                26f,
                Color.WHITE
        );
        valueView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams valueParams = wrapParams(dp(6));
        panel.addView(valueView, valueParams);

        LinearLayout stepRow = new LinearLayout(this);
        stepRow.setOrientation(LinearLayout.HORIZONTAL);
        stepRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stepParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        stepParams.bottomMargin = dp(4);
        panel.addView(stepRow, stepParams);

        Button minus = overlayButton(getString(R.string.decrease_minutes));
        minus.setOnClickListener(view -> {
            selectedIndex[0] = Math.max(0, selectedIndex[0] - 1);
            valueView.setText(
                    extensionLabel(ExtensionDurationPolicy.CHOICES_MINUTES[selectedIndex[0]]));
        });
        stepRow.addView(minus, choiceButtonParams());

        Button plus = overlayButton(getString(R.string.increase_minutes));
        plus.setOnClickListener(view -> {
            selectedIndex[0] = Math.min(
                    ExtensionDurationPolicy.CHOICES_MINUTES.length - 1,
                    selectedIndex[0] + 1);
            valueView.setText(
                    extensionLabel(ExtensionDurationPolicy.CHOICES_MINUTES[selectedIndex[0]]));
        });
        stepRow.addView(plus, choiceButtonParams());

        Button firstChoice = overlayButton(getString(R.string.continue_label));
        firstChoice.setOnClickListener(view -> grantExtension(
                ExtensionDurationPolicy.CHOICES_MINUTES[selectedIndex[0]]));
        panel.addView(firstChoice, buttonParams());

        Button settings = overlayButton(getString(R.string.open_timer_settings));
        settings.setOnClickListener(view -> openParentSettings());
        panel.addView(settings, buttonParams());

        Button disable = overlayButton(getString(R.string.disable_completely));
        disable.setOnClickListener(view -> {
            flushPendingUsage();
            if (store.setEnforcementEnabled(false)) {
                countedDuringPreviousInterval = false;
                removeAllOverlays();
            }
        });
        panel.addView(disable, buttonParams());

        Button back = overlayButton(getString(R.string.back));
        back.setOnClickListener(view -> returnToChildMode(reason));
        panel.addView(back, buttonParams());
        if (firstChoice != null) {
            firstChoice.post(firstChoice::requestFocus);
        }
        return firstChoice == null ? back : firstChoice;
    }

    private void openParentSettings() {
        if (store == null || !store.grantParentSettingsLaunch(System.currentTimeMillis())) {
            return;
        }
        removeAllOverlays();
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(intent);
        } catch (RuntimeException exception) {
            DiagnosticLog.error(this, TAG, "Unable to open parent settings", exception);
        }
    }

    private void returnToChildMode(BlockReason reason) {
        if (blockerRoot == null || blockerPanel == null) {
            return;
        }
        parentModeActive = false;
        blockerRoot.setBackgroundColor(Color.BLACK);
        if (reason == BlockReason.RECOVERY) {
            removeBlocker();
            evaluateNow();
            return;
        }
        PinPadView pinPad = renderChildPinPrompt(blockerPanel, reason);
        linkBlockerFocus(pinPad);
        pinPad.post(pinPad::requestInitialFocus);
    }

    private void grantExtension(int minutes) {
        flushPendingUsage();
        String day = DayKey.localDay(System.currentTimeMillis());
        String limitedPackage = appLimitsMillis.containsKey(activePackage) ? activePackage : null;
        if (store.addExtension(day, limitedPackage, ExtensionDurationPolicy.toMillis(minutes))) {
            removeBlocker();
            countedDuringPreviousInterval = false;
            lastTickElapsed = SystemClock.elapsedRealtime();
            evaluateNow();
        }
    }

    private String extensionLabel(int minutes) {
        if (minutes == 60) {
            return getString(R.string.one_hour);
        }
        if (minutes == 90) {
            return getString(R.string.ninety_minutes);
        }
        if (minutes == 120) {
            return getString(R.string.two_hours);
        }
        return getResources().getQuantityString(
                        R.plurals.minutes_label,
                        minutes,
                        minutes
                );
    }

    private void rebuildLocalizedOverlays() {
        if (timerView != null) {
            timerView.setContentDescription(getString(R.string.timer_remaining_description));
        }
        BlockReason reason = blockerReason;
        if (reason == null) {
            return;
        }
        long warningMinutes = pendingWarningMinutes;
        String warningDay = pendingWarningDay;
        boolean restoreParentMode = parentModeActive;
        removeBlocker();
        pendingWarningMinutes = warningMinutes;
        pendingWarningDay = warningDay;
        showBlocker(reason);
        if (restoreParentMode && reason != BlockReason.RECOVERY) {
            activateParentMode(reason);
        }
    }

    private void rebuildBlockerForParentModeGesture() {
        BlockReason reason = blockerReason;
        if (reason == null) {
            return;
        }
        long warningMinutes = pendingWarningMinutes;
        String warningDay = pendingWarningDay;
        removeBlocker();
        pendingWarningMinutes = warningMinutes;
        pendingWarningDay = warningDay;
        showBlocker(reason);
    }

    private void registerReceivers() {
        stateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                String systemDialogReason = Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(action)
                        ? intent.getStringExtra(SYSTEM_DIALOG_REASON_KEY)
                        : null;
                if (Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(action)) {
                    DiagnosticLog.info(
                            LimiterAccessibilityService.this,
                            TAG,
                            "System dialogs closed; reason=" + systemDialogReason
                    );
                }
                if (Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(action)
                        && RemovalProtectionPolicy.isHomeNavigationReason(systemDialogReason)
                        && (protectedScreenActive || blockerReason == BlockReason.TIME_LIMIT)) {
                    DiagnosticLog.info(
                            LimiterAccessibilityService.this,
                            TAG,
                            "System navigation closed the protected screen"
                    );
                    protectedScreenActive = false;
                    activePackage = null;
                    protectionEligibleAtElapsed = 0L;
                    countedDuringPreviousInterval = false;
                    lastTickElapsed = SystemClock.elapsedRealtime();
                    removeAllOverlays();
                    return;
                }
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    DiagnosticLog.info(LimiterAccessibilityService.this, TAG, "Screen off; clearing window state");
                    interactive = false;
                    leaveSettingsAfterWake |= protectedScreenActive;
                    protectedScreenActive = false;
                    protectionEligibleAtElapsed = 0L;
                    countedDuringPreviousInterval = false;
                    flushPendingUsage();
                    removeAllOverlays();
                } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    DiagnosticLog.info(LimiterAccessibilityService.this, TAG, "Screen on; re-evaluating budget");
                    interactive = true;
                    leaveSettingsAfterWakeIfNeeded();
                    lastTickElapsed = SystemClock.elapsedRealtime();
                    evaluateNow();
                    handler.postDelayed(LimiterAccessibilityService.this::evaluateNow, 300L);
                    handler.postDelayed(LimiterAccessibilityService.this::evaluateNow, 1_500L);
                } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                    interactive = true;
                    lastTickElapsed = SystemClock.elapsedRealtime();
                    evaluateNow();
                } else if (Intent.ACTION_DREAMING_STARTED.equals(action)) {
                    dreaming = true;
                    leaveSettingsAfterWake |= protectedScreenActive;
                    protectedScreenActive = false;
                    protectionEligibleAtElapsed = 0L;
                    countedDuringPreviousInterval = false;
                    flushPendingUsage();
                    removeAllOverlays();
                } else if (Intent.ACTION_DREAMING_STOPPED.equals(action)) {
                    dreaming = false;
                    leaveSettingsAfterWakeIfNeeded();
                    lastTickElapsed = SystemClock.elapsedRealtime();
                    evaluateNow();
                }
            }
        };
        IntentFilter stateFilter = new IntentFilter();
        stateFilter.addAction(Intent.ACTION_SCREEN_ON);
        stateFilter.addAction(Intent.ACTION_SCREEN_OFF);
        stateFilter.addAction(Intent.ACTION_USER_PRESENT);
        stateFilter.addAction(Intent.ACTION_DREAMING_STARTED);
        stateFilter.addAction(Intent.ACTION_DREAMING_STOPPED);
        stateFilter.addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        registerSystemReceiver(stateReceiver, stateFilter);

    }

    private void leaveSettingsAfterWakeIfNeeded() {
        if (leaveSettingsAfterWake) {
            leaveSettingsAfterWake = false;
            // Sleeping must neither keep a stale PIN window nor grant access to Settings.
            if (performGlobalAction(GLOBAL_ACTION_HOME)) {
                activePackage = null;
                protectedScreenActive = false;
                protectionEligibleAtElapsed = 0L;
            } else {
                protectedScreenActive = true;
            }
        }
    }

    private Set<String> loadHomePackages() {
        Set<String> result = new HashSet<>();
        Intent homeIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        try {
            for (ResolveInfo info : getPackageManager().queryIntentActivities(homeIntent, 0)) {
                if (info.activityInfo != null && info.activityInfo.packageName != null) {
                    result.add(info.activityInfo.packageName);
                }
            }
        } catch (RuntimeException exception) {
            Log.w(TAG, "Unable to enumerate TV launcher packages", exception);
        }
        return result;
    }

    private Set<String> loadLaunchablePackages() {
        Set<String> result = new HashSet<>();
        collectLaunchablePackages(Intent.CATEGORY_LEANBACK_LAUNCHER, result);
        collectLaunchablePackages(Intent.CATEGORY_LAUNCHER, result);
        return result;
    }

    private void collectLaunchablePackages(String category, Set<String> destination) {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category);
        try {
            for (ResolveInfo info : getPackageManager().queryIntentActivities(intent, 0)) {
                if (info.activityInfo != null && info.activityInfo.packageName != null) {
                    destination.add(info.activityInfo.packageName);
                }
            }
        } catch (RuntimeException exception) {
            Log.w(TAG, "Unable to enumerate launchable TV applications", exception);
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerSystemReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
    }

    private void flushPendingUsage() {
        if (store != null && pendingUsageDay != null
                && (pendingUsageMillis > 0L || !pendingAppUsageMillis.isEmpty())) {
            if (!store.addUsage(pendingUsageDay, pendingUsageMillis,
                    new HashMap<>(pendingAppUsageMillis))) {
                Log.e(TAG, "Unable to persist elapsed usage");
                return;
            }
            pendingUsageMillis = 0L;
            pendingAppUsageMillis.clear();
        }
    }

    private void shutdown() {
        boolean wasConnected = connected;
        connected = false;
        runtimeConnected = false;
        handler.removeCallbacksAndMessages(null);
        flushPendingUsage();
        countedDuringPreviousInterval = false;
        removeAllOverlays();
        cleanupRuntimeRegistrations();
        if (wasConnected) {
            DiagnosticLog.info(this, TAG, "Disconnected");
        }
    }

    private void cleanupRuntimeRegistrations() {
        if (store != null && preferenceListener != null) {
            try {
                store.unregisterListener(preferenceListener);
            } catch (RuntimeException exception) {
                DiagnosticLog.warning(this, TAG, "Unable to remove settings listener", exception);
            }
        }
        preferenceListener = null;
        unregisterSafely(stateReceiver);
        stateReceiver = null;
    }

    private void unregisterSafely(BroadcastReceiver receiver) {
        if (receiver == null) {
            return;
        }
        try {
            unregisterReceiver(receiver);
        } catch (IllegalArgumentException ignored) {
            Log.w(TAG, "Receiver was already unregistered");
        }
    }

    private boolean canAttemptOverlay() {
        return windowManager != null && SystemClock.elapsedRealtime() >= nextOverlayAttemptElapsed;
    }

    private void recordOverlaySuccess() {
        overlayFailureCount = 0;
        nextOverlayAttemptElapsed = 0L;
    }

    private void recordOverlayFailure(String overlayName, RuntimeException exception) {
        overlayFailureCount = Math.min(overlayFailureCount + 1, 6);
        long delaySeconds = Math.min(60L, 1L << overlayFailureCount);
        nextOverlayAttemptElapsed = SystemClock.elapsedRealtime() + delaySeconds * 1_000L;
        Log.e(TAG, "Unable to show " + overlayName + "; retry is delayed", exception);
        DiagnosticLog.error(
                this,
                TAG,
                "Unable to show " + overlayName + "; retry delayed " + delaySeconds + " seconds",
                exception
        );
    }

    private void removeAllOverlays() {
        removeTimer();
        removeBlocker();
        removeAdjustmentNotice();
        restoreBlockerVolume();
    }

    private void removeTimer() {
        if (timerView != null) {
            View removed = timerView;
            timerView = null;
            removeViewSafely(removed);
        }
    }

    private void removeBlocker() {
        if (blockerView != null) {
            BlockReason removedReason = blockerReason;
            pinPromptGeneration++;
            View removed = blockerView;
            blockerView = null;
            if (blockerRoot != null) {
                blockerRoot.cancelParentModeAction();
            }
            blockerRoot = null;
            blockerPanel = null;
            blockerLanguage = null;
            blockerReason = null;
            parentModeActive = false;
            pendingWarningMinutes = 0L;
            pendingWarningDay = null;
            removeViewSafely(removed);
            DiagnosticLog.info(this, TAG, "Blocker removed; reason=" + removedReason);
        }
    }

    private void muteForBlocker() {
        if (audioManager == null || store == null) {
            return;
        }
        try {
            boolean newlyMuted = store.beginBlockerMute(
                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            );
            if (newlyMuted || audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            }
        } catch (RuntimeException exception) {
            DiagnosticLog.warning(this, TAG, "Unable to mute media for blocker", exception);
        }
    }

    private void restoreBlockerVolume() {
        if (audioManager == null || store == null) {
            return;
        }
        try {
            int previousVolume = store.endBlockerMute();
            if (previousVolume >= 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousVolume, 0);
            }
        } catch (RuntimeException exception) {
            DiagnosticLog.warning(this, TAG, "Unable to restore media after blocker", exception);
        }
    }

    private void showRemoteAdjustmentNoticeIfNeeded() {
        if (store == null || windowManager == null) {
            return;
        }
        ConfigStore.RemoteAdjustment adjustment = store.getRemoteAdjustment(
                System.currentTimeMillis()
        );
        if (adjustment == null || adjustment.getId() == shownAdjustmentNoticeId) {
            return;
        }
        removeAdjustmentNotice();
        int minutes = adjustment.getMinutes();
        if (minutes == 0) {
            return;
        }
        LinearLayout notice = new LinearLayout(this);
        notice.setOrientation(LinearLayout.VERTICAL);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(dp(22), dp(10), dp(22), dp(10));
        GradientDrawable background = new GradientDrawable();
        boolean penalty = minutes < 0;
        background.setColor(penalty ? 0xee7f1d1d : 0xee1b6e35);
        background.setCornerRadius(dp(10));
        notice.setBackground(background);

        TextView title = overlayText(
                (penalty ? "ШТРАФ −" : "+") + Math.abs(minutes) + " МИНУТ",
                24f,
                Color.WHITE
        );
        title.setGravity(Gravity.CENTER);
        notice.addView(title);
        if (!adjustment.getComment().isBlank()) {
            TextView comment = overlayText(adjustment.getComment(), 15f, 0xfff5f5f5);
            comment.setGravity(Gravity.CENTER);
            notice.addView(comment);
        }
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(34);
        adjustmentNoticeView = notice;
        shownAdjustmentNoticeId = adjustment.getId();
        try {
            windowManager.addView(notice, params);
            long delay = Math.max(0L, adjustment.getUntilMillis() - System.currentTimeMillis());
            dismissAdjustmentNotice = this::removeAdjustmentNotice;
            handler.postDelayed(dismissAdjustmentNotice, delay);
        } catch (RuntimeException exception) {
            if (adjustmentNoticeView == notice) {
                adjustmentNoticeView = null;
            }
            DiagnosticLog.warning(this, TAG, "Unable to show remote adjustment notice", exception);
        }
    }

    private void removeAdjustmentNotice() {
        if (dismissAdjustmentNotice != null) {
            handler.removeCallbacks(dismissAdjustmentNotice);
            dismissAdjustmentNotice = null;
        }
        if (adjustmentNoticeView != null) {
            View removed = adjustmentNoticeView;
            adjustmentNoticeView = null;
            removeViewSafely(removed);
        }
    }

    private final class ModeSwitchFrameLayout extends FrameLayout {
        private static final long PARENT_HOLD_MILLIS = 8_000L;
        private static final long TAP_WINDOW_MILLIS = 4_000L;
        private static final int REQUIRED_TAPS = 7;

        private Runnable parentModeAction;
        private Runnable pendingHold;
        private int secretTapCount;
        private long firstSecretTapElapsed;

        private ModeSwitchFrameLayout(Context context) {
            super(context);
        }

        private void setParentModeAction(Runnable action) {
            parentModeAction = action;
        }

        private void recordSecretTap() {
            long now = SystemClock.elapsedRealtime();
            if (firstSecretTapElapsed == 0L || now - firstSecretTapElapsed > TAP_WINDOW_MILLIS) {
                firstSecretTapElapsed = now;
                secretTapCount = 0;
            }
            secretTapCount++;
            if (secretTapCount >= REQUIRED_TAPS) {
                secretTapCount = 0;
                firstSecretTapElapsed = 0L;
                runParentModeAction();
            }
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            if (event.getKeyCode() != KeyEvent.KEYCODE_BACK) {
                return super.dispatchKeyEvent(event);
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                cancelParentModeAction();
                pendingHold = this::runParentModeAction;
                handler.postDelayed(pendingHold, PARENT_HOLD_MILLIS);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                boolean shortPress = pendingHold != null;
                cancelParentModeAction();
                if (shortPress && blockerReason == BlockReason.REMOVAL_PROTECTION
                        && !parentModeActive) {
                    // Back means leave Settings, never authorize changes to Settings.
                    leaveProtectedSettings();
                }
            }
            return true;
        }

        private void runParentModeAction() {
            pendingHold = null;
            if (parentModeAction != null && !parentModeActive) {
                parentModeAction.run();
            }
        }

        private void cancelParentModeAction() {
            if (pendingHold != null) {
                handler.removeCallbacks(pendingHold);
                pendingHold = null;
            }
        }
    }

    private enum BlockReason {
        TIME_LIMIT,
        REMOVAL_PROTECTION,
        USAGE_WARNING,
        RECOVERY
    }

    private void removeViewSafely(View view) {
        try {
            if (windowManager != null) {
                windowManager.removeViewImmediate(view);
            }
        } catch (IllegalArgumentException exception) {
            Log.w(TAG, "Overlay was already removed");
        }
    }

    private TextView overlayText(String text, float size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button overlayButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(14f);
        button.setMinHeight(dp(40));
        button.setSingleLine(false);
        button.setMaxLines(2);
        button.setPadding(dp(8), dp(2), dp(8), dp(2));
        button.setAllCaps(false);
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_focused},
                new int[]{android.R.attr.state_pressed},
                new int[]{}
        };
        button.setBackgroundTintList(new ColorStateList(
                states,
                new int[]{0xffffd54f, 0xffffb300, 0xff455a64}
        ));
        button.setTextColor(new ColorStateList(
                states,
                new int[]{Color.BLACK, Color.BLACK, Color.WHITE}
        ));
        button.setOnFocusChangeListener((view, hasFocus) -> {
            view.animate().scaleX(1f).scaleY(1f).setDuration(0L).start();
            view.setElevation(hasFocus ? dp(10) : dp(2));
        });
        return button;
    }

    private LinearLayout.LayoutParams wrapParams(int bottomMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.bottomMargin = bottomMargin;
        return params;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.bottomMargin = dp(6);
        return params;
    }

    private LinearLayout.LayoutParams choiceButtonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        );
        params.setMargins(dp(2), 0, dp(2), 0);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
