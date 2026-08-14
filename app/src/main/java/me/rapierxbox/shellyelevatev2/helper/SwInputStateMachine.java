package me.rapierxbox.shellyelevatev2.helper;

import me.rapierxbox.shellyelevatev2.Constants;

// Mode logic for the SW terminal inputs, mirroring the stock firmware input
// types: detached (report only), button (momentary, press toggles), switch-edge
// (every flip toggles) and switch-follow (relay tracks the contact position).
// Pure java so it stays unit testable; all android wiring lives in SwInputHandler.
public class SwInputStateMachine {
    // gpio_keys already debounces in the kernel; this only guards against
    // contact noise that slips through. Duplicate delivery of the same edge via
    // the native monitor and the activity KeyEvent path is caught level-based
    // below, not by this window.
    public static final long DEBOUNCE_MS = 30;

    public interface Actions {
        void publishLevel(int input, boolean pressed);
        void toggleRelay(int input);
        void setRelayLevel(int input, boolean on);
        void fireJsEvent(int input);
        void buttonEdge(int input, boolean down);
    }

    private final Actions actions;
    private final int[] modes;
    private final boolean[] inverts;
    private final Boolean[] levels;
    private final long[] lastEdgeAtMs;

    public SwInputStateMachine(int inputCount, Actions actions) {
        this.actions = actions;
        modes = new int[inputCount];
        inverts = new boolean[inputCount];
        levels = new Boolean[inputCount];
        lastEdgeAtMs = new long[inputCount];
        for (int i = 0; i < inputCount; i++) modes[i] = Constants.SW_INPUT_MODE_BUTTON;
    }

    public int getInputCount() {
        return modes.length;
    }

    public synchronized void configure(int input, int mode, boolean invert) {
        if (!validInput(input)) return;
        modes[input] = mode;
        inverts[input] = invert;
    }

    /** Clears the tracked level so the next edge is never dropped as a duplicate. */
    public synchronized void reset(int input) {
        if (!validInput(input)) return;
        levels[input] = null;
        lastEdgeAtMs[input] = 0;
    }

    /** Logical contact level, null until the first accepted edge. */
    public synchronized Boolean getLevel(int input) {
        return validInput(input) ? levels[input] : null;
    }

    public synchronized int getMode(int input) {
        return validInput(input) ? modes[input] : Constants.SW_INPUT_MODE_DETACHED;
    }

    /** Returns true when the edge was accepted; duplicates and bounces are dropped. */
    public synchronized boolean onEdge(int input, boolean rawDown, long nowMs) {
        if (!validInput(input)) return false;
        boolean logical = rawDown ^ inverts[input];
        Boolean level = levels[input];
        // both delivery paths agree on direction, so the second delivery of the
        // same physical edge arrives as a same-level edge and dies here
        if (level != null && level == logical) return false;
        // dropped bounces keep the pre-burst level so the real opposite edge
        // later is still accepted
        if (level != null && nowMs - lastEdgeAtMs[input] < DEBOUNCE_MS) return false;
        levels[input] = logical;
        lastEdgeAtMs[input] = nowMs;

        actions.publishLevel(input, logical);
        switch (modes[input]) {
            case Constants.SW_INPUT_MODE_BUTTON:
                actions.buttonEdge(input, logical);
                if (logical) {
                    actions.toggleRelay(input);
                    actions.fireJsEvent(input);
                }
                break;
            case Constants.SW_INPUT_MODE_SWITCH_EDGE:
                actions.toggleRelay(input);
                actions.fireJsEvent(input);
                break;
            case Constants.SW_INPUT_MODE_SWITCH_FOLLOW:
                actions.setRelayLevel(input, logical);
                actions.fireJsEvent(input);
                break;
            default:
                // detached: report only; js event once per press like before
                if (logical) actions.fireJsEvent(input);
                break;
        }
        return true;
    }

    private boolean validInput(int input) {
        return input >= 0 && input < modes.length;
    }
}
