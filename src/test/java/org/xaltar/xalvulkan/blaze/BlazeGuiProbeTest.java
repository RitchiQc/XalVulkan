package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderPipelines;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

class BlazeGuiProbeTest {
    @Test
    void probeAnimateBlit() {
        var p = RenderPipelines.ANIMATE_SPRITE_BLIT;
        System.out.println("ANIM elements=" + p.getVertexFormat().getElements()
                + " names=" + p.getVertexFormat().getElementAttributeNames()
                + " mode=" + p.getVertexFormatMode()
                + " shaders=" + p.getVertexShader() + "/" + p.getFragmentShader()
                + " samplers=" + p.getSamplers()
                + " uniforms=" + p.getUniforms()
                + " depth=" + p.wantsDepthTexture()
                + " cull=" + p.isCull()
                + " blend=" + p.getBlendFunction());
    }

    @Test
    void probeGuiPipeline() throws Exception {
        var pipeline = RenderPipelines.GUI;
        VertexFormat format = pipeline.getVertexFormat();
        System.out.println("PROBE elements=" + format.getElements());
        System.out.println("PROBE names=" + format.getElementAttributeNames());
        System.out.println("PROBE vertexShader=" + pipeline.getVertexShader());
        System.out.println("PROBE samplers=" + pipeline.getSamplers());
        System.out.println("PROBE uniforms=" + pipeline.getUniforms());
        Map<String, Integer> locations = new HashMap<>();
        for (int i = 0; i < format.getElements().size(); i++) {
            locations.put(format.getElementAttributeNames().get(i), i);
        }
        String source;
        try (InputStream in = getClass().getResourceAsStream("/assets/minecraft/shaders/core/gui.vsh")) {
            if (in == null) {
                System.out.println("PROBE shader introuvable dans le classpath de test");
                return;
            }
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, Integer> bindings = new HashMap<>();
        for (int i = 0; i < pipeline.getSamplers().size(); i++) {
            bindings.put(pipeline.getSamplers().get(i), i);
        }
        int next = pipeline.getSamplers().size();
        for (var u : pipeline.getUniforms()) {
            bindings.put(u.name(), next++);
        }
        System.out.println("PROBE bindings=" + bindings);
        System.out.println("PROBE patched:\n" + BlazeShaders.patch(source, true, bindings, locations));
    }
}