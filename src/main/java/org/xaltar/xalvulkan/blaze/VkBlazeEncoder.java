package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.*;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.*;
import com.mojang.blaze3d.textures.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.function.Supplier;

/** Encodeur Blaze3D Vulkan — socle 2.0 : {@code writeToBuffer} et fences marchent ; le reste (render passes, uploads, copies, présentation = Phase 2.1) déclenche le repli OpenGL. */
final class VkBlazeEncoder implements CommandEncoder {
    private final VulkanContext context;
    private boolean closed;

    VkBlazeEncoder(VkBlazeDevice device, VulkanContext context) {
        this.context = context;
    }

    void close() {
        closed = true;
    }

    private <T> T pending(String operation, T fallback) {
        if (!closed) {
            Blaze.fail(new UnsupportedOperationException("Blaze3D Vulkan : " + operation + " (Phase 2.1)"));
        }
        return fallback;
    }

    @Override
    public RenderPass createRenderPass(Supplier<String> label, GpuTextureView color, java.util.OptionalInt clear) {
        return pending("createRenderPass", noopPass());
    }

    @Override
    public RenderPass createRenderPass(Supplier<String> label, GpuTextureView color, java.util.OptionalInt clear,
            GpuTextureView depth, java.util.OptionalDouble clearDepth) {
        return pending("createRenderPass", noopPass());
    }

    @Override public void clearColorTexture(GpuTexture t, int color) { pending("clearColorTexture", null); }

    @Override public void clearColorAndDepthTextures(GpuTexture c, int cv, GpuTexture d, double dv) {
        pending("clearColorAndDepthTextures", null);
    }

    @Override public void clearColorAndDepthTextures(GpuTexture c, int cv, GpuTexture d, double dv,
            int x, int y, int w, int h) { pending("clearColorAndDepthTextures", null); }

    @Override public void clearDepthTexture(GpuTexture t, double depth) { pending("clearDepthTexture", null); }

    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        if (slice.buffer() instanceof BlazeResources.BlazeBuffer buffer) {
            ByteBuffer source = data.duplicate();
            ByteBuffer target = buffer.view.duplicate();
            target.position((int) slice.offset());
            target.put(source.array(), source.arrayOffset() + source.position(),
                    (int) Math.min(source.remaining(), slice.length()));
            return;
        }
        pending("writeToBuffer", null);
    }

    @Override public GpuBuffer.MappedView mapBuffer(GpuBuffer b, boolean r, boolean w) { return pending("mapBuffer", null); }
    @Override public GpuBuffer.MappedView mapBuffer(GpuBufferSlice s, boolean r, boolean w) { return pending("mapBuffer", null); }
    @Override public void copyToBuffer(GpuBufferSlice s, GpuBufferSlice d) { pending("copyToBuffer", null); }
    @Override public void writeToTexture(GpuTexture t, NativeImage i) { pending("writeToTexture", null); }

    @Override public void writeToTexture(GpuTexture t, NativeImage i, int mip, int layer, int x, int y,
            int w, int h, int sx, int sy) { pending("writeToTexture", null); }

    @Override public void writeToTexture(GpuTexture t, ByteBuffer d, NativeImage.Format f, int mip, int layer,
            int x, int y, int w, int h) { pending("writeToTexture", null); }

    @Override public void copyTextureToBuffer(GpuTexture t, GpuBuffer b, long o, Runnable cb, int mip) {
        pending("copyTextureToBuffer", null);
    }

    @Override public void copyTextureToBuffer(GpuTexture t, GpuBuffer b, long o, Runnable cb, int mip,
            int x, int y, int w, int h) { pending("copyTextureToBuffer", null); }

    @Override public void copyTextureToTexture(GpuTexture s, GpuTexture d, int mip, int x, int y, int w, int h,
            int sx, int sy) { pending("copyTextureToTexture", null); }

    @Override public void presentTexture(GpuTextureView t) { pending("presentTexture", null); }
    @Override public GpuFence createFence() { return new BlazeResources.BlazeFence(context); }
    @Override public GpuQuery timerQueryBegin() { return pending("timerQueryBegin", null); }
    @Override public void timerQueryEnd(GpuQuery q) {}

    private static RenderPass noopPass() {
        return new RenderPass() {
            @Override public void pushDebugGroup(Supplier<String> l) {}
            @Override public void popDebugGroup() {}
            @Override public void setPipeline(RenderPipeline p) {}
            @Override public void bindTexture(String n, GpuTextureView t, GpuSampler s) {}
            @Override public void setUniform(String n, GpuBuffer b) {}
            @Override public void setUniform(String n, GpuBufferSlice s) {}
            @Override public void enableScissor(int x, int y, int w, int h) {}
            @Override public void disableScissor() {}
            @Override public void setVertexBuffer(int slot, GpuBuffer b) {}
            @Override public void setIndexBuffer(GpuBuffer b, com.mojang.blaze3d.vertex.VertexFormat.IndexType t) {}
            @Override public void drawIndexed(int base, int first, int count, int instances) {}
            @Override public <T> void drawMultipleIndexed(Collection<Draw<T>> draws, GpuBuffer index,
                    com.mojang.blaze3d.vertex.VertexFormat.IndexType type, Collection<String> dynamic, T extra) {}
            @Override public void draw(int first, int count) {}
            @Override public void close() {}
        };
    }
}
