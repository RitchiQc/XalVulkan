package org.xaltar.xalvulkan.sodium;

import com.mojang.blaze3d.buffers.GpuBuffer;

/** Implemente par les GlBuffer de Sodium (mixin) : buffer Vulkan associe. */
public interface SodiumVkBuffer {
    GpuBuffer xalvulkan$buffer();

    void xalvulkan$buffer(GpuBuffer buffer);
}