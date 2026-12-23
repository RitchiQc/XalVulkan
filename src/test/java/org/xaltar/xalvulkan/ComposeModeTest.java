package org.xaltar.xalvulkan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComposeModeTest {
    @Test
    void parses_the_flag_values() {
        assertEquals(ComposeMode.OFF, ComposeMode.parse(null));
        assertEquals(ComposeMode.OFF, ComposeMode.parse(" "));
        assertEquals(ComposeMode.OFF, ComposeMode.parse("false"));
        assertEquals(ComposeMode.ON, ComposeMode.parse("true"));
        assertEquals(ComposeMode.ON, ComposeMode.parse("1"));
        assertEquals(ComposeMode.ON, ComposeMode.parse("on"));
        assertEquals(ComposeMode.AUTO, ComposeMode.parse("auto"));
        assertEquals(ComposeMode.AUTO, ComposeMode.parse(" AUTO "));
        assertEquals(ComposeMode.AUTO_SHADERS, ComposeMode.parse("auto-shaders"));
        assertEquals(ComposeMode.AUTO_SHADERS, ComposeMode.parse("AUTOSHADERS"));
    }

    @Test
    void off_mode_keeps_the_historical_upscale_only_behaviour() {
        assertFalse(ComposeMode.OFF.requestsComposition(false, true));
        assertFalse(ComposeMode.OFF.composes(false, true, false));
        assertTrue(ComposeMode.OFF.requestsComposition(true, false));
        assertTrue(ComposeMode.OFF.composes(true, false, false));
        assertFalse(ComposeMode.OFF.watchesIris());
    }

    @Test
    void on_mode_still_ignores_a_forced_one_to_one_without_compose_force() {
        assertTrue(ComposeMode.ON.requestsComposition(false, false));
        assertFalse(ComposeMode.ON.composes(false, false, false));
        assertTrue(ComposeMode.ON.composes(false, false, true));
        assertTrue(ComposeMode.ON.composes(true, false, false));
    }

    @Test
    void auto_mode_no_longer_composes_a_one_to_one_with_shaders() {
        assertFalse(ComposeMode.AUTO.requestsComposition(false, true));
        assertFalse(ComposeMode.AUTO.composes(false, true, true));
        assertTrue(ComposeMode.AUTO.composes(true, false, false));
        assertTrue(ComposeMode.AUTO.watchesIris());
    }

    @Test
    void auto_shaders_mode_keeps_the_previous_hot_switch_behaviour() {
        assertTrue(ComposeMode.AUTO_SHADERS.requestsComposition(false, true));
        assertTrue(ComposeMode.AUTO_SHADERS.composes(false, true, false));
        assertFalse(ComposeMode.AUTO_SHADERS.composes(false, false, true));
        assertTrue(ComposeMode.AUTO_SHADERS.composes(true, false, false));
        assertTrue(ComposeMode.AUTO_SHADERS.watchesIris());
    }
}

