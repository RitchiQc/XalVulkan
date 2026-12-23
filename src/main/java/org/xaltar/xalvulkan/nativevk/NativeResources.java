package org.xaltar.xalvulkan.nativevk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Ressources GPU natives (Phase 1) : buffers, images + vues, samplers et choix du type
 * mémoire. Remplace progressivement les allocations GL du backend actuel.
 */
public final class NativeResources {
    private NativeResources() {
    }

    /**
     * Choisit l'index du type mémoire compatible : bit présent dans {@code typeBits} et
     * drapeaux requis satisfaits ; -1 si aucun type ne convient.
     */
    public static int chooseMemoryType(int[] propertyFlags, int typeBits, int requiredFlags) {
        for (int index = 0; index < propertyFlags.length; index++) {
            if ((typeBits & (1 << index)) != 0
                    && (propertyFlags[index] & requiredFlags) == requiredFlags) {
                return index;
            }
        }
        return -1;
    }

    /** Buffer GPU : handle Vulkan + mémoire dédiée. */
    public record Buffer(long handle, long memory, long size) {
        public void write(VkDevice device, byte[] data) {
            if (data.length > size) {
                throw new IllegalArgumentException("données plus grandes que le buffer (" + data.length + " > " + size + ")");
            }
            try (MemoryStack stack = stackPush()) {
                PointerBuffer pointer = stack.mallocPointer(1);
                check(vkMapMemory(device, memory, 0, data.length, 0, pointer), "vkMapMemory (natif)");
                try {
                    ByteBuffer view = MemoryUtil.memByteBuffer(pointer.get(0), data.length);
                    view.put(data);
                } finally {
                    vkUnmapMemory(device, memory);
                }
            }
        }

        /** Écrit un buffer direct (ex. frame du jeu lue par {@code glReadPixels}) sans copie intermédiaire. */
        public void write(VkDevice device, ByteBuffer data) {
            int length = data.remaining();
            if (length > size) {
                throw new IllegalArgumentException("données plus grandes que le buffer (" + length + " > " + size + ")");
            }
            try (MemoryStack stack = stackPush()) {
                PointerBuffer pointer = stack.mallocPointer(1);
                check(vkMapMemory(device, memory, 0, length, 0, pointer), "vkMapMemory (natif)");
                try {
                    long target = pointer.get(0);
                    MemoryUtil.memCopy(MemoryUtil.memAddress(data, data.position()), target, length);
                } finally {
                    vkUnmapMemory(device, memory);
                }
            }
        }

        public void close(VkDevice device) {
            if (handle != VK_NULL_HANDLE) {
                vkDestroyBuffer(device, handle, null);
            }
            if (memory != VK_NULL_HANDLE) {
                vkFreeMemory(device, memory, null);
            }
        }
    }

    /** Image GPU 2D + vue couleur + mémoire dédiée. */
    public record Image(long handle, long memory, long view, int width, int height, int format) {
        public void close(VkDevice device) {
            if (view != VK_NULL_HANDLE) {
                vkDestroyImageView(device, view, null);
            }
            if (handle != VK_NULL_HANDLE) {
                vkDestroyImage(device, handle, null);
            }
            if (memory != VK_NULL_HANDLE) {
                vkFreeMemory(device, memory, null);
            }
        }
    }

    /** Crée un buffer avec la mémoire demandée (ex. HOST_VISIBLE | HOST_COHERENT pour l'upload). */
    public static Buffer createBuffer(VulkanContext context, long size, int usage, int propertyFlags) {
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(size)
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateBuffer(device, info, null, out), "vkCreateBuffer (natif)");
            long buffer = out.get(0);
            VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(device, buffer, requirements);
            int typeIndex = memoryTypeIndex(context, requirements, propertyFlags, stack);
            VkMemoryAllocateInfo allocate = VkMemoryAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(typeIndex);
            LongBuffer memory = stack.mallocLong(1);
            int result = vkAllocateMemory(device, allocate, null, memory);
            if (result != VK_SUCCESS) {
                vkDestroyBuffer(device, buffer, null);
                throw new IllegalStateException("vkAllocateMemory (natif) a échoué (VkResult " + result + ")");
            }
            result = vkBindBufferMemory(device, buffer, memory.get(0), 0);
            if (result != VK_SUCCESS) {
                vkFreeMemory(device, memory.get(0), null);
                vkDestroyBuffer(device, buffer, null);
                throw new IllegalStateException("vkBindBufferMemory (natif) a échoué (VkResult " + result + ")");
            }
            return new Buffer(buffer, memory.get(0), size);
        }
    }

    /** Crée une image 2D DEVICE_LOCAL avec sa vue couleur (mip 1, array 1). */
    public static Image createImage(VulkanContext context, int width, int height, int format, int usage) {
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            VkImageCreateInfo info = VkImageCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(format)
                    .extent(extent -> extent.width(width).height(height).depth(1))
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateImage(device, info, null, out), "vkCreateImage (natif)");
            long image = out.get(0);
            VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
            vkGetImageMemoryRequirements(device, image, requirements);
            int typeIndex = memoryTypeIndex(context, requirements, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, stack);
            VkMemoryAllocateInfo allocate = VkMemoryAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(typeIndex);
            LongBuffer memory = stack.mallocLong(1);
            int result = vkAllocateMemory(device, allocate, null, memory);
            if (result != VK_SUCCESS) {
                vkDestroyImage(device, image, null);
                throw new IllegalStateException("vkAllocateMemory (image native) a échoué (VkResult " + result + ")");
            }
            result = vkBindImageMemory(device, image, memory.get(0), 0);
            if (result != VK_SUCCESS) {
                vkFreeMemory(device, memory.get(0), null);
                vkDestroyImage(device, image, null);
                throw new IllegalStateException("vkBindImageMemory (natif) a échoué (VkResult " + result + ")");
            }
            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(image)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(format)
                    .subresourceRange(range -> range
                            .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0)
                            .levelCount(1)
                            .baseArrayLayer(0)
                            .layerCount(1));
            LongBuffer view = stack.mallocLong(1);
            result = vkCreateImageView(device, viewInfo, null, view);
            if (result != VK_SUCCESS) {
                vkFreeMemory(device, memory.get(0), null);
                vkDestroyImage(device, image, null);
                throw new IllegalStateException("vkCreateImageView (natif) a échoué (VkResult " + result + ")");
            }
            return new Image(image, memory.get(0), view.get(0), width, height, format);
        }
    }

    /** Sampler linéaire clamp-to-edge (textures natives du backend). */
    public static long createLinearSampler(VkDevice device) {
        try (MemoryStack stack = stackPush()) {
            VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(VK_FILTER_LINEAR)
                    .minFilter(VK_FILTER_LINEAR)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateSampler(device, info, null, out), "vkCreateSampler (natif)");
            return out.get(0);
        }
    }

    private static int memoryTypeIndex(
            VulkanContext context,
            VkMemoryRequirements requirements,
            int requiredFlags,
            MemoryStack stack) {
        VkPhysicalDeviceMemoryProperties properties = VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(context.physical(), properties);
        int count = properties.memoryTypeCount();
        int[] flags = new int[count];
        for (int index = 0; index < count; index++) {
            flags[index] = properties.memoryTypes(index).propertyFlags();
        }
        int chosen = chooseMemoryType(flags, requirements.memoryTypeBits(), requiredFlags);
        if (chosen < 0) {
            throw new IllegalStateException("aucun type de mémoire Vulkan (natif) pour " + requiredFlags);
        }
        return chosen;
    }

    private static void check(int result, String call) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(call + " a échoué (VkResult " + result + ")");
        }
    }
}
