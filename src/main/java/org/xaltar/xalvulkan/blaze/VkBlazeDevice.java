package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * {@code GpuDevice} Vulkan du backend Blaze3D natif (Phase 2.0) : création des ressources
 * (textures, buffers, samplers, fences) sur le {@link VulkanContext} de XalVulkan. Les
 * opérations de rendu (encodeur, render passes, présentation) arrivent en Phase 2.1 et
 * déclenchent en attendant le repli OpenGL.
 */
final class VkBlazeDevice implements GpuDevice {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private int textureCount;
    private final VulkanContext context;
    private final VkBlazeEncoder encoder;
    private boolean closed;

    private VkBlazeDevice(VulkanContext context) {
        this.context = context;
        readFeatures(context);
        this.encoder = new VkBlazeEncoder(this, context);
        Blaze.encoder(this.encoder);
    }

    private static void readFeatures(VulkanContext context) {
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceFeatures features = VkPhysicalDeviceFeatures.calloc(stack);
            vkGetPhysicalDeviceFeatures(context.physical(), features);
            BlazeFeatures.wireframe = features.fillModeNonSolid();
            BlazeFeatures.anisotropy = features.samplerAnisotropy();
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(context.physical(), properties);
            BlazeFeatures.maxAnisotropy = properties.limits().maxSamplerAnisotropy();
        }
    }

    static VkBlazeDevice create() {
        VulkanContext context = Blaze.context();
        if (context == null) {
            throw new IllegalStateException("contexte Vulkan absent (sonde non exécutée)");
        }
        return new VkBlazeDevice(context);
    }

    VulkanContext context() {
        return context;
    }

    @Override
    public CommandEncoder createCommandEncoder() {
        return encoder;
    }

    @Override
    public GpuSampler createSampler(AddressMode addressU, AddressMode addressV,
            FilterMode min, FilterMode mag, int anisotropy, OptionalDouble maxLod) {
        try {
            return new BlazeSampler(context, addressU, addressV, min, mag, anisotropy, maxLod,
                    BlazeFeatures.anisotropy);
        } catch (Throwable error) {
            Blaze.logFailure("createSampler " + addressU + "/" + addressV + " " + min + "/" + mag
                    + " aniso " + anisotropy + " maxLod " + maxLod, error);
            throw error;
        }
    }

    @Override
    public GpuTexture createTexture(Supplier<String> label, int usage, TextureFormat format,
            int width, int height, int depthOrLayers, int mipLevels) {
        return createTexture(label.get(), usage, format, width, height, depthOrLayers, mipLevels);
    }

    @Override
    public GpuTexture createTexture(String label, int usage, TextureFormat format,
            int width, int height, int depthOrLayers, int mipLevels) {
        int index = textureCount++;
        Blaze.step("texture #" + (index + 1) + " " + label + " " + width + "x" + height);
        if (index < 60 || index % 50 == 0) {
            LOG.info("Blaze3D Vulkan : texture #" + (index + 1) + " " + label + " " + width + "x" + height
                    + " " + format + " mips " + mipLevels + " usage " + usage);
        }
        try {
            return new BlazeTextures.BlazeTexture(context, usage, label, format,
                    width, height, depthOrLayers, mipLevels);
        } catch (Throwable error) {
            Blaze.logFailure("createTexture " + label, error);
            throw error;
        }
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture) {
        return createTextureView(texture, 0, texture.getMipLevels());
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMip, int mipLevels) {
        BlazeTextures.BlazeTexture blaze;
        if (texture instanceof BlazeTextures.BlazeTexture owned) {
            blaze = owned;
        } else {
            Blaze.fail(new IllegalStateException("vue demandee sur une texture d'un autre backend"));
            blaze = (BlazeTextures.BlazeTexture) createTexture("blaze fallback",
                    GpuTexture.USAGE_TEXTURE_BINDING, TextureFormat.RGBA8, 1, 1, 1, 1);
        }
        Blaze.step("vue " + blaze.getLabel() + " mip " + baseMip + "+" + mipLevels);
        try {
            return new BlazeTextures.BlazeTextureView(context, blaze, baseMip, mipLevels);
        } catch (Throwable error) {
            Blaze.logFailure("createTextureView " + blaze.getLabel() + " mip " + baseMip + "+" + mipLevels
                    + " (texture " + blaze.getWidth(0) + "x" + blaze.getHeight(0) + " fmt " + blaze.vkFormat
                    + " aspect " + blaze.aspect + " couches " + blaze.getDepthOrLayers()
                    + " mips " + blaze.getMipLevels() + " closed " + blaze.isClosed()
                    + " image " + blaze.image + ")", error);
            throw error;
        }
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> label, int usage, long size) {
        BlazeResources.BlazeBuffer pooled = BlazeResources.takePooled(usage, size);
        if (pooled != null) {
            return pooled;
        }
        return new BlazeResources.BlazeBuffer(context, usage, size, null);
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> label, int usage, ByteBuffer data) {
        return new BlazeResources.BlazeBuffer(context, usage | BlazeState.BUFFER_COPY_DST,
                data.remaining(), data);
    }

    @Override
    public String getImplementationInformation() {
        return "XalVulkan Blaze3D natif — " + context.describe();
    }

    @Override
    public List<String> getLastDebugMessages() {
        return List.of();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return false;
    }

    @Override
    public String getVendor() {
        return context.describe();
    }

    @Override
    public String getBackendName() {
        return "vulkan";
    }

    @Override
    public String getVersion() {
        return "XalVulkan nativevk 2.0";
    }

    @Override
    public String getRenderer() {
        return context.describe();
    }

    @Override
    public int getMaxTextureSize() {
        return 16384;
    }

    @Override
    public int getUniformOffsetAlignment() {
        return 256;
    }

    @Override
    public CompiledRenderPipeline precompilePipeline(RenderPipeline pipeline, ShaderSource source) {
        BlazeShaders.source(source);
        return () -> !closed;
    }

    @Override
    public void clearPipelineCache() {
    }

    @Override
    public List<String> getEnabledExtensions() {
        return List.of("VK_KHR_swapchain");
    }

    @Override
    public int getMaxSupportedAnisotropy() {
        return BlazeFeatures.anisotropy ? Math.max(1, Math.round(BlazeFeatures.maxAnisotropy)) : 1;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        context.waitIdle();
        encoder.close();
        Blaze.encoder(null);
    }
}
