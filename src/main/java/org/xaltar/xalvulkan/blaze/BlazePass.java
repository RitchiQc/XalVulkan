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
    private static final boolean NO_DRAW = System.getenv("XALVULKAN_BLAZE_NODRAW") != null;
    private static final boolean NO_SCISSOR = System.getenv("XALVULKAN_BLAZE_NOSCISSOR") != null;
    private static final boolean POS_VIEW = System.getenv("XALVULKAN_BLAZE_POSVIEW") != null;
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
    private final Map<String, Long> views = new HashMap<>();
    private final Map<String, Long> samplers = new HashMap<>();
    private final Map<String, long[]> uniforms = new HashMap<>();
    private int bindTrace;
    private int bindTexTrace;
    private int vdump;
    private int guiDump;
    private int scissorTrace;
    private int drawTrace;
    private int indexTrace;
    private BlazeResources.BlazeBuffer lastVertex;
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
        dirty = true;
        bound = false;
        Blaze.trace("pipeline lie " + renderPipeline.getLocation());
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        try (MemoryStack stack = stackPush()) {
            VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
            viewport.get(0).x(0f).y(0f).width(width).height(height).minDepth(0f).maxDepth(1f);
            vkCmdSetViewport(cmd, 0, viewport);
            VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
            rect.get(0).offset(o -> o.x(scissorX).y(scissorY))
                    .extent(e -> e.width(scissorW).height(scissorH));
            vkCmdSetScissor(cmd, 0, rect);
        }
    }


    @Override
    public void bindTexture(String name, GpuTextureView texture, GpuSampler sampler) {
        if (!usable()) {
            return;
        }
        if (!(texture instanceof BlazeTextures.BlazeTextureView view)
                || !(sampler instanceof BlazeSampler blaze)) {
            Blaze.fail(new IllegalStateException("texture ou sampler etranger au backend Vulkan"));
            return;
        }
        views.put(name, view.view);
        samplers.put(name, blaze.handle);
        if (Blaze.traceEnabled() && view.texture.getLabel() != null
                && view.texture.getLabel().contains("default") && bindTexTrace++ < 20) {
            Blaze.trace("bindTexture " + name + " view " + view.view + " tex " + view.texture.getLabel()
                    + " sampler " + blaze.handle + " pipeline " + (pipeline == null ? "?"
                    : pipeline.source().getLocation()) + " pass " + width + "x" + height);
        }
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
        if (!(slice.buffer() instanceof BlazeResources.BlazeBuffer buffer)) {
            Blaze.fail(new IllegalStateException("uniform etranger au backend Vulkan"));
            return;
        }
        uniforms.put(name, enc.snapshotUniform(buffer, slice.offset(), slice.length()));
        dumpUbo(name, buffer, slice.offset(), slice.length());
        dirty = true;
    }

    private static final Map<String, Integer> DUMP_COUNTS = new HashMap<>();

    private static void dumpUbo(String name, BlazeResources.BlazeBuffer buffer, long offset, long length) {
        if (!Blaze.traceEnabled()) {
            return;
        }
        if (!name.equals("Projection") && !name.equals("DynamicTransforms")
                && !name.equals("SpriteAnimationInfo")) {
            return;
        }
        int dumpCount = DUMP_COUNTS.merge(name, 1, Integer::sum);
        if (dumpCount > 3 && (dumpCount <= 2500 || dumpCount % 50 != 0)) {
            return;
        }
        java.nio.ByteBuffer data = buffer.view.duplicate();
        data.order(java.nio.ByteOrder.nativeOrder());
        data.position((int) offset);
        StringBuilder sb = new StringBuilder("ubo#" + dumpCount + " " + name + " @" + offset + " len " + length + " :");
        for (int i = 0; i < 36 && (i + 1) * 4 <= length && data.remaining() >= 4; i++) {
            sb.append(' ').append(String.format("%.4f", data.getFloat()));
        }
        Blaze.trace(sb.toString());
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        if (!usable() || NO_SCISSOR) {
            return;
        }
        if (scissorTrace++ < 12) {
            Blaze.trace("scissor " + x + " " + y + " " + width + " " + height);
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
        lastVertex = blaze;
        try (MemoryStack stack = stackPush()) {
            vkCmdBindVertexBuffers(cmd, slot, stack.longs(blaze.buffer), stack.longs(0L));
        }
        if (bindTrace++ < 6) {
            Blaze.trace("bind vertex slot " + slot + " stride-size " + blaze.size());
        }
        if (vdump++ < 3) {
            StringBuilder sb = new StringBuilder("vbuf " + blaze.size() + " :");
            java.nio.ByteBuffer data = blaze.view.duplicate();
            for (int i = 0; i < 32 && i < data.capacity(); i++) {
                sb.append(' ').append(String.format("%02x", data.get(i) & 0xFF));
            }
            Blaze.trace(sb.toString());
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
        if (bindTrace++ < 6) {
            Blaze.trace("bind index bytes " + type.bytes + " size " + blaze.size());
        }
    }

    private boolean flush() {
        if (pipeline == null) {
            return false;
        }
        if (lastVertex != null && guiDump < 4 && Blaze.traceEnabled()
                && String.valueOf(pipeline.source().getLocation()).contains("gui_textured")) {
            guiDump++;
            java.nio.ByteBuffer vd = lastVertex.view.duplicate();
            vd.order(java.nio.ByteOrder.nativeOrder());
            StringBuilder vsb = new StringBuilder("vbuf gui_textured " + lastVertex.size() + " :");
            for (int i = 0; i < 36 && i < vd.capacity(); i++) {
                vsb.append(' ').append(String.format("%02x", vd.get(i) & 0xFF));
            }
            Blaze.trace(vsb.toString());
        }
        try {
            if (dirty) {
                enc.updateDescriptors(pipeline, set, views, samplers, uniforms);
                dirty = false;
                bound = false;
            }
            if (!bound) {
                if (System.getenv("XALVULKAN_BLAZE_NODESCSET") == null) {
                    try (MemoryStack stack = stackPush()) {
                        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout(), 0,
                                stack.longs(set), null);
                    }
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
        if (!flush() || NO_DRAW) {
            return;
        }
        Blaze.trace("drawIndexed " + indexCount + " instances " + instanceCount);
        vkCmdDrawIndexed(cmd, indexCount, Math.max(1, instanceCount), firstIndex, baseVertex, 0);
        if (indexTrace++ < 6) {
            Blaze.trace("  (index trace)");
        }
    }

    @Override
    public void draw(int firstVertex, int vertexCount) {
        if (!usable()) {
            return;
        }
        if (!flush() || NO_DRAW) {
            return;
        }
        if (drawTrace++ < 8) {
            Blaze.trace("draw " + vertexCount + " first " + firstVertex);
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
            if (!flush() || NO_DRAW) {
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
        try {
            vkCmdEndRenderPass(cmd);
            enc.endRenderPass();
            enc.submitAndWait();
        } finally {
            enc.unlockFrame();
        }
    }
}
