package org.xaltar.xalvulkan.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.VK_QUEUE_GRAPHICS_BIT;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkEnumerateDeviceExtensionProperties;
import static org.lwjgl.vulkan.VK10.vkEnumerateInstanceExtensionProperties;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceQueueFamilyProperties;

/** Requêtes Vulkan bas niveau : extensions et familles de files. */
public final class VulkanQueries {
    private VulkanQueries() {
    }

    /** Extensions d'instance (surfaces, debug). */
    public static List<String> instanceExtensions(MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        if (vkEnumerateInstanceExtensionProperties((CharSequence) null, count, null) != VK_SUCCESS) {
            return List.of();
        }
        int total = count.get(0);
        if (total <= 0) {
            return List.of();
        }
        // Hors MemoryStack : les pilotes NVIDIA exposent plus d'extensions que la
        // pile native LWJGL par défaut (64 Kio) ne peut en contenir
        // (« OutOfMemoryError: Out of stack space »).
        VkExtensionProperties.Buffer buffer = VkExtensionProperties.calloc(total);
        try {
            if (vkEnumerateInstanceExtensionProperties((CharSequence) null, count, buffer) != VK_SUCCESS) {
                return List.of();
            }
            List<String> names = new ArrayList<>(total);
            for (int index = 0; index < total; index++) {
                names.add(buffer.get(index).extensionNameString());
            }
            return names;
        } finally {
            buffer.free();
        }
    }

    /** Extensions de device (swapchain, latence, …). */
    public static List<String> deviceExtensions(MemoryStack stack, VkPhysicalDevice physical) {
        IntBuffer count = stack.mallocInt(1);
        if (vkEnumerateDeviceExtensionProperties(physical, (CharSequence) null, count, null) != VK_SUCCESS) {
            return List.of();
        }
        int total = count.get(0);
        if (total <= 0) {
            return List.of();
        }
        VkExtensionProperties.Buffer buffer = VkExtensionProperties.calloc(total);
        try {
            if (vkEnumerateDeviceExtensionProperties(physical, (CharSequence) null, count, buffer) != VK_SUCCESS) {
                return List.of();
            }
            List<String> names = new ArrayList<>(total);
            for (int index = 0; index < total; index++) {
                names.add(buffer.get(index).extensionNameString());
            }
            return names;
        } finally {
            buffer.free();
        }
    }

    /** Index de la première famille de files graphiques, ou {@code -1}. */
    public static int graphicsQueueFamily(MemoryStack stack, VkPhysicalDevice physical) {
        IntBuffer count = stack.mallocInt(1);
        vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null);
        int total = count.get(0);
        if (total <= 0) {
            return -1;
        }
        VkQueueFamilyProperties.Buffer families = VkQueueFamilyProperties.calloc(total);
        try {
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families);
            for (int index = 0; index < total; index++) {
                VkQueueFamilyProperties family = families.get(index);
                if (family.queueCount() > 0 && (family.queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0) {
                    return index;
                }
            }
            return -1;
        } finally {
            families.free();
        }
    }
}
