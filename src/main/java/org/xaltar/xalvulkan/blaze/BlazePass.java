package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * {@code RenderPass} Vulkan : enregistre dans le command buffer de la frame. Viewport plein
 * cadre à hauteur négative (convention OpenGL, Y vers le haut), scissor en coordonnées
 * haut-gauche (comme Blaze3D), descripteurs mis à jour à la demande avant chaque draw.
 */
final class BlazePass implements RenderPass {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private final VkBlazeEncoder enc;
    private final VkCommandBuffer cmd;
    private final int width;
    private final int height;
    private final int colorFormat;
    private final int depthFormat;
    private BlazePipelines.Pipeline pipeline;
    private long set;
    private boolean bound;
    private boolean dirty;
    private boolean closed;
    private final Map<Integer, Long> views = new HashMap<>();
    private final Map<Integer, Long> samplers = new HashMap<>();
    private final Map<Integer, long[]> uniforms = new HashMap<>();
    private int scissorX;
    private int scissorY;
    private int scissorW;
    private int scissorH;

    BlazePass(VkBlazeEncoder enc, VkCommandBuffer cmd, int width, int height,
            int colorFormat, int depthFormat) {
        this.enc = enc;
        this.cmd = cmd;
        this.width = width;
        this.height = height;
        this.colorFormat = colorFormat;
        this.depthFormat = depthFormat;
        this.scissorW = width;
        this.scissorH = height;
    }

    private boolean usable() {
        return !closed && !Blaze.failed();
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("render pass Blaze3D déjà fermée");
        }
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
    }

    @Override
    public void popDebugGroup() {
    }

    @Override
    public void setPipeline(RenderPipeline renderPipeline) {
        if (!usable()) {
            return;
        }
        try {
            pipelineStep(renderPipeline);
        } catch (Throwable error) {
            Blaze.fail(error);
        }
    }

    private void pipelineStep(RenderPipeline renderPipeline) {
        long startNanos = System.nanoTime();
        BlazePipelines.Pipeline next = BlazePipelines.pipeline(enc.context(),
                enc.currentRenderPassHandle(), colorFormat, depthFormat, renderPipeline);
        if (next == pipeline) {
            return;
        }
        pipeline = next;
        LOG.info("Blaze3D Vulkan : pipeline " + renderPipeline.getLocation() + " compile en "
                + (System.nanoTime() - startNanos) / 1_000_000 + " ms");
        set = enc.descriptorSet(pipeline);
        views.clear();
        samplers.clear();
        uniforms.clear();
        dirty = false;
        bound = false;
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        try (MemoryStack stack = stackPush()) {
            VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
            viewport.get(0).x(0f).y(height).width(width).height(-height).minDepth(0f).maxDepth(1f);
            vkCmdSetViewport(cmd, 0, viewport);
            VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
            rect.get(0).offset(o -> o.x(scissorX).y(scissorY))
                    .extent(e -> e.width(scissorW).height(scissorH));
            vkCmdSetScissor(cmd, 0, rect);
        }
    }

    private int binding(String name) {
        if (pipeline == null) {
            throw new IllegalStateException("aucun pipeline lié avant " + name);
        }
        return pipeline.binding(name);
    }

    @Override
    public void bindTexture(String name, GpuTextureView texture, GpuSampler sampler) {
        if (!usable()) {
            return;
        }
        int index = binding(name);
        if (index < 0) {
            return;
        }
        if (!(texture instanceof BlazeTextures.BlazeTextureView view)
                || !(sampler instanceof BlazeSampler blaze)) {
            Blaze.fail(new IllegalStateException("texture ou sampler etranger au backend Vulkan"));
            return;
        }
        views.put(index, view.view);
        samplers.put(index, blaze.handle);
        dirty = true;
    }

    @Override
    public void setUniform(String name, GpuBuffer buffer) {
        setUniform(name, buffer.slice(0L, buffer.size()));
    }

    @Override
    public void setUniform(String name, GpuBufferSlice slice) {
        if (!usable()) {
            return;
        }
        int index = binding(name);
        if (index < 0) {
            return;
        }
        if (!(slice.buffer() instanceof BlazeResources.BlazeBuffer buffer)) {
            Blaze.fail(new IllegalStateException("uniform etranger au backend Vulkan"));
            return;
        }
        uniforms.put(index, new long[] {buffer.buffer, slice.offset(), slice.length()});
        dirty = true;
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        if (!usable()) {
            return;
        }
        scissorX = Math.max(0, x);
        scissorY = Math.max(0, y);
        scissorW = Math.max(0, Math.min(width, this.width - scissorX));
        scissorH = Math.max(0, Math.min(height, this.height - scissorY));
        applyScissor();
    }

    @Override
    public void disableScissor() {
        if (!usable()) {
            return;
        }
        scissorX = 0;
        scissorY = 0;
        scissorW = width;
        scissorH = height;
        applyScissor();
    }

    private void applyScissor() {
        try (MemoryStack stack = stackPush()) {
            VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
            rect.get(0).offset(o -> o.x(scissorX).y(scissorY))
                    .extent(e -> e.width(scissorW).height(scissorH));
            vkCmdSetScissor(cmd, 0, rect);
        }
    }

    @Override
    public void setVertexBuffer(int slot, GpuBuffer buffer) {
        if (!usable()) {
            return;
        }
        if (!(buffer instanceof BlazeResources.BlazeBuffer blaze)) {
            Blaze.fail(new IllegalStateException("buffer etranger au backend Vulkan"));
            return;
        }
        try (MemoryStack stack = stackPush()) {
            vkCmdBindVertexBuffers(cmd, slot, stack.longs(blaze.buffer), stack.longs(0L));
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, VertexFormat.IndexType type) {
        if (!usable()) {
            return;
        }
        if (!(buffer instanceof BlazeResources.BlazeBuffer blaze)) {
            Blaze.fail(new IllegalStateException("buffer etranger au backend Vulkan"));
            return;
        }
        vkCmdBindIndexBuffer(cmd, blaze.buffer, 0L, BlazeState.indexType(type.bytes));
    }

    private boolean flush() {
        if (pipeline == null) {
            return false;
        }
        try {
            if (dirty) {
                enc.updateDescriptors(pipeline, set, views, samplers, uniforms);
                dirty = false;
                bound = false;
            }
            if (!bound) {
                try (MemoryStack stack = stackPush()) {
                    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout(), 0,
                            stack.longs(set), null);
                }
                bound = true;
            }
            return true;
        } catch (Throwable error) {
            Blaze.fail(error);
            return false;
        }
    }

    @Override
    public void drawIndexed(int baseVertex, int firstIndex, int indexCount, int instanceCount) {
        if (!usable()) {
            return;
        }
        if (!flush()) {
            return;
        }
        vkCmdDrawIndexed(cmd, indexCount, Math.max(1, instanceCount), firstIndex, baseVertex, 0);
    }

    @Override
    public void draw(int firstVertex, int vertexCount) {
        if (!usable()) {
            return;
        }
        if (!flush()) {
            return;
        }
        vkCmdDraw(cmd, vertexCount, 1, firstVertex, 0);
    }

    @Override
    public <T> void drawMultipleIndexed(Collection<Draw<T>> draws, GpuBuffer indexBuffer,
            VertexFormat.IndexType indexType, Collection<String> dynamicUniforms, T extra) {
        if (!usable()) {
            return;
        }
        for (Draw<T> draw : draws) {
            GpuBuffer indices = draw.indexBuffer() != null ? draw.indexBuffer() : indexBuffer;
            VertexFormat.IndexType type = draw.indexType() != null ? draw.indexType() : indexType;
            setIndexBuffer(indices, type);
            setVertexBuffer(draw.slot(), draw.vertexBuffer());
            if (draw.uniformUploaderConsumer() != null) {
                draw.uniformUploaderConsumer().accept(extra, this::setUniform);
            }
            if (!flush()) {
                return;
            }
            vkCmdDrawIndexed(cmd, draw.indexCount(), 1, draw.firstIndex(), 0, 0);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        vkCmdEndRenderPass(cmd);
        enc.endRenderPass();
    }
}
