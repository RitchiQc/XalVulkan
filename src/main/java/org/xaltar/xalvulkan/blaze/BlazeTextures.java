package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Images et vues du backend Blaze3D Vulkan. */
final class BlazeTextures {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    static volatile BlazeTexture UI_ATLAS;
    static volatile BlazeTexture BLOCKS_ATLAS;
    static volatile boolean MENU_SEEN;
    static final java.util.List<BlazeTexture> RECENT = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static final java.util.Map<String, BlazeTexture> BY_LABEL =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());
    static final java.util.Set<BlazeTexture> LIVE_TEXTURES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final java.util.Set<BlazeTextureView> LIVE_VIEWS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static int viewTrace;
    private static final boolean NO_DESTROY = System.getenv("XALVULKAN_BLAZE_NODESTROY") != null;
    private static final boolean KEEP_IMAGES = System.getenv("XALVULKAN_BLAZE_KEEPIMG") != null;
    private static final boolean KEEP_VIEWS = System.getenv("XALVULKAN_BLAZE_KEEPVIEW") != null;
    static final java.util.concurrent.atomic.AtomicInteger LIVE_IMAGES = new java.util.concurrent.atomic.AtomicInteger();
    static final java.util.concurrent.atomic.AtomicLong LIVE_BYTES = new java.util.concurrent.atomic.AtomicLong();

    private BlazeTextures() {
    }

    static final class BlazeTexture extends GpuTexture {
        long image;
        long memory;
        final int vkFormat;
        final int aspect;
        final boolean depth;
        final int usage;
        final java.util.List<BlazeTextureView> openViews = new java.util.ArrayList<>();
        private boolean closed;

        BlazeTexture(VulkanContext context, int usage, String label, TextureFormat format,
                int width, int height, int depthOrLayers, int mipLevels) {
            super(usage, label, format, width, height, depthOrLayers, mipLevels);
            this.usage = usage;
            if (label.contains("atlas/gui")) {
                UI_ATLAS = this;
            }
            if (label.contains("atlas/blocks")) {
                BLOCKS_ATLAS = this;
            }
            if (!label.contains("atlas")) {
                BY_LABEL.put(label, this);
                synchronized (RECENT) {
                    RECENT.add(0, this);
                    if (RECENT.size() > 40) {
                        RECENT.remove(40);
                    }
                }
            }
            depth = format.hasDepthAspect();
            vkFormat = BlazeState.vkFormat(format.name());
            aspect = depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
            allocate(context);
            LIVE_TEXTURES.add(this);
        }

        /** Cree VkImage + memoire (constructeur et recreation apres perte de device). */
        private void allocate(VulkanContext context) {
            VkDevice device = context.device();
            int width = getWidth(0);
            int height = getHeight(0);
            try (MemoryStack stack = stackPush()) {
                VkImageCreateInfo info = VkImageCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                        .imageType(VK_IMAGE_TYPE_2D)
                        .format(vkFormat)
                        .extent(e -> e.width(Math.max(1, width)).height(Math.max(1, height)).depth(1))
                        .mipLevels(Math.max(1, getMipLevels()))
                        .arrayLayers(Math.max(1, getDepthOrLayers()))
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .tiling(VK_IMAGE_TILING_OPTIMAL)
                        .usage(BlazeState.imageUsage(usage, depth)
                                | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                        .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                        .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
                LongBuffer out = stack.mallocLong(1);
                BlazeResources.check(vkCreateImage(device, info, null, out), "vkCreateImage (blaze)");
                image = out.get(0);
                Blaze.resetLayout(image);
                LIVE_IMAGES.incrementAndGet();
                LIVE_BYTES.addAndGet((long) Math.max(1, width) * Math.max(1, height) * 4L);
                VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
                vkGetImageMemoryRequirements(device, image, requirements);
                VkMemoryAllocateInfo allocate = VkMemoryAllocateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                        .allocationSize(requirements.size())
                        .memoryTypeIndex(BlazeResources.memoryType(context, requirements.memoryTypeBits(),
                                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, stack));
                LongBuffer memoryOut = stack.mallocLong(1);
                BlazeResources.check(vkAllocateMemory(device, allocate, null, memoryOut),
                        "vkAllocateMemory (blaze image)");
                memory = memoryOut.get(0);
                BlazeResources.check(vkBindImageMemory(device, image, memory, 0),
                        "vkBindImageMemory (blaze)");
            }
        }

        /**
         * Compat Iris : son mixin sur GpuTexture (MixinGpuTexture2) jette AssertionError("Why.") pour toute
         * texture qui n'est pas une GlTexture, et son mixin AbstractTexture appelle iris$getGlId() pour
         * enregistrer chaque texture dans son TextureTracker (PBR/shaders). Notre image n'est pas GL : on
         * renvoie un id factice stable derive de l'image (les shaders Iris restent sur OpenGL en mode auto).
         */
        public int iris$getGlId() {
            return (int) (image & 0x7FFFFFFFL) | 1;
        }

        /** Compat Iris : no-op (l'implementation de base jette aussi). */
        public void iris$markMipmapNonLinear() {
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (NO_DESTROY) {
                return;
            }
            VulkanContext context = Blaze.context();
            if (context != null) {
                Blaze.destroyLater(() -> {
                    LIVE_TEXTURES.remove(this);
                    long imageHandle = image;
                    long memoryHandle = memory;
                    Blaze.forget(imageHandle);
                    for (BlazeTextureView open : new java.util.ArrayList<>(openViews)) {
                        open.destroyHandle();
                    }
                    openViews.clear();
                    if (!KEEP_IMAGES) {
                        vkDestroyImage(context.device(), imageHandle, null);
                        vkFreeMemory(context.device(), memoryHandle, null);
                        LIVE_IMAGES.decrementAndGet();
                        LIVE_BYTES.addAndGet(-(long) Math.max(1, getWidth(0)) * Math.max(1, getHeight(0)) * 4L);
                    }
                });
            }
        }
    }    static final class BlazeTextureView extends GpuTextureView {
        long view;
        final BlazeTexture texture;
        final int baseMip;
        final int mipLevels;
        final boolean cube;
        private boolean closed;
        private boolean handleDestroyed;

        BlazeTextureView(VulkanContext context, BlazeTexture texture, int baseMip, int mipLevels) {
            super(texture, baseMip, mipLevels);
            this.texture = texture;
            this.baseMip = baseMip;
            this.mipLevels = mipLevels;
            int count = texture.getDepthOrLayers();
            this.cube = count == 6
                    && (texture.usage() & com.mojang.blaze3d.textures.GpuTexture.USAGE_CUBEMAP_COMPATIBLE) != 0;
            create(context);
            texture.openViews.add(this);
            LIVE_VIEWS.add(this);
        }

        /** Cree la VkImageView sur l'image courante de la texture (constructeur et recreation). */
        private void create(VulkanContext context) {
            try (MemoryStack stack = stackPush()) {
                VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                        .image(texture.image)
                        .viewType(cube ? VK_IMAGE_VIEW_TYPE_CUBE : VK_IMAGE_VIEW_TYPE_2D)
                        .format(texture.vkFormat)
                        .subresourceRange(r -> r.aspectMask(texture.aspect).baseMipLevel(baseMip)
                                .levelCount(Math.max(1, mipLevels)).baseArrayLayer(0)
                                .layerCount(cube ? 6 : 1));
                LongBuffer out = stack.mallocLong(1);
                BlazeResources.check(vkCreateImageView(context.device(), info, null, out),
                        "vkCreateImageView (blaze)");
                view = out.get(0);
                if (Blaze.traceEnabled() && viewTrace++ < 80) {
                    Blaze.trace("vue " + view + " <- " + texture.getLabel());
                }
            }
        }

        /** Destruction idempotente de la VkImageView (appelee par la vue ou par la texture). */
        void destroyHandle() {
            if (handleDestroyed) {
                return;
            }
            handleDestroyed = true;
            closed = true;
            LIVE_VIEWS.remove(this);
            VulkanContext context = Blaze.context();
            if (context != null && !KEEP_VIEWS) {
                vkDestroyImageView(context.device(), view, null);
            }
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (NO_DESTROY) {
                return;
            }
            VulkanContext context = Blaze.context();
            if (context != null) {
                Blaze.destroyLater(() -> {
                    Blaze.invalidateDescriptors();
                    destroyHandle();
                });
            }
        }
    }

    /** Recree images et vues vivantes sur le nouveau device (contenu perdu, re-upload par reload). */
    static void recreateAll(VulkanContext context) {
        LIVE_IMAGES.set(0);
        LIVE_BYTES.set(0L);
        for (BlazeTexture texture : new java.util.ArrayList<>(LIVE_TEXTURES)) {
            if (texture.isClosed()) {
                LIVE_TEXTURES.remove(texture);
                for (BlazeTextureView open : new java.util.ArrayList<>(texture.openViews)) {
                    open.closed = true;
                    open.handleDestroyed = true;
                    LIVE_VIEWS.remove(open);
                }
                texture.openViews.clear();
                continue;
            }
            try {
                texture.allocate(context);
            } catch (Throwable error) {
                LIVE_TEXTURES.remove(texture);
                LOG.warn("Blaze3D Vulkan : recreation texture impossible (" + texture.getLabel() + ") : " + error);
            }
        }
        for (BlazeTextureView view : new java.util.ArrayList<>(LIVE_VIEWS)) {
            if (view.closed || view.handleDestroyed || view.texture.isClosed()) {
                LIVE_VIEWS.remove(view);
                continue;
            }
            try {
                view.create(context);
            } catch (Throwable error) {
                LIVE_VIEWS.remove(view);
                LOG.warn("Blaze3D Vulkan : recreation vue impossible (" + view.texture.getLabel() + ") : " + error);
            }
        }
    }
}