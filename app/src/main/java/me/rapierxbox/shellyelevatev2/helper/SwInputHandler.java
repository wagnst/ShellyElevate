package me.rapierxbox.shellyelevatev2.helper;

import static me.rapierxbox.shellyelevatev2.Constants.INTENT_SETTINGS_CHANGED;
import static me.rapierxbox.shellyelevatev2.Constants.SP_SW_INPUT_INVERT_FORMAT;
import static me.rapierxbox.shellyelevatev2.Constants.SP_SW_INPUT_MODE_FORMAT;
import static me.rapierxbox.shellyelevatev2.Constants.SP_SW_INPUT_RELAY_MAP_FORMAT;
import static me.rapierxbox.shellyelevatev2.Constants.SW_INPUT_MODE_BUTTON;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mApplicationContext;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mDeviceHelper;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mMQTTServer;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mSharedPreferences;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mShellyElevateJavascriptInterface;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.rapierxbox.shellyelevatev2.DeviceModel;

// Single owner of the SW terminal inputs. Takes edges from both delivery
// paths - the focused activity's KeyEvents (141/142) and the native input
// monitor (linux 87/88) - funnels them through SwInputStateMachine (which
// drops the duplicate delivery) and applies the configured input mode.
public class SwInputHandler {
    private static final String TAG = "SwInputHandler";

    // android keycodes the sw terminals arrive as via the activities
    private static final int KEYCODE_SW_INPUT_0 = 141; // KEYCODE_F11
    private static final int KEYCODE_SW_INPUT_1 = 142; // KEYCODE_F12
    // raw linux codes the native monitor reports for the same terminals
    public static final int LINUX_KEY_F11 = 87;
    public static final int LINUX_KEY_F12 = 88;

    // js interface reports sw inputs as button ids 100+i (pre-existing contract)
    private static final int JS_BUTTON_ID_BASE = 100;

    private final DeviceModel device;
    private final SwInputStateMachine stateMachine;
    private final ButtonPressDetector[] pressDetectors;
    private final int[] configuredModes;
    private final boolean[] configuredInverts;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // relay sysfs writes and mqtt publishes stay off the main thread; a single
    // thread keeps press/release ordering intact
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final BroadcastReceiver settingsReceiver;

    public SwInputHandler() {
        device = DeviceModel.getReportedDevice();
        stateMachine = new SwInputStateMachine(device.inputs, new StateMachineActions());
        pressDetectors = new ButtonPressDetector[device.inputs];
        configuredModes = new int[device.inputs];
        configuredInverts = new boolean[device.inputs];
        for (int i = 0; i < device.inputs; i++) {
            pressDetectors[i] = new ButtonPressDetector(JS_BUTTON_ID_BASE + i, (buttonId, pressType) ->
                    ioExecutor.execute(() -> {
                        if (mMQTTServer != null && mMQTTServer.shouldSend()) {
                            mMQTTServer.publishButton(buttonId, pressType);
                        }
                    }));
        }

        seedDefaults();
        for (int i = 0; i < device.inputs; i++) {
            configuredModes[i] = readMode(i);
            configuredInverts[i] = readInvert(i);
            stateMachine.configure(i, configuredModes[i], configuredInverts[i]);
        }

        settingsReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                applyConfigChanges();
            }
        };
        LocalBroadcastManager.getInstance(mApplicationContext)
                .registerReceiver(settingsReceiver, new IntentFilter(INTENT_SETTINGS_CHANGED));
    }

    /** Handles sw input keycodes; returns false for anything else so callers can pass those on. */
    public boolean onKeyEvent(KeyEvent event) {
        int input;
        switch (event.getKeyCode()) {
            case KEYCODE_SW_INPUT_0: input = 0; break;
            case KEYCODE_SW_INPUT_1: input = 1; break;
            default: return false;
        }
        // swallow sw keycodes even when the model declares fewer inputs so they
        // never leak into the webview
        if (input >= device.inputs) return true;
        // key auto repeat resends ACTION_DOWN while held
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0) return true;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            submitEdge(input, true);
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            submitEdge(input, false);
        }
        return true;
    }

    /** Intake for the native input monitor. action: 0=UP, 1=DOWN, 2=REPEAT (ignored). */
    public void onNativeKey(int linuxCode, int action) {
        int input;
        if (linuxCode == LINUX_KEY_F11) input = 0;
        else if (linuxCode == LINUX_KEY_F12) input = 1;
        else return;
        if (input >= device.inputs) return;
        if (action == 1) {
            submitEdge(input, true);
        } else if (action == 0) {
            submitEdge(input, false);
        }
    }

    /** True while the sw terminal is a linux key the handler consumes. */
    public static boolean isNativeSwInputCode(int linuxCode) {
        return linuxCode == LINUX_KEY_F11 || linuxCode == LINUX_KEY_F12;
    }

    /** Logical contact level of input i, null until the first edge after start. */
    public Boolean getLevel(int input) {
        return stateMachine.getLevel(input);
    }

    public int getMode(int input) {
        return stateMachine.getMode(input);
    }

    public int getInputCount() {
        return device.inputs;
    }

    private void submitEdge(int input, boolean down) {
        // timestamp at ingestion; processing is serialized on the main looper so
        // native-thread and ui-thread deliveries cannot race the state machine
        final long nowMs = SystemClock.elapsedRealtime();
        mainHandler.post(() -> {
            boolean accepted = stateMachine.onEdge(input, down, nowMs);
            Log.d(TAG, "sw input " + input + (down ? " down" : " up") + (accepted ? " accepted" : " dropped"));
        });
    }

    private void applyConfigChanges() {
        for (int i = 0; i < device.inputs; i++) {
            int mode = readMode(i);
            boolean invert = readInvert(i);
            if (mode != configuredModes[i] || invert != configuredInverts[i]) {
                configuredModes[i] = mode;
                configuredInverts[i] = invert;
                stateMachine.configure(i, mode, invert);
                // a stale mid-press level must not suppress the next real edge
                stateMachine.reset(i);
                Log.i(TAG, "sw input " + i + " reconfigured: mode=" + mode + " invert=" + invert);
            }
        }
    }

    // seed the keys so GET /settings exposes them before the first ui save
    private void seedDefaults() {
        SharedPreferences.Editor editor = null;
        for (int i = 0; i < device.inputs; i++) {
            if (!mSharedPreferences.contains(formatKey(SP_SW_INPUT_MODE_FORMAT, i))) {
                if (editor == null) editor = mSharedPreferences.edit();
                editor.putInt(formatKey(SP_SW_INPUT_MODE_FORMAT, i), SW_INPUT_MODE_BUTTON);
            }
            if (!mSharedPreferences.contains(formatKey(SP_SW_INPUT_RELAY_MAP_FORMAT, i))) {
                if (editor == null) editor = mSharedPreferences.edit();
                editor.putInt(formatKey(SP_SW_INPUT_RELAY_MAP_FORMAT, i), 0);
            }
            if (!mSharedPreferences.contains(formatKey(SP_SW_INPUT_INVERT_FORMAT, i))) {
                if (editor == null) editor = mSharedPreferences.edit();
                editor.putBoolean(formatKey(SP_SW_INPUT_INVERT_FORMAT, i), false);
            }
        }
        if (editor != null) editor.apply();
    }

    private int readMode(int input) {
        return mSharedPreferences.getInt(formatKey(SP_SW_INPUT_MODE_FORMAT, input), SW_INPUT_MODE_BUTTON);
    }

    private boolean readInvert(int input) {
        return mSharedPreferences.getBoolean(formatKey(SP_SW_INPUT_INVERT_FORMAT, input), false);
    }

    private static String formatKey(String format, int input) {
        return String.format(Locale.US, format, input);
    }

    public void onDestroy() {
        LocalBroadcastManager.getInstance(mApplicationContext).unregisterReceiver(settingsReceiver);
        ioExecutor.shutdown();
    }

    private class StateMachineActions implements SwInputStateMachine.Actions {
        @Override
        public void publishLevel(int input, boolean pressed) {
            ioExecutor.execute(() -> {
                if (mMQTTServer != null && mMQTTServer.shouldSend()) {
                    mMQTTServer.publishSwitch(input, pressed);
                }
            });
        }

        @Override
        public void toggleRelay(int input) {
            ioExecutor.execute(() -> {
                DeviceHelper deviceHelper = mDeviceHelper;
                int relayIndex = relayIndexFor(input);
                if (deviceHelper == null || relayIndex < 0) return;
                deviceHelper.setRelay(relayIndex, !deviceHelper.getRelay(relayIndex));
            });
        }

        @Override
        public void setRelayLevel(int input, boolean on) {
            ioExecutor.execute(() -> {
                DeviceHelper deviceHelper = mDeviceHelper;
                int relayIndex = relayIndexFor(input);
                if (deviceHelper == null || relayIndex < 0) return;
                deviceHelper.setRelay(relayIndex, on);
            });
        }

        @Override
        public void fireJsEvent(int input) {
            if (mShellyElevateJavascriptInterface != null) {
                mShellyElevateJavascriptInterface.onButtonPressed(JS_BUTTON_ID_BASE + input);
            }
        }

        @Override
        public void buttonEdge(int input, boolean down) {
            if (down) pressDetectors[input].onPressDown();
            else pressDetectors[input].onPressUp();
        }

        // read live so relay remapping applies without a reconfigure round trip
        private int relayIndexFor(int input) {
            int relayIndex = mSharedPreferences.getInt(formatKey(SP_SW_INPUT_RELAY_MAP_FORMAT, input), 0);
            if (relayIndex < 0 || relayIndex >= device.relays) return -1;
            return relayIndex;
        }
    }
}
