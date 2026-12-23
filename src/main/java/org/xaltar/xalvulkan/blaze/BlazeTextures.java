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
    private BlazeTextures() {
    }

    static final class BlazeTexture extends GpuTexture {
        final long image;
        final long memory;
        final int vkFormat;
        final int aspect;
        final boolean depth;
        private boolean closed;

        BlazeTexture(VulkanContext context, int usage, String label, TextureFormat format,
                int width, int height, int depthOrLayers, int mipLevels) {
            super(usage, label, format, width, height, depthOrLayers, mipLevels);
            VkDevice device = context.device();
            depth = format.hasDepthAspect();
            vkFormat = BlazeState.vkFormat(format.name());
            aspect = depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
            try (MemoryStack stack = stackPush()) {
                VkImageCreateInfo info = VkImageCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                        .imageType(VK_IMAGE_TYPE_2D)
                        .format(vkFormat)
                        .extent(e -> e.width(Math.max(1, width)).height(Math.max(1, height)).depth(1))
                        .mipLevels(Math.max(1, mipLevels))
                        .arrayLayers(Math.max(1, depthOrLayers))
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .tiling(VK_IMAGE_TILING_OPTIMAL)
                        .usage(BlazeState.imageUsage(usage, depth)
                                | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                        .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                        .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
                LongBuffer out = stack.mallocLong(1);
                BlazeResources.check(vkCreateImage(device, info, null, out), "vkCreateImage (blaze)");
                image = out.get(0);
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
            VulkanContext context = Blaze.context();
            if (context != null) {
                context.waitIdle();
                Blaze.forget(image);
                vkDestroyImage(context.device(), image, null);
                vkFreeMemory(context.device(), memory, null);
            }
        }
    }

    static final class BlazeTextureView extends GpuTextureView {
        final long view;
        final BlazeTexture texture;
        private boolean closed;

        BlazeTextureView(VulkanContext context, BlazeTexture texture, int baseMip, int mipLevels) {
            super(texture, baseMip, mipLevels);
            this.texture = texture;
            int layers = texture.getDepthOrLayers();
            boolean cube = layers == 6
                    && (texture.usage() & com.mojang.blaze3d.textures.GpuTexture.USAGE_CUBEMAP_COMPATIBLE) != 0;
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
            VulkanContext context = Blaze.context();
            if (context != null) {
                context.waitIdle();
                Blaze.forget(view);
                vkDestroyImageView(context.device(), view, null);
            }
        }
    }
}
