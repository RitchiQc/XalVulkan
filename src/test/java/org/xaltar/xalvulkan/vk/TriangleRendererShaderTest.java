package org.xaltar.xalvulkan.vk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TriangleRendererShaderTest {
    @Test
    void shadersUseGlsl450WithMainEntryPoint() {
        assertTrue(TriangleRenderer.VERTEX_SHADER.startsWith("#version 450"));
        assertTrue(TriangleRenderer.VERTEX_SHADER.contains("void main()"));
        assertTrue(TriangleRenderer.VERTEX_SHADER.contains("gl_VertexIndex"));
        assertTrue(TriangleRenderer.VERTEX_SHADER.contains("layout(push_constant)"));
        assertTrue(TriangleRenderer.VERTEX_SHADER.contains("push.time"));
        assertTrue(TriangleRenderer.FRAGMENT_SHADER.startsWith("#version 450"));
        assertTrue(TriangleRenderer.FRAGMENT_SHADER.contains("void main()"));
        assertTrue(TriangleRenderer.FRAGMENT_SHADER.contains("outColor"));
    }
}
