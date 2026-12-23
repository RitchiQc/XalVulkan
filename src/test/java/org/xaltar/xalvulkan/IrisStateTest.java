package org.xaltar.xalvulkan;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrisStateTest {
    @Test
    void disabled_shaders_ignore_the_selected_pack() {
        assertFalse(IrisState.shadersActive(List.of(
                "shaderpack=ComplementaryReimagined_r5.10_PhotonSky.zip",
                "enableShaders=false")));
    }

    @Test
    void enabled_shaders_with_a_pack_are_active() {
        assertTrue(IrisState.shadersActive(List.of(
                "shaderpack=ComplementaryReimagined_r5.10_PhotonSky.zip",
                "enableShaders=true")));
    }

    @Test
    void off_or_empty_pack_is_never_active() {
        assertFalse(IrisState.shadersActive(List.of("shaderpack=(off)", "enableShaders=true")));
        assertFalse(IrisState.shadersActive(List.of("shaderpack=off", "enableShaders=true")));
        assertFalse(IrisState.shadersActive(List.of("shaderpack=", "enableShaders=true")));
        assertFalse(IrisState.shadersActive(List.of("enableShaders=true")));
    }

    @Test
    void missing_enable_key_keeps_the_historical_behaviour() {
        assertTrue(IrisState.shadersActive(List.of("shaderpack=BSL_v10.zip")));
        assertFalse(IrisState.shadersActive(List.of("shaderpack=(off)")));
    }

    @Test
    void keys_are_case_insensitive_and_other_lines_are_ignored() {
        assertTrue(IrisState.shadersActive(List.of(
                "# commentaire",
                "someOption=1",
                "ShaderPack=BSL_v10.zip",
                "enableshaders=TRUE")));
    }
}
