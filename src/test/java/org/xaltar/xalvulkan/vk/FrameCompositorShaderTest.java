package org.xaltar.xalvulkan.vk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameCompositorShaderTest {
    @Test
    void compositionUsesInvertedThenDirectUvs() {
        // Lecture de l'image OpenGL (origine en bas) : UV inversés verticalement.
        assertTrue(FrameCompositor.VERTEX_SHADER.contains("vec2(0.0, 1.0)"));
        assertTrue(FrameCompositor.VERTEX_SHADER.contains("vec2(0.0, -1.0)"));
        // Affichage de la cible réduite (déjà à l'endroit) : UV directs.
        assertTrue(FrameCompositor.VERTEX_SHADER_DIRECT.startsWith("#version 450"));
        assertTrue(FrameCompositor.VERTEX_SHADER_DIRECT.contains("vec2(0.0, 0.0)"));
        assertTrue(FrameCompositor.VERTEX_SHADER_DIRECT.contains("vec2(0.0, 2.0)"));
    }

    @Test
    void upscaleShaderAppliesAdaptiveSharpening() {
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.startsWith("#version 450"));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("layout(push_constant)"));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("params.sourceSize"));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("params.sharpness"));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("cubicWeights("));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("bicubicSample("));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("clamp("));
        assertTrue(FrameCompositor.UPSCALE_FRAGMENT_SHADER.contains("texture(frameTexture"));
    }

    @Test
    void rcasAndComputeShadersArePresent() {
        assertTrue(FrameCompositor.RCAS_FRAGMENT_SHADER.startsWith("#version 450"));
        assertTrue(FrameCompositor.RCAS_FRAGMENT_SHADER.contains("params.sharpness"));
        assertTrue(EasuStage.COMPUTE_SHADER.startsWith("#version 450"));
        assertTrue(EasuStage.COMPUTE_SHADER.contains("local_size_x = 16"));
        assertTrue(EasuStage.COMPUTE_SHADER.contains("imageStore("));
        assertTrue(EasuStage.COMPUTE_SHADER.contains("lanczos2("));
    }

    @Test
    void pboReadbackIsOnByDefault() {
        String previous = System.getProperty("xalvulkan.pbo");
        try {
            System.clearProperty("xalvulkan.pbo");
            assertTrue(FrameCompositor.pboEnabled());
            System.setProperty("xalvulkan.pbo", "false");
            assertFalse(FrameCompositor.pboEnabled());
            System.setProperty("xalvulkan.pbo", "off");
            assertFalse(FrameCompositor.pboEnabled());
            System.setProperty("xalvulkan.pbo", "true");
            assertTrue(FrameCompositor.pboEnabled());
        } finally {
            if (previous == null) {
                System.clearProperty("xalvulkan.pbo");
            } else {
                System.setProperty("xalvulkan.pbo", previous);
            }
        }
    }}
