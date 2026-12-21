package org.xaltar.xalvulkan.vk;

import org.junit.jupiter.api.Test;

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
}
