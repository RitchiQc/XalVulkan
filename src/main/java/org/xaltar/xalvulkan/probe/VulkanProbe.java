package org.xaltar.xalvulkan.probe;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.xaltar.xalvulkan.vk.VulkanQueries;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkCreateInstance;
import static org.lwjgl.vulkan.VK10.vkDestroyInstance;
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
                    return ProbeReport.of(loaderVersion, adapters(stack, instance, VulkanQueries.instanceExtensions(stack)));
                } finally {
                    vkDestroyInstance(instance, null);
                }
            }
        } catch (Throwable error) {
            return ProbeReport.unavailable(describeFailure(error));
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

    /** Message lisible pour un échec de sonde (pile LWJGL, erreur Vulkan…). */
    static String describeFailure(Throwable error) {
        String message = error.getMessage();
        if (error instanceof OutOfMemoryError && message != null
                && message.toLowerCase().contains("stack")) {
            return "pile native LWJGL saturée (définir -Dorg.lwjgl.system.stackSize=512)";
        }
        String detail = message == null ? "" : " : " + message;
        return error.getClass().getSimpleName() + detail;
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
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc();
            try {
                vkGetPhysicalDeviceProperties(physical, properties);
                adapters.add(new ProbeReport.Adapter(
                        properties.deviceNameString(),
                        properties.apiVersion(),
                        ProbeReport.deviceTypeName(properties.deviceType()),
                        VulkanQueries.deviceExtensions(stack, physical),
                        instanceExtensions));
            } finally {
                properties.free();
            }
        }
        return adapters;
    }
}

