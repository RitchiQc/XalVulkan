package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.LongBuffer;
import java.util.OptionalDouble;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Sampler Vulkan du backend Blaze3D. */
final class BlazeSampler extends GpuSampler {
    private static final java.util.Set<BlazeSampler> LIVE =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    long handle;
    private final AddressMode addressU;
    private final AddressMode addressV;
    private final FilterMode min;
    private final FilterMode mag;
    private final int anisotropy;
    private final OptionalDouble maxLod;
    private boolean closed;

    BlazeSampler(VulkanContext context, AddressMode addressU, AddressMode addressV,
            FilterMode min, FilterMode mag, int anisotropy, OptionalDouble maxLod,
            boolean anisotropySupported) {
        this.addressU = addressU;
        this.addressV = addressV;
        this.min = min;
        this.mag = mag;
        this.anisotropy = anisotropy;
        this.maxLod = maxLod;
        create(context, anisotropySupported);
        LIVE.add(this);
    }

    /** Cree le VkSampler (constructeur et recreation apres perte de device). */
    private void create(VulkanContext context, boolean anisotropySupported) {
        try (MemoryStack stack = stackPush()) {
            VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(BlazeState.filter(mag.name()))
                    .minFilter(BlazeState.filter(min.name()))
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR)
                    .addressModeU(BlazeState.addressMode(addressU.name()))
                    .addressModeV(BlazeState.addressMode(addressV.name()))
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .anisotropyEnable(anisotropySupported && anisotropy > 1)
                    .maxAnisotropy(Math.max(1, Math.min(anisotropy, 16)))
                    .maxLod(maxLod.isPresent() ? (float) maxLod.getAsDouble() : 0.0f);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateSampler(context.device(), info, null, out),
                    "vkCreateSampler (blaze)");
            handle = out.get(0);
        }
    }

    /** Recree tous les samplers vivants sur le nouveau device. */
    static void recreateAll(VulkanContext context) {
        for (BlazeSampler sampler : new java.util.ArrayList<>(LIVE)) {
            if (sampler.closed) {
                LIVE.remove(sampler);
                continue;
            }
            try {
                sampler.create(context, BlazeFeatures.anisotropy);
            } catch (Throwable error) {
                LIVE.remove(sampler);
            }
        }
    }

    @Override
    public AddressMode getAddressModeU() {
        return addressU;
    }

    @Override
    public AddressMode getAddressModeV() {
        return addressV;
    }

    @Override
    public FilterMode getMinFilter() {
        return min;
    }

    @Override
    public FilterMode getMagFilter() {
        return mag;
    }

    @Override
    public int getMaxAnisotropy() {
        return anisotropy;
    }

    @Override
    public OptionalDouble getMaxLod() {
        return maxLod;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        LIVE.remove(this);
        VulkanContext context = Blaze.context();
        if (context != null) {
            context.waitIdle();
            Blaze.invalidateDescriptors();
            vkDestroySampler(context.device(), handle, null);
        }
    }
}
