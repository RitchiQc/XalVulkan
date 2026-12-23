package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuFence;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Buffers, fences et allocation mémoire du backend Blaze3D Vulkan. */
final class BlazeResources {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private static int bufferCount;

    private BlazeResources() {
    }

    static void check(int result, String call) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(call + " a échoué (VkResult " + result + ")");
        }
    }

    static int memoryType(VulkanContext context, int typeBits, int flags, MemoryStack stack) {
        VkPhysicalDeviceMemoryProperties properties = VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(context.physical(), properties);
        for (int index = 0; index < properties.memoryTypeCount(); index++) {
            if ((typeBits & (1 << index)) != 0
                    && (properties.memoryTypes(index).propertyFlags() & flags) == flags) {
                return index;
            }
        }
        throw new IllegalStateException("aucun type de mémoire Vulkan pour " + flags);
    }

    /** Buffer hôte visible/cohérent, mappé en permanence : écriture CPU directe. */
    static final class BlazeBuffer extends GpuBuffer {
        final long buffer;
        final long memory;
        final ByteBuffer view;
        private boolean closed;

        BlazeBuffer(VulkanContext context, int usage, long size, ByteBuffer upload) {
            super(usage, size);
            int index = ++bufferCount;
            Blaze.step("buffer #" + index + " " + size + " octets usage " + usage);
            if (index <= 40 || index % 100 == 0) {
                LOG.info("Blaze3D Vulkan : buffer #" + index + " " + size + " octets usage " + usage);
            }
            VkDevice device = context.device();
            long bytes = Math.max(1L, size);
            try (MemoryStack stack = stackPush()) {
                VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                        .size(bytes)
                        .usage(BlazeState.bufferUsage(usage) | VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                        .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                LongBuffer out = stack.mallocLong(1);
                check(vkCreateBuffer(device, info, null, out), "vkCreateBuffer (blaze)");
                buffer = out.get(0);
                VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
                vkGetBufferMemoryRequirements(device, buffer, requirements);
                int flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
                VkMemoryAllocateInfo allocate = VkMemoryAllocateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                        .allocationSize(requirements.size())
                        .memoryTypeIndex(memoryType(context, requirements.memoryTypeBits(), flags, stack));
                LongBuffer memoryOut = stack.mallocLong(1);
                check(vkAllocateMemory(device, allocate, null, memoryOut), "vkAllocateMemory (blaze)");
                memory = memoryOut.get(0);
                check(vkBindBufferMemory(device, buffer, memory, 0), "vkBindBufferMemory (blaze)");
                PointerBuffer pointer = stack.mallocPointer(1);
                check(vkMapMemory(device, memory, 0, bytes, 0, pointer), "vkMapMemory (blaze)");
                view = MemoryUtil.memByteBuffer(pointer.get(0), (int) bytes);
                view.order(java.nio.ByteOrder.nativeOrder());
                if (upload != null) {
                    view.put(upload.duplicate());
                }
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
            if (context == null) {
                return;
            }
            Blaze.destroyLater(() -> {
                vkUnmapMemory(context.device(), memory);
                vkDestroyBuffer(context.device(), buffer, null);
                vkFreeMemory(context.device(), memory, null);
            });
        }
    }

    static final class BlazeFence implements GpuFence {
        final long handle;
        BlazeFence(VulkanContext context) {
            try (MemoryStack stack = stackPush()) {
                LongBuffer out = stack.mallocLong(1);
                check(vkCreateFence(context.device(), VkFenceCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO), null, out),
                        "vkCreateFence (blaze)");
                handle = out.get(0);
            }
        }

        @Override
        public void close() {
            VulkanContext context = Blaze.context();
            if (context != null) {
                vkDestroyFence(context.device(), handle, null);
            }
        }

        @Override
        public boolean awaitCompletion(long timeoutNanos) {
            VulkanContext context = Blaze.context();
            return context == null
                    || vkWaitForFences(context.device(), handle, true, timeoutNanos) == VK_SUCCESS;
        }
    }
}
