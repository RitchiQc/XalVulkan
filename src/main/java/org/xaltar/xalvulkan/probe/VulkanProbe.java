package org.xaltar.xalvulkan.probe;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkCreateInstance;
import static org.lwjgl.vulkan.VK10.vkDestroyInstance;
import static org.lwjgl.vulkan.VK10.vkEnumerateDeviceExtensionProperties;
import static org.lwjgl.vulkan.VK10.vkEnumerateInstanceExtensionProperties;
import static org.lwjgl.vulkan.VK10.vkEnumeratePhysicalDevices;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;
import static org.lwjgl.vulkan.VK11.VK_API_VERSION_1_1;

/**
 * Sonde Vulkan sans effet de bord sur le rendu : crée une instance, énumère
 * les adaptateurs et leurs extensions, puis détruit tout. Aucune surface et
 * aucun échange d'images ne sont créés ici (c'est le rôle du futur backend).
 */
public final class VulkanProbe {
    private VulkanProbe() {
    }

    public static ProbeReport run() {
        boolean createdHere = false;
        try {
            try {
                VK.create();
                createdHere = true;
            } catch (IllegalStateException alreadyCreated) {
                // LWJGL initialise Vulkan automatiquement (org.lwjgl.vulkan.explicitInit=false).
            }
            int loaderVersion = VK.getInstanceVersionSupported();
            try (MemoryStack stack = stackPush()) {
                VkApplicationInfo application = VkApplicationInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                        .pApplicationName(stack.UTF8("XalVulkan Probe"))
                        .applicationVersion(1)
                        .pEngineName(stack.UTF8("XalVulkan"))
                        .engineVersion(1)
                        .apiVersion(VK_API_VERSION_1_1);
                VkInstanceCreateInfo createInfo = VkInstanceCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                        .pApplicationInfo(application);
                PointerBuffer handle = stack.mallocPointer(1);
                int result = vkCreateInstance(createInfo, null, handle);
                if (result != VK_SUCCESS) {
                    return ProbeReport.unavailable("vkCreateInstance a échoué (VkResult " + result + ")");
                }
                VkInstance instance = new VkInstance(handle.get(0), createInfo);
                try {
                    return ProbeReport.of(loaderVersion, adapters(stack, instance, instanceExtensions(stack)));
                } finally {
                    vkDestroyInstance(instance, null);
                }
            }
        } catch (Throwable error) {
            String detail = error.getMessage() == null ? "" : " : " + error.getMessage();
            return ProbeReport.unavailable(error.getClass().getSimpleName() + detail);
        } finally {
            if (createdHere) {
                try {
                    VK.destroy();
                } catch (Throwable ignored) {
                    // Rien à nettoyer de plus.
                }
            }
        }
    }

    private static List<ProbeReport.Adapter> adapters(
            MemoryStack stack, VkInstance instance, List<String> instanceExtensions) {
        IntBuffer count = stack.mallocInt(1);
        if (vkEnumeratePhysicalDevices(instance, count, null) != VK_SUCCESS) {
            return List.of();
        }
        int total = count.get(0);
        if (total <= 0) {
            return List.of();
        }
        PointerBuffer handles = stack.mallocPointer(total);
        if (vkEnumeratePhysicalDevices(instance, count, handles) != VK_SUCCESS) {
            return List.of();
        }
        List<ProbeReport.Adapter> adapters = new ArrayList<>(total);
        for (int index = 0; index < total; index++) {
            VkPhysicalDevice physical = new VkPhysicalDevice(handles.get(index), instance);
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(physical, properties);
            adapters.add(new ProbeReport.Adapter(
                    properties.deviceNameString(),
                    properties.apiVersion(),
                    ProbeReport.deviceTypeName(properties.deviceType()),
                    extensions(stack, physical),
                    instanceExtensions));
        }
        return adapters;
    }

    /** Extensions d'instance (surfaces, debug) : elles ne dépendent pas d'un adaptateur. */
    private static List<String> instanceExtensions(MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        if (vkEnumerateInstanceExtensionProperties((CharSequence) null, count, null) != VK_SUCCESS) {
            return List.of();
        }
        int total = count.get(0);
        if (total <= 0) {
            return List.of();
        }
        VkExtensionProperties.Buffer buffer = VkExtensionProperties.calloc(total, stack);
        if (vkEnumerateInstanceExtensionProperties((CharSequence) null, count, buffer) != VK_SUCCESS) {
            return List.of();
        }
        List<String> names = new ArrayList<>(total);
        for (int index = 0; index < total; index++) {
            names.add(buffer.get(index).extensionNameString());
        }
        return names;
    }

    private static List<String> extensions(MemoryStack stack, VkPhysicalDevice physical) {
        IntBuffer count = stack.mallocInt(1);
        if (vkEnumerateDeviceExtensionProperties(physical, (CharSequence) null, count, null) != VK_SUCCESS) {
            return List.of();
        }
        int total = count.get(0);
        if (total <= 0) {
            return List.of();
        }
        VkExtensionProperties.Buffer buffer = VkExtensionProperties.calloc(total, stack);
        if (vkEnumerateDeviceExtensionProperties(physical, (CharSequence) null, count, buffer) != VK_SUCCESS) {
            return List.of();
        }
        List<String> names = new ArrayList<>(total);
        for (int index = 0; index < total; index++) {
            names.add(buffer.get(index).extensionNameString());
        }
        return names;
    }
}
