package org.xaltar.xalvulkan.blaze;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlazeShadersTest {
    @Test
    void addsBindingToSamplerUniform() {
        String glsl = "#version 150\nuniform sampler2D Sampler0;\nvoid main() {}\n";
        String patched = BlazeShaders.patch(glsl, false, Map.of("Sampler0", 0), null);
        assertTrue(patched.contains("layout(set = 0, binding = 0) uniform sampler2D Sampler0;"));
    }

    @Test
    void addsBindingToUniformBlock() {
        String glsl = "#version 150\nlayout(std140) uniform Globals { mat4 Proj; } GlobalInfo;\n";
        String patched = BlazeShaders.patch(glsl, false, Map.of("GlobalInfo", 1), null);
        assertTrue(patched.contains("layout(std140, set = 0, binding = 1) uniform Globals"));
        assertFalse(patched.contains("std140) uniform Globals"));
    }

    @Test
    void addsLocationToVertexInputs() {
        String glsl = "#version 150\nin vec3 Position;\nin vec4 Color;\nvoid main() {}\n";
        String patched = BlazeShaders.patch(glsl, true, null, Map.of("Position", 0, "Color", 1));
        assertTrue(patched.contains("layout(location = 0) in vec3 Position;"));
        assertTrue(patched.contains("layout(location = 1) in vec4 Color;"));
    }

    @Test
    void remapsGlPositionDepthToVulkanRange() {
        String glsl = "#version 150\nvoid main() {\n    gl_Position = ProjMat * vec4(Position, 1.0);\n}\n";
        String patched = BlazeShaders.patch(glsl, true, null, null);
        assertTrue(patched.contains(
                "gl_Position = ProjMat * vec4(Position, 1.0); gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5;"));
        assertFalse(BlazeShaders.patch(glsl, false, null, null).contains("gl_Position.z ="));
    }

    @Test
    void leavesUnknownUniformsUntouched() {
        String glsl = "#version 150\nuniform float Unused;\n";
        String patched = BlazeShaders.patch(glsl, false, Map.of("Sampler0", 0), null);
        assertTrue(patched.contains("uniform float Unused;"));
    }
}
