package dev.tvtimer.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class PinPadView extends LinearLayout {
    private static final long VERIFICATION_TIMEOUT_MILLIS = 15_000L;
    public interface Listener {
        void onPinSubmitted(String pin);
    }

    private final StringBuilder pin = new StringBuilder();
    private final TextView display;
    private final TextView message;
    private final Listener listener;
    private final GridLayout keys;
    private boolean busy;
    private View focusUpTarget;
    private final Runnable verificationTimeout = () -> {
        if (busy) {
            DiagnosticLog.warning(getContext(), "PinPad", "Verification timed out; restoring keypad", null);
            showError(getContext().getString(R.string.pin_verification_timeout));
        }
    };

    public PinPadView(Context context) {
        this(context, pin -> {
        });
    }

    public PinPadView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setFocusable(false);

        display = new TextView(context);
        display.setTextColor(Color.WHITE);
        display.setTextSize(21f);
        display.setGravity(Gravity.CENTER);
        display.setMinWidth(dp(210));
        display.setMinHeight(dp(36));
        display.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        display.setFocusable(false);
        display.setContentDescription(context.getString(R.string.pin_entered_description));
        addView(display, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        message = new TextView(context);
        message.setTextColor(0xffff8a80);
        message.setTextSize(15f);
        message.setGravity(Gravity.CENTER);
        LayoutParams messageParams = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(26));
        addView(message, messageParams);

        keys = new GridLayout(context);
        keys.setColumnCount(3);
        keys.setRowCount(4);
        addDigitButton(keys, "1");
        addDigitButton(keys, "2");
        addDigitButton(keys, "3");
        addDigitButton(keys, "4");
        addDigitButton(keys, "5");
        addDigitButton(keys, "6");
        addDigitButton(keys, "7");
        addDigitButton(keys, "8");
        addDigitButton(keys, "9");
        addActionButton(keys, "⌫", view -> erase());
        addDigitButton(keys, "0");
        addActionButton(keys, "OK", view -> submit());
        addView(keys, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        updateDisplay();
        keys.getChildAt(0).requestFocus();
    }

    public void showError(String text) {
        setBusy(false);
        message.setText(text);
        clearPin();
        post(this::requestInitialFocus);
    }

    public void setBusy(boolean busy) {
        this.busy = busy;
        removeCallbacks(verificationTimeout);
        for (int index = 0; index < keys.getChildCount(); index++) {
            keys.getChildAt(index).setEnabled(!busy);
        }
        if (busy) {
            message.setText(R.string.pin_checking);
            postDelayed(verificationTimeout, VERIFICATION_TIMEOUT_MILLIS);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(verificationTimeout);
        super.onDetachedFromWindow();
    }

    public void clearPin() {
        pin.setLength(0);
        updateDisplay();
    }

    public void setFocusUpTarget(View target) {
        focusUpTarget = target;
    }

    public View getInitialFocusTarget() {
        return keys.getChildCount() > 0 ? keys.getChildAt(0) : null;
    }

    public void requestInitialFocus() {
        if (keys.getChildCount() > 0) {
            keys.getChildAt(0).requestFocus();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (busy) {
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            int keyCode = event.getKeyCode();
            if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
                append((char) ('0' + keyCode - KeyEvent.KEYCODE_0));
                return true;
            }
            if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
                append((char) ('0' + keyCode - KeyEvent.KEYCODE_NUMPAD_0));
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                erase();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void addDigitButton(GridLayout grid, String digit) {
        addActionButton(grid, digit, view -> append(digit.charAt(0)));
    }

    private void addActionButton(GridLayout grid, String label, OnClickListener onClickListener) {
        Button button = new Button(getContext());
        button.setText(label);
        button.setTextSize(17f);
        button.setMinWidth(dp(62));
        button.setMinHeight(dp(40));
        button.setAllCaps(false);
        applyTvFocus(button);
        if (grid.getChildCount() < 3) {
            button.setOnKeyListener((view, keyCode, event) -> LanguageSwitcherView.moveFocus(
                    event.getAction(), keyCode, KeyEvent.KEYCODE_DPAD_UP, focusUpTarget));
        }
        button.setOnClickListener(onClickListener);
        GridLayout.LayoutParams params = new GridLayout.LayoutParams();
        params.width = dp(72);
        params.height = dp(44);
        params.setMargins(dp(2), dp(2), dp(2), dp(2));
        grid.addView(button, params);
    }

    private void append(char digit) {
        if (pin.length() < 8) {
            pin.append(digit);
            message.setText("");
            updateDisplay();
        }
    }

    private void erase() {
        if (pin.length() > 0) {
            pin.deleteCharAt(pin.length() - 1);
            updateDisplay();
        }
    }

    private void submit() {
        if (busy) {
            return;
        }
        if (!PinHasher.isValidFormat(pin.toString())) {
            showError(getResources().getString(R.string.pin_enter_digits));
            return;
        }
        listener.onPinSubmitted(pin.toString());
    }

    private void applyTvFocus(Button button) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_focused},
                new int[]{android.R.attr.state_pressed},
                new int[]{}
        };
        button.setBackgroundTintList(new ColorStateList(
                states,
                new int[]{0xffffd54f, 0xffffb300, 0xff37474f}
        ));
        button.setTextColor(new ColorStateList(
                states,
                new int[]{Color.BLACK, Color.BLACK, Color.WHITE}
        ));
        button.setOnFocusChangeListener((view, hasFocus) -> {
            float scale = hasFocus ? 1.03f : 1f;
            view.animate().scaleX(scale).scaleY(scale).setDuration(90L).start();
            view.setElevation(hasFocus ? dp(10) : dp(2));
        });
    }

    private void updateDisplay() {
        StringBuilder masked = new StringBuilder();
        for (int index = 0; index < pin.length(); index++) {
            masked.append('●');
        }
        display.setText(masked.length() == 0 ? "— — — —" : masked.toString());
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
