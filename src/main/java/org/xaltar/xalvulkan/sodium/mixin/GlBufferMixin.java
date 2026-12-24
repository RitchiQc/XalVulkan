package org.xaltar.xalvulkan.sodium.mixin;

import com.mojang.blaze3d.buffers.GpuBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBuffer;
import org.lwjgl.opengl.GL20C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.xaltar.xalvulkan.sodium.SodiumVk;
import org.xaltar.xalvulkan.sodium.SodiumVkBuffer;

/** GlBuffer de Sodium : plus de handle GL quand le backend Vulkan est actif, un buffer Vulkan est attache. */
@Mixin(value = GlBuffer.class, remap = false)
public abstract class GlBufferMixin implements SodiumVkBuffer {
    @Unique
    private GpuBuffer xalvulkan$gpu;

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGenBuffers()I"))
    private int xalvulkan$genHandle() {
        return SodiumVk.active() ? 0 : GL20C.glGenBuffers();
    }

    @Override
    public GpuBuffer xalvulkan$buffer() {
        return this.xalvulkan$gpu;
    }

    @Override
    public void xalvulkan$buffer(GpuBuffer buffer) {
        this.xalvulkan$gpu = buffer;
    }
}