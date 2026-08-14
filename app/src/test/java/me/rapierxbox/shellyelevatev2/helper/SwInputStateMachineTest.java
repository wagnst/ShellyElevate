package me.rapierxbox.shellyelevatev2.helper;

import static me.rapierxbox.shellyelevatev2.Constants.SW_INPUT_MODE_BUTTON;
import static me.rapierxbox.shellyelevatev2.Constants.SW_INPUT_MODE_DETACHED;
import static me.rapierxbox.shellyelevatev2.Constants.SW_INPUT_MODE_SWITCH_EDGE;
import static me.rapierxbox.shellyelevatev2.Constants.SW_INPUT_MODE_SWITCH_FOLLOW;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class SwInputStateMachineTest {

    private static class RecordingActions implements SwInputStateMachine.Actions {
        final List<String> events = new ArrayList<>();

        @Override public void publishLevel(int input, boolean pressed) { events.add("level:" + input + ":" + pressed); }
        @Override public void toggleRelay(int input) { events.add("toggle:" + input); }
        @Override public void setRelayLevel(int input, boolean on) { events.add("set:" + input + ":" + on); }
        @Override public void fireJsEvent(int input) { events.add("js:" + input); }
        @Override public void buttonEdge(int input, boolean down) { events.add("btn:" + input + ":" + (down ? "down" : "up")); }

        long count(String prefix) {
            return events.stream().filter(e -> e.startsWith(prefix)).count();
        }
    }

    private RecordingActions actions;
    private SwInputStateMachine machine;

    @Before
    public void setUp() {
        actions = new RecordingActions();
        machine = new SwInputStateMachine(2, actions);
    }

    @Test
    public void detachedPublishesLevelsOnly() {
        machine.configure(0, SW_INPUT_MODE_DETACHED, false);
        assertTrue(machine.onEdge(0, true, 0));
        assertTrue(machine.onEdge(0, false, 100));
        assertEquals(List.of("level:0:true", "js:0", "level:0:false"), actions.events);
        assertEquals(0, actions.count("toggle:"));
        assertEquals(0, actions.count("set:"));
        assertEquals(0, actions.count("btn:"));
    }

    @Test
    public void buttonTogglesOnDownOnly() {
        // button is the default mode
        assertTrue(machine.onEdge(0, true, 0));
        assertEquals(List.of("level:0:true", "btn:0:down", "toggle:0", "js:0"), actions.events);

        actions.events.clear();
        assertTrue(machine.onEdge(0, false, 100));
        assertEquals(List.of("level:0:false", "btn:0:up"), actions.events);
    }

    @Test
    public void duplicateEdgeDroppedAtAnyDelay() {
        assertTrue(machine.onEdge(0, true, 0));
        // second delivery of the same physical edge (other source), long after debounce
        assertFalse(machine.onEdge(0, true, 500));
        assertEquals(1, actions.count("toggle:0"));
        assertEquals(1, actions.count("level:0:"));
    }

    @Test
    public void switchEdgeFiresOnEveryEdge() {
        machine.configure(0, SW_INPUT_MODE_SWITCH_EDGE, false);
        assertTrue(machine.onEdge(0, true, 0));
        assertTrue(machine.onEdge(0, false, 100));
        assertTrue(machine.onEdge(0, true, 200));
        assertEquals(3, actions.count("toggle:0"));
        assertEquals(3, actions.count("js:0"));
        assertTrue(actions.events.contains("level:0:true"));
        assertTrue(actions.events.contains("level:0:false"));
    }

    @Test
    public void switchFollowSetsRelayToLevel() {
        machine.configure(0, SW_INPUT_MODE_SWITCH_FOLLOW, false);
        assertTrue(machine.onEdge(0, true, 0));
        assertTrue(machine.onEdge(0, false, 100));
        assertEquals(List.of("level:0:true", "set:0:true", "js:0", "level:0:false", "set:0:false", "js:0"), actions.events);
        assertEquals(0, actions.count("toggle:"));
    }

    @Test
    public void invertFlipsLogicalLevel() {
        machine.configure(0, SW_INPUT_MODE_SWITCH_FOLLOW, true);
        assertTrue(machine.onEdge(0, true, 0));
        assertEquals(List.of("level:0:false", "set:0:false", "js:0"), actions.events);
        assertEquals(Boolean.FALSE, machine.getLevel(0));
    }

    @Test
    public void debounceDropsFastOppositeEdge() {
        assertTrue(machine.onEdge(0, true, 0));
        // opposite edge inside the debounce window is dropped without touching the level
        assertFalse(machine.onEdge(0, false, 10));
        assertEquals(Boolean.TRUE, machine.getLevel(0));
        // the real release later is still accepted
        assertTrue(machine.onEdge(0, false, 200));
        assertEquals(Boolean.FALSE, machine.getLevel(0));
    }

    @Test
    public void bounceBurstSettlesOnFirstEdge() {
        assertTrue(machine.onEdge(0, true, 0));
        assertFalse(machine.onEdge(0, false, 5));  // bounce, debounced
        assertFalse(machine.onEdge(0, true, 8));   // bounce, duplicate level
        assertFalse(machine.onEdge(0, false, 12)); // bounce, debounced
        assertEquals(1, actions.count("toggle:0"));
        assertEquals(Boolean.TRUE, machine.getLevel(0));
        assertTrue(machine.onEdge(0, false, 400));
        assertEquals(Boolean.FALSE, machine.getLevel(0));
    }

    @Test
    public void firstEdgeAlwaysAcceptedEvenUp() {
        assertNull(machine.getLevel(0));
        assertTrue(machine.onEdge(0, false, 0));
        assertEquals(List.of("level:0:false", "btn:0:up"), actions.events);
        assertEquals(0, actions.count("toggle:"));
    }

    @Test
    public void modeChangeWithResetAcceptsNextEdge() {
        assertTrue(machine.onEdge(0, true, 0));
        machine.configure(0, SW_INPUT_MODE_SWITCH_EDGE, false);
        machine.reset(0);
        // same raw level again must not be treated as a duplicate after a reset
        assertTrue(machine.onEdge(0, true, 1000));
        assertEquals(SW_INPUT_MODE_SWITCH_EDGE, machine.getMode(0));
    }

    @Test
    public void inputsAreIndependent() {
        assertTrue(machine.onEdge(0, true, 0));
        assertTrue(machine.onEdge(1, true, 5));
        assertEquals(1, actions.count("toggle:0"));
        assertEquals(1, actions.count("toggle:1"));
        assertEquals(Boolean.TRUE, machine.getLevel(0));
        assertEquals(Boolean.TRUE, machine.getLevel(1));
    }

    @Test
    public void detachedFiresJsOncePerPress() {
        machine.configure(0, SW_INPUT_MODE_DETACHED, false);
        assertTrue(machine.onEdge(0, false, 0));
        assertTrue(machine.onEdge(0, true, 100));
        assertTrue(machine.onEdge(0, false, 200));
        assertEquals(1, actions.count("js:0"));
    }

    @Test
    public void invalidInputIndexRejected() {
        assertFalse(machine.onEdge(5, true, 0));
        assertFalse(machine.onEdge(-1, true, 0));
        assertNull(machine.getLevel(5));
        assertEquals(0, actions.events.size());
    }

    @Test
    public void buttonModeIsDefault() {
        assertEquals(SW_INPUT_MODE_BUTTON, machine.getMode(0));
        assertEquals(SW_INPUT_MODE_BUTTON, machine.getMode(1));
    }
}
