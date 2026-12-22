package dev.tvtimer.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.InputFilter;
import android.view.WindowManager;
import android.view.View;
import android.widget.Button;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class MainActivity extends Activity {
    private final DeviceRegistry devices = new DeviceRegistry();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicBoolean remoteBusy = new AtomicBoolean(false);
    /** Accumulates +/- taps that arrive while a remote operation is in flight, so they are never silently lost. */
    private final AtomicInteger pendingAdjustDelta = new AtomicInteger(0);
    private final Handler remoteRefreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable remoteRefresh = new Runnable() {
        @Override
        public void run() {
            if (remotePanel != null && remotePanel.getVisibility() == View.VISIBLE) {
                refreshRemoteState(false);
                remoteRefreshHandler.postDelayed(this, 5_000L);
            }
        }
    };

    private AdbClient adbClient;
    private AdbDiscovery discovery;
    private volatile boolean destroyed;
    private int remoteGeneration;
    private int scanGeneration;
    private boolean scanActive;
    private boolean resumed;
    private String connectedLabel;
    private LinearLayout deviceList;
    private EditText hostField;
    private EditText pairPortField;
    private EditText connectPortField;
    private EditText pairCodeField;
    private Button scanButton;
    private Button pairButton;
    private Button connectButton;
    private Button installButton;
    private ProgressBar scanProgress;
    private ProgressBar installProgress;
    private TextView statusView;
    private CheckBox accessibilityCheck;
    private CheckBox deviceOwnerCheck;
    private CheckBox disableDebugCheck;
    private View remotePanel;
    private EditText remoteMinutesField;
    private EditText remoteCommentField;
    private TextView remoteRemainingView;
    private TextView remoteDetailsView;
    private EditText globalLimitField;
    private EditText appLimitField;
    private AdbClient.AppTimerState selectedApp;
    private EditText appBonusField;
    private View appLimitsPanel;
    private View manualPanel;
    private ArrayAdapter<AdbClient.AppTimerState> appsAdapter;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(ControllerLanguage.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        SystemBarInsets.apply(findViewById(R.id.rootScroll));
        adbClient = new AdbClient(this);
        bindViews();
        bindActions();
        findViewById(R.id.buttonInstallation).setVisibility(View.GONE);
        ControllerLog.info("Main/UI", "Main screen created");
    }

    private void bindViews() {
        deviceList = findViewById(R.id.deviceList);
        hostField = findViewById(R.id.editHost);
        pairPortField = findViewById(R.id.editPairPort);
        connectPortField = findViewById(R.id.editConnectPort);
        pairCodeField = findViewById(R.id.editPairCode);
        pairCodeField.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        scanButton = findViewById(R.id.buttonScan);
        pairButton = findViewById(R.id.buttonPair);
        connectButton = findViewById(R.id.buttonConnect);
        installButton = findViewById(R.id.buttonInstall);
        scanProgress = findViewById(R.id.progressScan);
        installProgress = findViewById(R.id.progressInstall);
        statusView = findViewById(R.id.textStatus);
        accessibilityCheck = findViewById(R.id.checkAccessibility);
        deviceOwnerCheck = findViewById(R.id.checkDeviceOwner);
        disableDebugCheck = findViewById(R.id.checkDisableDebug);
        remotePanel = findViewById(R.id.panelRemoteControl);
        remoteMinutesField = findViewById(R.id.editRemoteMinutes);
        remoteCommentField = findViewById(R.id.editRemoteComment);
        remoteRemainingView = findViewById(R.id.textRemoteRemaining);
        remoteDetailsView = findViewById(R.id.textRemoteDetails);
        globalLimitField = findViewById(R.id.editGlobalLimit);
        appLimitField = findViewById(R.id.editAppLimit);
        appBonusField = findViewById(R.id.editAppBonus);
        appLimitsPanel = findViewById(R.id.panelAppLimits);
        manualPanel = findViewById(R.id.panelManualConnection);
        appsAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
    }
    private void chooseApp() {
        ArrayAdapter<AdbClient.AppTimerState> choices = new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1);
        for (int i = 0; i < appsAdapter.getCount(); i++) choices.add(appsAdapter.getItem(i));
        new AlertDialog.Builder(this).setTitle(R.string.choose_app)
                .setAdapter(choices, (dialog, position) -> {
                    selectedApp = choices.getItem(position);
                    renderAppSummary();
                    ((Button) findViewById(R.id.buttonChooseApp)).setText(selectedApp.label);
                    appLimitField.setText(selectedApp.limitMillis > 0L
                            ? String.valueOf(selectedApp.limitMillis / 60_000L) : "");
                    appLimitsPanel.setVisibility(View.VISIBLE);
                    findViewById(R.id.panelGlobal).setVisibility(View.GONE);
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void bindActions() {
        findViewById(R.id.buttonRu).setOnClickListener(view -> switchLanguage("ru"));
        findViewById(R.id.buttonEn).setOnClickListener(view -> switchLanguage("en"));
        findViewById(R.id.buttonInstructions).setOnClickListener(view -> showWifiInstructions());
        findViewById(R.id.buttonUsbInstructions).setOnClickListener(
                view -> showUsbInstructions());
        findViewById(R.id.buttonDiagnostics).setOnClickListener(view -> {
            ControllerLog.info("Main/UI", "Opening persistent diagnostics");
            startActivity(new Intent(this, DiagnosticsActivity.class));
        });
        scanButton.setOnClickListener(view -> {
            ControllerLog.info("UserAction", "SCAN BUTTON pressed transport=wifi");
            startScan();
        });
        pairButton.setOnClickListener(view -> {
            ControllerLog.info("UserAction", "PAIR BUTTON pressed target="
                    + endpointForLog(pairPortField));
            pair();
        });
        connectButton.setOnClickListener(view -> {
            ControllerLog.info("UserAction", "CONNECT BUTTON pressed target="
                    + endpointForLog(connectPortField));
            connect();
        });
        installButton.setOnClickListener(view -> {
            ControllerLog.info("UserAction", "INSTALL BUTTON pressed target="
                    + endpointForLog(connectPortField));
            confirmInstall();
        });
        findViewById(R.id.buttonRemoteRefresh).setOnClickListener(view -> refreshRemoteState(true));
        findViewById(R.id.buttonRemoteAdd).setOnClickListener(view -> adjustRemoteTime(true));
        findViewById(R.id.buttonRemoteSubtract).setOnClickListener(view -> adjustRemoteTime(false));
        findViewById(R.id.buttonAdvancedConnection).setOnClickListener(view ->
                manualPanel.setVisibility(manualPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        findViewById(R.id.buttonGlobal).setOnClickListener(view -> {
            appLimitsPanel.setVisibility(View.GONE);
            findViewById(R.id.panelGlobal).setVisibility(View.VISIBLE);
        });
        findViewById(R.id.buttonApps).setOnClickListener(view -> chooseApp());
        findViewById(R.id.buttonChooseApp).setOnClickListener(view -> chooseApp());
        findViewById(R.id.buttonChangeTv).setOnClickListener(view -> startScan());
        findViewById(R.id.buttonHelp).setOnClickListener(view -> showHelp());
        findViewById(R.id.buttonChangePin).setOnClickListener(view -> showChangePin());
        findViewById(R.id.buttonInstallation).setOnClickListener(view -> togglePanel(R.id.panelInstallation));
        findViewById(R.id.buttonSaveGlobalLimit).setOnClickListener(view -> changeLimit("global"));
        findViewById(R.id.buttonSaveAppLimit).setOnClickListener(view -> changeLimit("app"));
        findViewById(R.id.buttonRemoveAppLimit).setOnClickListener(view -> changeLimit("remove"));
        findViewById(R.id.buttonAddAppLimit).setOnClickListener(view -> changeLimit("app-add"));
        findViewById(R.id.buttonSubtractAppLimit).setOnClickListener(view -> changeLimit("app-subtract"));
    }

    private void postUi(Runnable action) {
        runOnUiThread(() -> { if (!destroyed) action.run(); });
    }

    private void postRemoteUi(int generation, Runnable action) {
        postUi(() -> {
            if (generation == remoteGeneration && remotePanel.getVisibility() == View.VISIBLE) {
                action.run();
            }
        });
    }

    private void showChangePin() {
        if (busy.get() || remoteBusy.get()) { setStatus(R.string.busy); return; }
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(24), dp(8), dp(24), 0);
        EditText pin = pinField(R.string.new_tv_pin);
        EditText confirm = pinField(R.string.confirm_tv_pin);
        fields.addView(pin);
        fields.addView(confirm);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.change_tv_pin)
                .setMessage(connectedLabel)
                .setView(fields).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, null).create();
        dialog.getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(ignored -> { pin.setText(""); confirm.setText(""); });
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = pin.getText().toString();
            if (!value.matches("[0-9]{4,8}")) { pin.setError(getString(R.string.invalid_tv_pin)); return; }
            if (!value.equals(confirm.getText().toString())) { confirm.setError(getString(R.string.tv_pin_mismatch)); return; }
            if (busy.get() || !remoteBusy.compareAndSet(false, true)) {
                confirm.setError(getString(R.string.busy));
                return;
            }
            int generation = remoteGeneration;
            dialog.dismiss();
            worker.execute(() -> {
                try {
                    adbClient.changePin(value);
                    postRemoteUi(generation, () -> finishPinChange(R.string.tv_pin_changed));
                } catch (UnsupportedOperationException unsupported) {
                    postRemoteUi(generation, () -> finishPinChange(R.string.tv_pin_update_required));
                } catch (Exception failure) {
                    postRemoteUi(generation, () -> finishPinChange(R.string.tv_pin_unknown));
                }
            });
        }));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        pin.requestFocus();
        dialog.show();
    }

    private void finishPinChange(int message) {
        remoteBusy.set(false);
        setStatus(message);
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
        flushPendingAdjust();
    }

    private EditText pinField(int hint) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        field.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        field.setSaveEnabled(false);
        if (android.os.Build.VERSION.SDK_INT >= 26) field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }
    private void showHelp() {
        View panel = findViewById(R.id.panelHelp);
        android.view.ViewGroup parent = (android.view.ViewGroup) panel.getParent();
        int index = parent.indexOfChild(panel);
        parent.removeView(panel);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        panel.setVisibility(View.VISIBLE);
        scroll.addView(panel);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.help_title)
                .setView(scroll).setPositiveButton(R.string.ok, null).create();
        dialog.setOnDismissListener(ignored -> {
            scroll.removeView(panel);
            panel.setVisibility(View.GONE);
            parent.addView(panel, index);
        });
        dialog.show();
    }

    private void togglePanel(int id) {
        View panel = findViewById(id);
        panel.setVisibility(panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
    }
    private void switchLanguage(String language) {
        if (!language.equals(ControllerLanguage.get(this))) {
            ControllerLanguage.set(this, language);
            recreate();
        }
    }

    private void showWifiInstructions() {
        ControllerLog.info("UserAction", "WIFI INSTRUCTIONS opened");
        new AlertDialog.Builder(this)
                .setTitle(R.string.wifi_instructions_title)
                .setMessage(R.string.wifi_instructions_body)
                .setPositiveButton(R.string.ok, null)
                .show();
    }

    private void showUsbInstructions() {
        ControllerLog.info("UserAction", "USB INSTRUCTIONS opened");
        new AlertDialog.Builder(this)
                .setTitle(R.string.usb_instructions_title)
                .setMessage(R.string.usb_instructions_body)
                .setPositiveButton(R.string.ok, null)
                .show();
    }

    private void startScan() {
        if (!beginOperation()) {
            return;
        }
        ControllerLog.info("Discovery/UI", "Network discovery requested by user");
        setRemoteConnected(false);
        installButton.setEnabled(false);
        devices.clear();
        deviceList.removeAllViews();
        scanProgress.setVisibility(View.VISIBLE);
        setStatus(R.string.status_scanning);

        if (discovery != null) {
            discovery.stop();
        }
        final int generation = ++scanGeneration;
        scanActive = true;
        discovery = new AdbDiscovery(this, new AdbDiscovery.Listener() {
            @Override
            public void onEndpoint(DeviceEndpoint endpoint) {
                if (destroyed || !scanActive || generation != scanGeneration) return;
                ControllerLog.result("Discovery/Found",
                        "FOUND target=" + endpoint.host
                                + " pairingPort=" + endpoint.pairingPort
                                + " connectionPort=" + endpoint.connectionPort
                                + " name=" + endpoint.name);
                ControllerLog.info("Discovery/UI", "Endpoint displayed host=" + endpoint.host
                        + " pairingPort=" + endpoint.pairingPort
                        + " connectionPort=" + endpoint.connectionPort
                        + " name=" + endpoint.name);
                devices.upsert(endpoint);
                renderDevices();
            }

            @Override
            public void onFinished() {
                if (!destroyed && scanActive && generation == scanGeneration) finishScan();
            }
        });
        discovery.start(10_000);

        worker.execute(() -> {
            adbClient.disconnect();
            LegacyAdbScanner.scan(endpoint -> postUi(() -> {
                if (!scanActive || generation != scanGeneration) return;
                devices.upsert(endpoint);
                renderDevices();
            }));
        });
    }

    private void finishScan() {
        scanActive = false;
        scanProgress.setVisibility(View.GONE);
        busy.set(false);
        setControlsEnabled(true);
        List<DeviceEndpoint> snapshot = devices.snapshot();
        if (snapshot.isEmpty()) {
            ControllerLog.result("Discovery/Result",
                    "NO DEVICE FOUND: no ADB endpoint was discovered; wait for scan completion, "
                            + "enable Wireless debugging, or enter the target IP and its separate "
                            + "pairing/connection ports manually");
            ControllerLog.warning("Discovery/Diagnosis",
                    "No NSD endpoint and no open legacy TCP/5555 endpoint. The target is not "
                            + "advertising wireless/network ADB, the devices are on different or "
                            + "isolated networks, or mDNS/multicast is blocked. Use the separate "
                            + "pairing and connection ports shown by Wireless debugging.", null);
            ControllerLog.info("Discovery/UI", "Scan finished; no endpoints found");
            setStatus(R.string.status_none);
        } else {
            ControllerLog.info("Discovery/UI", "Scan finished; endpoints=" + snapshot.size());
            setStatus(getString(R.string.status_found, snapshot.size()));
        }
    }

    private void renderDevices() {
        List<DeviceEndpoint> snapshot = devices.snapshot();
        deviceList.removeAllViews();
        for (DeviceEndpoint endpoint : snapshot) {
            Button button = new Button(this);
            String ports = endpoint.host;
            if (endpoint.connectionPort > 0) {
                ports += ":" + endpoint.connectionPort;
            }
            if (endpoint.pairingPort > 0) {
                ports += " · pair " + endpoint.pairingPort;
            }
            button.setText(getString(R.string.found_device, endpoint.name, ports));
            button.setAllCaps(false);
            button.setMinHeight(dp(58));
            button.setOnClickListener(view -> selectDevice(endpoint));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(6);
            deviceList.addView(button, params);
        }
    }

    private void selectDevice(DeviceEndpoint endpoint) {
        ControllerLog.info("Discovery/UI", "Endpoint selected host=" + endpoint.host
                + " pairingPort=" + endpoint.pairingPort
                + " connectionPort=" + endpoint.connectionPort);
        if (discovery != null) {
            discovery.stop();
        }
        scanActive = false;
        scanGeneration++;
        hostField.setText(endpoint.host);
        pairPortField.setText(endpoint.pairingPort > 0
                ? String.valueOf(endpoint.pairingPort) : "");
        connectPortField.setText(endpoint.connectionPort > 0
                ? String.valueOf(endpoint.connectionPort) : "");
        setStatus(getString(R.string.status_selected, endpoint.name));
        busy.set(false);
        setControlsEnabled(true);
        if (endpoint.canConnect()) {
            connect();
        } else if (endpoint.canPair()) {
            manualPanel.setVisibility(View.VISIBLE);
            pairCodeField.requestFocus();
        }
    }

    private void pair() {
        String host = hostField.getText().toString().trim();
        int port = parsePort(pairPortField, -1);
        String code = pairCodeField.getText().toString().trim();
        if (host.isBlank() || port <= 0 || !code.matches("\\d{6}")) {
            ControllerLog.warning("Pair/UI", "Validation rejected host=" + host
                    + " pairingPort=" + port + " pairingCode=<redacted>", null);
            setStatus(R.string.invalid_pair);
            return;
        }
        if (!beginOperation()) {
            return;
        }
        setStatus(getString(R.string.status_pairing, host));
        worker.execute(() -> {
            try {
                adbClient.pair(host, port, code);
                postUi(() -> {
                    pairCodeField.setText("");
                    endOperation();
                    setStatus(R.string.paired_rescan);
                    startScan();
                });
            } catch (Exception exception) {
                postUi(() -> showError(exception));
            }
        });
    }

    private void connect() {
        String host = hostField.getText().toString().trim();
        int port = parsePort(connectPortField, 5555);
        if (host.isBlank()) {
            ControllerLog.warning("Connect/UI", "Validation rejected an empty host", null);
            setStatus(R.string.invalid_host);
            return;
        }
        if (port <= 0) {
            ControllerLog.warning("Connect/UI", "Validation rejected connectionPort=" + port, null);
            setStatus(R.string.invalid_port);
            return;
        }
        connectTo(host, port);
    }

    private void connectTo(String host, int port) {
        if (!beginOperation()) {
            return;
        }
        setRemoteConnected(false);
        connectPortField.setText(String.valueOf(port));
        setStatus(getString(R.string.status_connecting, host, port));
        worker.execute(() -> {
            try {
                String label = adbClient.connect(host, port);
                postUi(() -> {
                    endOperation();
                    installButton.setEnabled(true);
                    connectedLabel = label;
                    setStatus(getString(R.string.status_connected, label));
                    setRemoteConnected(true);
                });
            } catch (Exception exception) {
                postUi(() -> showError(exception));
            }
        });
    }

    private void confirmInstall() {
        if (!deviceOwnerCheck.isChecked()) {
            install();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.configure_device_owner)
                .setMessage(R.string.device_owner_warning)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.continue_action, (dialog, which) -> install())
                .show();
    }

    private void install() {
        if (remoteBusy.get() || busy.get()) { setStatus(R.string.busy); return; }
        String host = hostField.getText().toString().trim();
        int port = parsePort(connectPortField, 5555);
        if (!adbClient.isConnectedTo(host, port)) {
            ControllerLog.result("Install/Rejected",
                    "INSTALL NOT STARTED target=" + host + ":" + port
                            + " reason=no active ADB connection; press Connect first");
            setStatus(R.string.connect_first);
            return;
        }
        if (!beginOperation()) {
            return;
        }
        installProgress.setProgress(0);
        installProgress.setVisibility(View.VISIBLE);
        setStatus(getString(R.string.status_installing, 0));
        boolean configureAccessibility = accessibilityCheck.isChecked();
        boolean requestOwner = deviceOwnerCheck.isChecked();
        boolean disableDebug = disableDebugCheck.isChecked();
        ControllerLog.info("Install/UI", "Install requested host=" + host + " port=" + port
                + " accessibility=" + configureAccessibility
                + " deviceOwner=" + requestOwner
                + " disableWirelessDebug=" + disableDebug);
        worker.execute(() -> {
            try {
                AdbClient.InstallResult result = adbClient.installAndConfigure(
                        configureAccessibility,
                        requestOwner,
                        disableDebug,
                        new AdbClient.ProgressListener() {
                            @Override
                            public void onProgress(int percent) {
                                postUi(() -> {
                                    installProgress.setProgress(percent);
                                    setStatus(getString(R.string.status_installing, percent));
                                });
                            }

                            @Override
                            public void onWaitingForPackageManager(int elapsedSeconds) {
                                postUi(() -> setStatus(getString(
                                        R.string.status_waiting_for_package_manager,
                                        elapsedSeconds
                                )));
                            }

                            @Override
                            public void onConfiguring() {
                                postUi(() -> setStatus(R.string.status_configuring));
                            }
                        });
                postUi(() -> showSuccess(result, disableDebug));
            } catch (Exception exception) {
                postUi(() -> showError(exception));
            }
        });
    }

    private void showSuccess(AdbClient.InstallResult result, boolean disableDebugRequested) {
        ControllerLog.info("Install/UI", "Install completed accessibility="
                + result.accessibilityEnabled + " deviceOwnerRequested="
                + result.deviceOwnerRequested + " deviceOwnerEnabled="
                + result.deviceOwnerEnabled + " debuggingDisabled="
                + result.debuggingDisabled + " device=" + result.deviceLabel);
        installProgress.setVisibility(View.GONE);
        endOperation();
        StringBuilder notes = new StringBuilder();
        if (!result.accessibilityEnabled) {
            notes.append(getString(R.string.partial_accessibility));
        }
        if (result.deviceOwnerRequested) {
            notes.append(getString(result.deviceOwnerEnabled
                    ? R.string.device_owner_enabled
                    : R.string.device_owner_not_enabled));
        }
        if (disableDebugRequested) {
            notes.append(getString(result.debuggingDisabled
                    ? R.string.debug_off_note
                    : R.string.debug_manual_note));
        }
        setStatus(getString(R.string.status_complete, notes.toString()));
        installButton.setEnabled(!result.debuggingDisabled);
        if (result.debuggingDisabled) {
            setRemoteConnected(false);
        }
    }

    private void setRemoteConnected(boolean connected) {
        remoteRefreshHandler.removeCallbacks(remoteRefresh);
        remoteGeneration++;
        pendingAdjustDelta.set(0);
        remoteBusy.set(false);
        remotePanel.setVisibility(connected ? View.VISIBLE : View.GONE);
        ((TextView) findViewById(R.id.textConnection)).setText(connected
                ? getString(R.string.status_connected, connectedLabel) : getString(R.string.connection_inactive));
        findViewById(R.id.buttonAdvancedConnection).setVisibility(connected ? View.GONE : View.VISIBLE);
        findViewById(R.id.buttonInstallation).setVisibility(connected ? View.VISIBLE : View.GONE);
        findViewById(R.id.panelInstallation).setVisibility(View.GONE);
        findViewById(R.id.panelDiscovery).setVisibility(connected ? View.GONE : View.VISIBLE);
        if (connected) manualPanel.setVisibility(View.GONE);
        else {
            connectedLabel = null;
            remoteCommentField.setText("");
            globalLimitField.setText("");
            pairCodeField.setText("");
            ((Button) findViewById(R.id.buttonChooseApp)).setText(R.string.choose_app);
            selectedApp = null;
            appsAdapter.clear();
            appLimitsPanel.setVisibility(View.GONE);
            findViewById(R.id.panelGlobal).setVisibility(View.VISIBLE);
        }
        if (connected) {
            remoteRemainingView.setText(R.string.remote_not_refreshed);
            remoteDetailsView.setText("");
            refreshRemoteState(false);
            if (resumed) remoteRefreshHandler.postDelayed(remoteRefresh, 5_000L);
        }
    }

    private void refreshRemoteState(boolean userInitiated) {
        if (busy.get() || remotePanel.getVisibility() != View.VISIBLE || remoteBusy.get()) {
            return;
        }
        if (!remoteBusy.compareAndSet(false, true)) {
            return;
        }
        final int generation = remoteGeneration;
        worker.execute(() -> {
            try {
                AdbClient.TimerState state = adbClient.readTimerState();
                postRemoteUi(generation, () -> {
                    remoteBusy.set(false);
                    renderRemoteState(state, true);
                    flushPendingAdjust();
                });
            } catch (Exception exception) {
                postRemoteUi(generation, () -> {
                    remoteBusy.set(false);
                    showRemoteError(exception);
                    flushPendingAdjust();
                });
            }
        });
    }

    private void adjustRemoteTime(boolean add) {
        if (busy.get() || remotePanel.getVisibility() != View.VISIBLE) {
            return;
        }
        int minutes = parseRemoteMinutes();
        if (minutes <= 0) {
            remoteMinutesField.setError(getString(R.string.invalid_minutes));
            return;
        }
        doAdjustRemoteTime(add ? minutes : -minutes);
    }

    /**
     * Sends a signed-minutes adjustment to the TV. If a remote operation is already
     * in flight the delta is accumulated in {@link #pendingAdjustDelta} and flushed
     * automatically when the current operation completes, so rapid taps are never
     * silently lost.
     */
    private void doAdjustRemoteTime(int signedMinutes) {
        if (!remoteBusy.compareAndSet(false, true)) {
            long total = (long) pendingAdjustDelta.get() + signedMinutes;
            pendingAdjustDelta.set((int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, total)));
            return;
        }
        String comment = remoteCommentField.getText().toString();
        final int generation = remoteGeneration;
        worker.execute(() -> {
            try {
                AdbClient.TimerState state = adbClient.adjustTimer(signedMinutes, comment);
                postRemoteUi(generation, () -> {
                    remoteBusy.set(false);
                    renderRemoteState(state);
                    setStatus(R.string.remote_updated);
                    flushPendingAdjust();
                });
            } catch (Exception exception) {
                postRemoteUi(generation, () -> {
                    remoteBusy.set(false);
                    showRemoteError(exception);
                    flushPendingAdjust();
                });
            }
        });
    }

    /** Sends any accumulated +/- taps that arrived while the previous operation was running. */
    private void flushPendingAdjust() {
        int delta = pendingAdjustDelta.getAndSet(0);
        if (delta != 0 && remotePanel.getVisibility() == View.VISIBLE) {
            int batch = Math.max(-1440, Math.min(1440, delta));
            pendingAdjustDelta.addAndGet(delta - batch);
            doAdjustRemoteTime(batch);
        }
    }

    private int parseRemoteMinutes() {
        try {
            int value = Integer.parseInt(remoteMinutesField.getText().toString().trim());
            return value >= 1 && value <= 1_440 ? value : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private void renderRemoteState(AdbClient.TimerState state) {
        renderRemoteState(state, false);
        refreshRemoteState(false);
    }

    private void renderRemoteState(AdbClient.TimerState state, boolean fullState) {
        ((TextView) findViewById(R.id.textConnection)).setText(
                getString(R.string.status_connected, connectedLabel));
        remoteRemainingView.setText(getString(R.string.remote_remaining,
                formatDuration(state.getRemainingMillis())));
        String bonus = (state.getBonusMillis() >= 0L ? "+" : "−")
                + formatDuration(Math.abs(state.getBonusMillis()));
        remoteDetailsView.setText(getString(
                R.string.remote_details,
                formatDuration(state.getUsedMillis()),
                bonus,
                state.isEnforcementEnabled() ? getString(R.string.remote_limit_on)
                        : getString(R.string.remote_limit_off)
        ));
        if (!globalLimitField.hasFocus()) {
            globalLimitField.setText(String.valueOf(state.getDailyLimitMillis() / 60_000L));
        }
        if (!fullState) return;
        appsAdapter.clear();
        appsAdapter.addAll(state.getApps());
        if (selectedApp != null) {
            for (AdbClient.AppTimerState app : state.getApps()) {
                if (app.packageName.equals(selectedApp.packageName)) { selectedApp = app; renderAppSummary(); break; }
            }
        }
    }

    private void renderAppSummary() {
        if (selectedApp == null) return;
        ((TextView) findViewById(R.id.textAppSummary)).setText(getString(R.string.app_budget_summary,
                formatDuration(selectedApp.limitMillis),
                (selectedApp.bonusMillis < 0L ? "−" : "+") + formatDuration(Math.abs(selectedApp.bonusMillis)),
                formatDuration(selectedApp.usedMillis)));
    }

    private void changeLimit(String action) {
        if (busy.get() || !remoteBusy.compareAndSet(false, true)) { setStatus(R.string.busy); return; }
        AdbClient.AppTimerState app = selectedApp;
        int minutes = parseMinutes("global".equals(action) ? globalLimitField
                : action.startsWith("app-") ? appBonusField : appLimitField);
        boolean appAdjustment = "app-add".equals(action) || "app-subtract".equals(action);
        if ((("app".equals(action) || appAdjustment) && (app == null || minutes < 1))
                || ("global".equals(action) && minutes < 1)
                || ("remove".equals(action) && app == null)) {
            remoteBusy.set(false);
            setStatus(R.string.invalid_minutes);
            return;
        }
        final int generation = remoteGeneration;
        worker.execute(() -> {
            try {
                AdbClient.TimerState state = "global".equals(action)
                        ? adbClient.setGlobalLimit(minutes)
                        : "app".equals(action) ? adbClient.setAppLimit(app.packageName, minutes)
                        : appAdjustment ? adbClient.adjustAppBonus(app.packageName,
                                "app-add".equals(action) ? minutes : -minutes)
                        : adbClient.removeAppLimit(app.packageName);
                postRemoteUi(generation, () -> { remoteBusy.set(false); renderRemoteState(state); setStatus(R.string.remote_updated); flushPendingAdjust(); });
            } catch (Exception exception) {
                postRemoteUi(generation, () -> { remoteBusy.set(false); showRemoteError(exception); flushPendingAdjust(); });
            }
        });
    }

    private int parseMinutes(EditText field) {
        try { int value = Integer.parseInt(field.getText().toString().trim()); return value <= 1440 ? value : -1; }
        catch (NumberFormatException ignored) { return -1; }
    }

    private void showRemoteError(Exception exception) {
        ((TextView) findViewById(R.id.textConnection)).setText(R.string.connection_unknown);
        ControllerLog.error("Remote/UI", "Remote control request failed", exception);
        String message = exception.getMessage();
        remoteDetailsView.setText(message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message);
    }

    private String formatDuration(long millis) {
        long totalSeconds = Math.max(0L, millis) / 1_000L;
        long hours = totalSeconds / 3_600L;
        long minutes = (totalSeconds % 3_600L) / 60L;
        return String.format(java.util.Locale.getDefault(), "%02d:%02d", hours, minutes);
    }

    private boolean beginOperation() {
        if (!busy.compareAndSet(false, true)) {
            setStatus(R.string.busy);
            return false;
        }
        setControlsEnabled(false);
        return true;
    }

    private void endOperation() {
        busy.set(false);
        setControlsEnabled(true);
    }

    private void setControlsEnabled(boolean enabled) {
        scanButton.setEnabled(enabled);
        pairButton.setEnabled(enabled);
        connectButton.setEnabled(enabled);
        installButton.setEnabled(enabled);
    }

    private void showError(Exception exception) {
        ControllerLog.error("Main/UI", "Operation failed", exception);
        scanProgress.setVisibility(View.GONE);
        installProgress.setVisibility(View.GONE);
        endOperation();
        String host = hostField.getText().toString().trim();
        int port = parsePort(connectPortField, 5555);
        installButton.setEnabled(port > 0 && adbClient.isConnectedTo(host, port));
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            message = exception.getClass().getSimpleName();
        }
        setStatus(getString(R.string.status_error, message));
    }

    private int parsePort(EditText field, int fallback) {
        String value = field.getText().toString().trim();
        if (value.isBlank()) {
            return fallback;
        }
        try {
            int port = Integer.parseInt(value);
            return port >= 1 && port <= 65535 ? port : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private String endpointForLog(EditText portField) {
        String host = hostField.getText().toString().trim();
        String port = portField.getText().toString().trim();
        return (host.isBlank() ? "<empty-ip>" : host)
                + ":" + (port.isBlank() ? "<empty-port>" : port);
    }

    private void setStatus(int stringResource) {
        statusView.setText(stringResource);
    }

    private void setStatus(String message) {
        statusView.setText(message);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        ControllerLog.info("Main/UI", "Main screen destroyed");
        destroyed = true;
        if (discovery != null) {
            discovery.stop();
        }
        scanActive = false;
        scanGeneration++;
        pendingAdjustDelta.set(0);
        remoteRefreshHandler.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        new Thread(adbClient::disconnect, "adb-disconnect").start();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        remoteRefreshHandler.removeCallbacks(remoteRefresh);
        if (remotePanel != null && remotePanel.getVisibility() == View.VISIBLE) {
            refreshRemoteState(false);
            remoteRefreshHandler.postDelayed(remoteRefresh, 5_000L);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        remoteRefreshHandler.removeCallbacks(remoteRefresh);
        super.onPause();
    }
}
