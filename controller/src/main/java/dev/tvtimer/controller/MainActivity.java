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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class MainActivity extends Activity {
    private final DeviceRegistry devices = new DeviceRegistry();
    private final ExecutorService legacyWorker = Executors.newSingleThreadExecutor();
    private Future<?> legacyTask;
    private TextView pairingHint;
    private int detectedPairPort;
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
    private String connectedDeviceId;
    private String requestedId;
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
        devices.load(getSharedPreferences("saved_devices", MODE_PRIVATE));
        bindActions();
        renderSavedDevices();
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
        pairingHint = findViewById(R.id.textPairingHint);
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
        hostField.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(android.text.Editable value) {
                if (!hostField.hasFocus()) return;
                requestedId = null;
                stopDiscovery();
                pairPortField.setText("");
                connectPortField.setText("");
                pairCodeField.setText("");
                pairingHint.setText(R.string.pair_manual);
            }
        });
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
            if (scanActive) {
                stopDiscovery();
                setStatus(R.string.search_stopped);
            } else {
                startScan();
            }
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
        findViewById(R.id.buttonAdvancedConnection).setOnClickListener(view -> {
            if (busy.get()) return;
            stopDiscovery();
            if (manualPanel.getVisibility() == View.VISIBLE) {
                pairCodeField.setText("");
                manualPanel.setVisibility(View.GONE);
            } else {
                pairingHint.setText(R.string.pair_manual);
                manualPanel.setVisibility(View.VISIBLE);
                hostField.requestFocus();
            }
        });
        findViewById(R.id.buttonCheckTimer).setOnClickListener(view -> checkTimer());
        findViewById(R.id.buttonGlobal).setOnClickListener(view -> {
            appLimitsPanel.setVisibility(View.GONE);
            findViewById(R.id.panelGlobal).setVisibility(View.VISIBLE);
        });
        findViewById(R.id.buttonApps).setOnClickListener(view -> chooseApp());
        findViewById(R.id.buttonChooseApp).setOnClickListener(view -> chooseApp());
        findViewById(R.id.buttonChangeTv).setOnClickListener(view -> startScan());
        findViewById(R.id.buttonName).setOnClickListener(view ->
                editSavedDevice(devices.byId(connectedDeviceId)));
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
        if (busy.get()) return;
        stopDiscovery();
        setRemoteConnected(false);
        requestedId = null;
        devices.clear();
        renderSavedDevices();
        deviceList.removeAllViews();
        manualPanel.setVisibility(View.GONE);
        pairingHint.setText(R.string.pair_manual);
        hostField.setText("");
        pairPortField.setText("");
        connectPortField.setText("");
        setStatus(R.string.status_scanning);
        discover(null, false);
        final int generation = scanGeneration;
        worker.execute(adbClient::disconnect);
        legacyTask = legacyWorker.submit(() -> LegacyAdbScanner.scan(endpoint -> postUi(() -> {
            if (scanActive && generation == scanGeneration) addDevice(endpoint);
        })));
    }

    private void stopDiscovery() {
        scanActive = false;
        scanGeneration++;
        if (legacyTask != null) legacyTask.cancel(true);
        legacyTask = null;
        if (discovery != null) discovery.stop();
        discovery = null;
        scanProgress.setVisibility(View.GONE);
        scanButton.setText(R.string.scan);
    }

    /** A null target browses all devices. A selected host accepts only its own service updates. */
    private void discover(String target, boolean paired) {
        discover(target, paired, null);
    }

    private void discover(String target, boolean paired, DeviceRegistry.Saved retry) {
        final int generation = ++scanGeneration;
        scanActive = true;
        scanProgress.setVisibility(View.VISIBLE);
        scanButton.setText(R.string.stop_search);
        discovery = new AdbDiscovery(this, new AdbDiscovery.Listener() {
            @Override
            public void onEndpoint(DeviceEndpoint endpoint) {
                if (destroyed || !scanActive || generation != scanGeneration) return;
                if (target == null) {
                    addDevice(endpoint);
                    if (retry != null && retry.id.equals(requestedId)
                            && retry.isNewLocation(endpoint, adbClient.serviceKey(endpoint))) {
                        selectDevice(endpoint, retry.id);
                    }
                    return;
                }
                if (!endpoint.matchesSelection(target, hostField.getText().toString().trim())) return;
                devices.upsert(endpoint);
                if (endpoint.canConnect() && endpoint.connectionPort != parsePort(pairPortField, -1)) {
                    if (paired && connectPortField.length() == 0) {
                        connectTo(target, endpoint.connectionPort);
                        return;
                    }
                    if (!paired && connectPortField.length() == 0 && !connectPortField.hasFocus())
                        connectPortField.setText(String.valueOf(endpoint.connectionPort));
                }
                if (!paired && endpoint.canPair() && endpoint.pairingPort != parsePort(connectPortField, -1)
                        && (pairPortField.length() == 0 || parsePort(pairPortField, -1) == detectedPairPort)) {
                    detectedPairPort = endpoint.pairingPort;
                    pairPortField.setText(String.valueOf(detectedPairPort));
                    pairingHint.setText(R.string.pair_enter_code);
                    if (pairPortField.hasFocus()) pairCodeField.requestFocus();
                }
            }

            @Override
            public void onFinished() {
                if (destroyed || !scanActive || generation != scanGeneration) return;
                stopDiscovery();
                if (target == null) {
                    int count = devices.snapshot().size();
                    if (count == 0) {
                        ControllerLog.result("Discovery/Result", "No device advertised during discovery");
                        setStatus(R.string.status_none);
                        pairingHint.setText(R.string.pair_manual);
                        manualPanel.setVisibility(View.VISIBLE);
                    } else {
                        setStatus(getString(R.string.status_found, count));
                    }
                } else if (paired) {
                    pairingHint.setText(R.string.enter_connection_port);
                } else if (pairPortField.length() == 0) {
                    pairingHint.setText(R.string.pair_manual);
                }
            }
        });
        discovery.start(target != null && !paired ? 60_000L : 30_000L);
    }

    private void addDevice(DeviceEndpoint endpoint) {
        DeviceEndpoint previous = devices.find(endpoint.host);
        DeviceEndpoint merged = devices.upsert(endpoint);
        if (previous != null && previous.connectionPort == merged.connectionPort
                && previous.pairingPort == merged.pairingPort && previous.name.equals(merged.name)) return;
        ControllerLog.result("Discovery/Found", "FOUND target=" + merged.host
                + " pairingPort=" + merged.pairingPort + " connectionPort=" + merged.connectionPort);
        renderDevices();
        renderSavedDevices();
        setStatus(getString(R.string.status_found, devices.snapshot().size()));
    }

    private int kindName(AdbClient.DeviceKind kind) {
        switch (kind) {
            case TV: return R.string.kind_tv;
            case TABLET: return R.string.kind_tablet;
            case PHONE: return R.string.kind_phone;
            default: return R.string.kind_unknown;
        }
    }

    private void renderSavedDevices() {
        LinearLayout rows = findViewById(R.id.savedList);
        rows.removeAllViews();
        for (DeviceRegistry.Saved saved : devices.saved()) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            DeviceEndpoint current = currentEndpoint(saved);
            String address = current == null ? saved.host + ":" + saved.port
                    : current.host + ":" + current.connectionPort;
            Button open = new Button(this);
            open.setAllCaps(false);
            open.setText(getString(R.string.saved_row, saved.alias, getString(kindName(saved.kind)), address));
            open.setMinHeight(dp(56));
            open.setOnClickListener(v -> {
                if (busy.get()) return;
                DeviceEndpoint live = currentEndpoint(saved);
                DeviceEndpoint target = live != null ? live :
                        new DeviceEndpoint(saved.host, saved.host, -1, saved.port);
                selectDevice(target, saved.id);
            });
            row.addView(open, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            Button edit = new Button(this);
            edit.setText(R.string.edit_name);
            edit.setAllCaps(false);
            edit.setMinHeight(dp(48));
            edit.setContentDescription(getString(R.string.edit_device, saved.alias));
            edit.setOnClickListener(v -> editSavedDevice(saved));
            row.addView(edit);
            rows.addView(row);
        }
        findViewById(R.id.panelSaved).setVisibility(connectedLabel == null && rows.getChildCount() > 0
                ? View.VISIBLE : View.GONE);
    }

    private DeviceEndpoint currentEndpoint(DeviceRegistry.Saved saved) {
        if (saved.service == null || saved.service.isEmpty()) return null;
        for (DeviceEndpoint endpoint : devices.snapshot()) {
            if (endpoint.canConnect() && saved.service.equals(adbClient.serviceKey(endpoint))) return endpoint;
        }
        return null;
    }

    private void editSavedDevice(DeviceRegistry.Saved saved) {
        if (saved == null || busy.get()) return;
        EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setSaveEnabled(false);
        name.setFilters(new InputFilter[] { new InputFilter.LengthFilter(40) });
        name.setHint(R.string.name_example);
        if (!saved.alias.equals(saved.model)) name.setText(saved.alias);
        name.selectAll();
        LinearLayout fields = new LinearLayout(this);
        fields.setPadding(dp(22), dp(6), dp(22), 0);
        fields.addView(name, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.device_name)
                .setMessage(getString(R.string.device_label, getString(kindName(saved.kind)),
                        saved.model, saved.host, saved.port))
                .setView(fields).setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.forget_device, (ignored, which) -> confirmForget(saved))
                .setPositiveButton(R.string.save, null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
                    DeviceRegistry.Saved updated;
                    try {
                        updated = devices.rename(saved.id, name.getText().toString());
                    } catch (IllegalArgumentException invalid) {
                        name.setError(getString(R.string.name_invalid));
                        return;
                    }
                    if (updated != null && saved.id.equals(connectedDeviceId)) updateLabel(updated);
                    renderSavedDevices();
                    renderDevices();
                    dialog.dismiss();
                }));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        name.requestFocus();
        dialog.show();
    }

    private void confirmForget(DeviceRegistry.Saved saved) {
        new AlertDialog.Builder(this).setTitle(getString(R.string.forget_title, saved.alias))
                .setMessage(R.string.forget_note).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.forget_device, (dialog, which) -> {
                    devices.forget(saved.id);
                    if (saved.id.equals(requestedId)) requestedId = null;
                    if (saved.id.equals(connectedDeviceId)) {
                        setRemoteConnected(false);
                        worker.execute(adbClient::disconnect);
                        setStatus(R.string.status_ready);
                    }
                    renderSavedDevices();
                    renderDevices();
                }).show();
    }

    private void updateLabel(DeviceRegistry.Saved saved) {
        String model = saved.alias.equals(saved.model) ? saved.model : saved.alias + " · " + saved.model;
        connectedLabel = getString(R.string.device_label, getString(kindName(saved.kind)),
                model, saved.host, saved.port);
        ((TextView) findViewById(R.id.textConnection)).setText(getString(R.string.status_connected, connectedLabel));
    }

    private void acceptDevice(String id, String label, AdbClient.DeviceKind kind, String host, int port) {
        endOperation();
        DeviceEndpoint endpoint = devices.find(host);
        String service = endpoint != null && endpoint.connectionPort == port
                ? adbClient.serviceKey(endpoint) : null;
        connectedDeviceId = requestedId = id;
        updateLabel(devices.remember(id, label, kind, host, port, service));
        setRemoteConnected(true);
        checkTimer();
    }

    private void cancelUnverifiedConnection() {
        endOperation();
        worker.execute(adbClient::disconnect);
        setRemoteConnected(false);
        setStatus(R.string.verify_target);
    }

    private void deviceMismatch() {
        endOperation();
        worker.execute(adbClient::disconnect);
        setRemoteConnected(false);
        requestedId = null;
        setStatus(R.string.device_mismatch);
        new AlertDialog.Builder(this).setMessage(R.string.device_mismatch)
                .setPositiveButton(R.string.scan, (dialog, which) -> startScan())
                .setNegativeButton(R.string.cancel, null).show();
    }

    private String deviceDescription(DeviceEndpoint endpoint) {
        DeviceRegistry.Saved saved = devices.byService(adbClient.serviceKey(endpoint));
        if (saved == null) return getString(R.string.kind_pending);
        return saved.alias + " · " + getString(kindName(saved.kind));
    }

    private void renderDevices() {
        deviceList.removeAllViews();
        for (DeviceEndpoint endpoint : devices.snapshot()) {
            Button button = new Button(this);
            String ports = endpoint.host;
            if (endpoint.canConnect()) ports += ":" + endpoint.connectionPort;
            String action = getString(endpoint.needsPairingFirst() ? R.string.pair : R.string.connect);
            button.setText(getString(R.string.found_device, deviceDescription(endpoint),
                    endpoint.name.equals(endpoint.host) ? ports : endpoint.name + "\n" + ports, action));
            button.setAllCaps(false);
            button.setMinHeight(dp(58));
            button.setOnClickListener(view -> {
                DeviceRegistry.Saved known = devices.byService(adbClient.serviceKey(endpoint));
                selectDevice(endpoint, known == null ? null : known.id);
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(6);
            deviceList.addView(button, params);
        }
    }

    private void selectDevice(DeviceEndpoint endpoint, String savedId) {
        if (busy.get()) return;
        stopDiscovery();
        hostField.setText(endpoint.host);
        requestedId = savedId;
        pairCodeField.setText("");
        pairPortField.setText(endpoint.canPair() ? String.valueOf(endpoint.pairingPort) : "");
        connectPortField.setText(endpoint.canConnect() ? String.valueOf(endpoint.connectionPort) : "");
        if (endpoint.needsPairingFirst()) {
            guidePairing(endpoint.host, endpoint.pairingPort);
        } else if (endpoint.canConnect()) {
            connectTo(endpoint.host, endpoint.connectionPort);
        }
    }

    private void guidePairing(String host, int port) {
        stopDiscovery();
        detectedPairPort = port;
        pairPortField.setText(port > 0 ? String.valueOf(port) : "");
        pairCodeField.setText("");
        manualPanel.setVisibility(View.VISIBLE);
        pairingHint.setText(port > 0 ? R.string.pair_enter_code : R.string.pair_instructions);
        setStatus(getString(R.string.pair_required, host));
        discover(host, false);
        (port > 0 ? pairCodeField : pairPortField).requestFocus();
        manualPanel.post(() -> manualPanel.requestRectangleOnScreen(
                new android.graphics.Rect(0, 0, manualPanel.getWidth(), manualPanel.getHeight())));
    }

    private void pair() {
        String host = hostField.getText().toString().trim();
        int port = parsePort(pairPortField, -1);
        String code = pairCodeField.getText().toString().trim();
        int connection = parsePort(connectPortField, -1);
        if (host.isBlank() || port <= 0 || !code.matches("[0-9]{6}")) {
            setStatus(R.string.invalid_pair);
            return;
        }
        if (port == connection) {
            setStatus(R.string.separate_ports);
            return;
        }
        if (connectPortField.length() > 0 && connection <= 0) {
            setStatus(R.string.invalid_port);
            return;
        }
        if (!beginOperation()) return;
        stopDiscovery();
        pairCodeField.setText("");
        setStatus(getString(R.string.status_pairing, host));
        worker.execute(() -> {
            try {
                adbClient.pair(host, port, code);
                postUi(() -> {
                    endOperation();
                    pairPortField.setText("");
                    if (connection > 0) {
                        connectTo(host, connection, true);
                    } else {
                        findPairedDevice(host);
                    }
                });
            } catch (Exception exception) {
                postUi(() -> {
                    endOperation();
                    guidePairing(host, -1);
                    setStatus(R.string.pair_failed);
                });
            }
        });
    }

    private void findPairedDevice(String host) {
        connectPortField.setText("");
        manualPanel.setVisibility(View.VISIBLE);
        pairingHint.setText(R.string.paired_rescan);
        setStatus(R.string.paired_rescan);
        discover(host, true);
    }

    private void connect() {
        String host = hostField.getText().toString().trim();
        int port = parsePort(connectPortField, -1);
        if (host.isBlank()) {
            setStatus(R.string.invalid_host);
            return;
        }
        if (port <= 0) {
            setStatus(R.string.invalid_port);
            return;
        }
        if (port == parsePort(pairPortField, -1)) {
            setStatus(R.string.separate_ports);
            return;
        }
        connectTo(host, port);
    }

    private void connectTo(String host, int port) {
        connectTo(host, port, false);
    }

    private void connectTo(String host, int port, boolean justPaired) {
        if (!beginOperation()) return;
        stopDiscovery();
        setRemoteConnected(false);
        connectPortField.setText(String.valueOf(port));
        setStatus(getString(R.string.status_connecting, host, port));
        final String expected = requestedId;
        worker.execute(() -> {
            try {
                String label = adbClient.connect(host, port);
                AdbClient.DeviceKind kind = adbClient.deviceKind();
                String id = adbClient.connectedId();
                boolean verified = adbClient.hasVerifiedIdentity();
                postUi(() -> {
                    if (expected != null && !expected.equals(id)) {
                        deviceMismatch();
                    } else if (!verified && (expected != null || devices.byId(id) != null)) {
                        new AlertDialog.Builder(this).setTitle(R.string.verify_target)
                                .setMessage(getString(R.string.confirm_target, label, host, port))
                                .setPositiveButton(R.string.connect, (dialog, which) ->
                                        acceptDevice(id, label, kind, host, port))
                                .setNegativeButton(R.string.cancel, (dialog, which) -> cancelUnverifiedConnection())
                                .setOnCancelListener(dialog -> cancelUnverifiedConnection()).show();
                    } else {
                        acceptDevice(id, label, kind, host, port);
                    }
                });
            } catch (Exception exception) {
                postUi(() -> {
                    DeviceRegistry.Saved saved = devices.byId(expected);
                    if (AdbClient.isPairingRequired(exception)) {
                        endOperation();
                        guidePairing(host, -1);
                    } else if (justPaired) {
                        endOperation();
                        findPairedDevice(host);
                    } else if (saved != null && saved.service != null && saved.hasAddress(host, port)) {
                        // Only retry a changed address for this same service. Recheck ID on connect.
                        endOperation();
                        setStatus(R.string.saved_search);
                        discover(null, false, saved);
                    } else {
                        showError(exception);
                        manualPanel.setVisibility(View.VISIBLE);
                        pairingHint.setText(R.string.connect_retry);
                        if (exception instanceof java.io.IOException) setStatus(R.string.connect_retry);
                    }
                });
            }
        });
    }

    private void checkTimer() {
        if (connectedLabel == null || !beginOperation()) return;
        setStatus(R.string.timer_checking);
        worker.execute(() -> {
            try {
                if (!adbClient.isTimerInstalled()) {
                    postUi(() -> showSetup(R.string.timer_absent, true));
                    return;
                }
                AdbClient.TimerState state = adbClient.readTimerState();
                postUi(() -> {
                    endOperation();
                    findViewById(R.id.panelSetup).setVisibility(View.GONE);
                    findViewById(R.id.panelInstallation).setVisibility(View.GONE);
                    remotePanel.setVisibility(View.VISIBLE);
                    setStatus(R.string.timer_ready);
                    renderRemoteState(state, true);
                    remoteRefreshHandler.removeCallbacks(remoteRefresh);
                    if (resumed) remoteRefreshHandler.postDelayed(remoteRefresh, 5_000L);
                });
            } catch (AdbClient.TimerUnavailableException unavailable) {
                postUi(() -> showSetup(unavailable.needsInstall
                        ? R.string.timer_update : R.string.timer_setup, unavailable.needsInstall));
            } catch (Exception exception) {
                postUi(() -> {
                    if (AdbClient.isPairingRequired(exception)) {
                        endOperation();
                        setRemoteConnected(false);
                        guidePairing(hostField.getText().toString().trim(), -1);
                    } else {
                        ControllerLog.error("Remote/UI", "Timer status check failed", exception);
                        showSetup(R.string.timer_check_failed, false);
                    }
                });
            }
        });
    }

    private void showSetup(int message, boolean install) {
        endOperation();
        remoteRefreshHandler.removeCallbacks(remoteRefresh);
        remotePanel.setVisibility(View.GONE);
        pendingAdjustDelta.set(0);
        findViewById(R.id.panelSetup).setVisibility(View.VISIBLE);
        ((TextView) findViewById(R.id.textSetup)).setText(message);
        findViewById(R.id.panelInstallation).setVisibility(install ? View.VISIBLE : View.GONE);
        setStatus(message);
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
        if (result.debuggingDisabled) {
            setRemoteConnected(false);
        } else if (remotePanel.getVisibility() != View.VISIBLE) {
            showSetup(R.string.timer_setup, false);
            findViewById(R.id.rootScroll).scrollTo(0, 0);
        }
        setStatus(getString(R.string.status_complete, notes.toString()));
    }

    private void setRemoteConnected(boolean connected) {
        remoteRefreshHandler.removeCallbacks(remoteRefresh);
        remoteGeneration++;
        pendingAdjustDelta.set(0);
        remoteBusy.set(false);
        remotePanel.setVisibility(View.GONE);
        findViewById(R.id.panelSetup).setVisibility(View.GONE);
        ((TextView) findViewById(R.id.textConnection)).setText(connected
                ? getString(R.string.status_connected, connectedLabel) : getString(R.string.connection_inactive));
        findViewById(R.id.buttonAdvancedConnection).setVisibility(connected ? View.GONE : View.VISIBLE);
        findViewById(R.id.buttonInstallation).setVisibility(connected ? View.VISIBLE : View.GONE);
        findViewById(R.id.panelDeviceActions).setVisibility(connected ? View.VISIBLE : View.GONE);
        findViewById(R.id.panelSaved).setVisibility(!connected && !devices.saved().isEmpty()
                ? View.VISIBLE : View.GONE);
        findViewById(R.id.panelInstallation).setVisibility(View.GONE);
        findViewById(R.id.panelDiscovery).setVisibility(connected ? View.GONE : View.VISIBLE);
        installButton.setEnabled(connected && !busy.get());
        if (connected) {
            manualPanel.setVisibility(View.GONE);
            findViewById(R.id.rootScroll).scrollTo(0, 0);
        } else {
            connectedLabel = null;
            connectedDeviceId = null;
            remoteCommentField.setText("");
            globalLimitField.setText("");
            pairCodeField.setText("");
            ((Button) findViewById(R.id.buttonChooseApp)).setText(R.string.choose_app);
            selectedApp = null;
            appsAdapter.clear();
            appLimitsPanel.setVisibility(View.GONE);
            findViewById(R.id.panelGlobal).setVisibility(View.VISIBLE);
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
        if (exception instanceof AdbClient.DifferentDeviceException) {
            deviceMismatch();
            return;
        }
        if (exception instanceof AdbClient.TimerUnavailableException) {
            boolean install = ((AdbClient.TimerUnavailableException) exception).needsInstall;
            showSetup(install ? R.string.timer_update : R.string.timer_setup, install);
            return;
        }
        if (AdbClient.isPairingRequired(exception)) {
            setRemoteConnected(false);
            guidePairing(hostField.getText().toString().trim(), -1);
            return;
        }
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
        installButton.setEnabled(enabled && connectedLabel != null);
        findViewById(R.id.buttonCheckTimer).setEnabled(enabled);
        findViewById(R.id.buttonChangeTv).setEnabled(enabled);
        findViewById(R.id.buttonName).setEnabled(enabled);
        for (int i = 0; i < deviceList.getChildCount(); i++) {
            deviceList.getChildAt(i).setEnabled(enabled);
        }
        hostField.setEnabled(enabled);
        pairPortField.setEnabled(enabled);
        connectPortField.setEnabled(enabled);
        pairCodeField.setEnabled(enabled);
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
        stopDiscovery();
        legacyWorker.shutdownNow();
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
