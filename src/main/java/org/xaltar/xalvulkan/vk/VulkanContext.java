package org.xaltar.xalvulkan.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.Platform;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueue;
import org.xaltar.xalvulkan.probe.ProbeReport;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_API_VERSION_1_1;

/**
 * Contexte Vulkan persistant (étape V1) : instance, adaptateur sélectionné,
 * device logique, file graphique et une command pool avec un command buffer
 * primaire. Aucune swapchain n'est encore créée (étape V2) : le rendu du jeu
 * reste assuré par OpenGL.
 */
public final class VulkanContext implements AutoCloseable {
    /** Extension de device nécessaire aux futures swapchains. */
    public static final String SWAPCHAIN_EXTENSION = "VK_KHR_swapchain";
    /** Extension de device optionnelle : rendu dynamique (pont BlazeVulkanBridge / renderers tiers). */
    public static final String DYNAMIC_RENDERING_EXTENSION = "VK_KHR_dynamic_rendering";

    private record DeviceSetup(
            VkPhysicalDevice physical,
            VkDevice device,
            VkQueue queue,
            int family,
            AdapterChoice.Candidate adapter,
            long commandPool,
            VkCommandBuffer commandBuffer,
            boolean dynamicRendering) {
    }

    private final VkInstance instance;
    private final VkPhysicalDevice physical;
    private VkDevice device;
    private VkQueue graphicsQueue;
    private final int graphicsFamily;
    private final AdapterChoice.Candidate adapter;
    private long commandPool;
    private VkCommandBuffer commandBuffer;
    private final boolean dynamicRendering;
    private final List<String> instanceExtensions;
    private boolean closed;

    private VulkanContext(VkInstance instance, DeviceSetup setup, List<String> instanceExtensions) {
        this.instance = instance;
        this.physical = setup.physical();
        this.device = setup.device();
        this.graphicsQueue = setup.queue();
        this.graphicsFamily = setup.family();
        this.adapter = setup.adapter();
        this.commandPool = setup.commandPool();
        this.commandBuffer = setup.commandBuffer();
        this.dynamicRendering = setup.dynamicRendering();
        this.instanceExtensions = List.copyOf(instanceExtensions);
    }

    public VkInstance instance() {
        return instance;
    }

    public VkPhysicalDevice physical() {
        return physical;
    }

    public VkDevice device() {
        return device;
    }

    public VkQueue graphicsQueue() {
        return graphicsQueue;
    }

    public int graphicsFamily() {
        return graphicsFamily;
    }

    public VkCommandBuffer commandBuffer() {
        return commandBuffer;
    }

    /** Pool de commandes du contexte : les compositeurs y allouent leurs command buffers. */
    public long commandPool() {
        return commandPool;
    }

    /** Vrai si VK_KHR_dynamic_rendering a ete activee sur le device (pont BlazeVulkanBridge). */
    public boolean dynamicRendering() {
        return dynamicRendering;
    }

    public AdapterChoice.Candidate adapter() {
        return adapter;
    }

    public List<String> instanceExtensions() {
        return instanceExtensions;
    }

    /** Attend que la file graphique ait terminé (avant destruction/recréation de ressources). */
    public void waitIdle() {
        vkDeviceWaitIdle(device);
    }

    public String describe() {
        return adapter.name()
                + " (" + adapter.deviceType() + ", Vulkan " + ProbeReport.formatVersion(adapter.apiVersion()) + ")"
                + ", file graphique #" + graphicsFamily
                + ", extensions d'instance " + instanceExtensions;
    }

    /** Enregistre un command buffer vide : valide la command pool et la file. */
    public String recordEmptyCommandBuffer() {
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            int result = vkBeginCommandBuffer(commandBuffer, beginInfo);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkBeginCommandBuffer a échoué (VkResult " + result + ")");
            }
            result = vkEndCommandBuffer(commandBuffer);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer a échoué (VkResult " + result + ")");
            }
        }
        return "command buffer primaire enregistré (begin/end OK)";
    }

    /**
     * Recree le device logique sur le meme adaptateur apres une perte de device (VK_ERROR_DEVICE_LOST) :
     * toutes les ressources de l'ancien device sont perdues, l'instance et la surface restent valides.
     */
    public synchronized void recreateDevice() {
        if (closed) {
            throw new IllegalStateException("contexte Vulkan deja ferme");
        }
        VkDevice old = device;
        if (old != null) {
            try {
                vkDeviceWaitIdle(old);
            } catch (Throwable ignored) {
            }
            try {
                vkDestroyDevice(old, null);
            } catch (Throwable ignored) {
            }
        }
        try (MemoryStack stack = stackPush()) {
            VkDeviceQueueCreateInfo.Buffer queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack);
            queueInfo.get(0).sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(graphicsFamily).pQueuePriorities(stack.floats(1.0f));
            List<String> enabledExtensions = new ArrayList<>();
            enabledExtensions.add(SWAPCHAIN_EXTENSION);
            if (dynamicRendering) {
                enabledExtensions.add(DYNAMIC_RENDERING_EXTENSION);
            }
            PointerBuffer extensionNames = stack.mallocPointer(enabledExtensions.size());
            for (String extension : enabledExtensions) {
                extensionNames.put(stack.UTF8(extension));
            }
            extensionNames.flip();
            VkDeviceCreateInfo deviceInfo = VkDeviceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pQueueCreateInfos(queueInfo)
                    .ppEnabledExtensionNames(extensionNames);
            PointerBuffer deviceHandle = stack.mallocPointer(1);
            check(vkCreateDevice(physical, deviceInfo, null, deviceHandle), "vkCreateDevice (recuperation)");
            VkDevice fresh = new VkDevice(deviceHandle.get(0), physical, deviceInfo);
            PointerBuffer queueHandle = stack.mallocPointer(1);
            vkGetDeviceQueue(fresh, graphicsFamily, 0, queueHandle);
            VkQueue queue = new VkQueue(queueHandle.get(0), fresh);
            LongBuffer poolHandle = stack.mallocLong(1);
            VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(graphicsFamily);
            check(vkCreateCommandPool(fresh, poolInfo, null, poolHandle), "vkCreateCommandPool (recuperation)");
            long pool = poolHandle.get(0);
            VkCommandBufferAllocateInfo allocateInfo = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO).commandPool(pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            PointerBuffer bufferHandle = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(fresh, allocateInfo, bufferHandle),
                    "vkAllocateCommandBuffers (recuperation)");
            device = fresh;
            graphicsQueue = queue;
            commandPool = pool;
            commandBuffer = new VkCommandBuffer(bufferHandle.get(0), fresh);
        }
    }
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        vkDestroyCommandPool(device, commandPool, null);
        vkDestroyDevice(device, null);
        vkDestroyInstance(instance, null);
    }

    /**
     * Crée le contexte Vulkan. Lève {@link IllegalStateException} si Vulkan
     * n'est pas exploitable (absence de pilote, adaptateur incompatible…).
     */
    public static VulkanContext create() {
        try {
            VK.create();
        } catch (IllegalStateException alreadyCreated) {
            // LWJGL initialise Vulkan automatiquement (org.lwjgl.vulkan.explicitInit=false).
        }
        VkInstance instance = null;
        VkDevice device = null;
        try (MemoryStack stack = stackPush()) {
            instance = createInstance(stack);
            DeviceSetup setup = createDevice(stack, instance);
            device = setup.device();
            return new VulkanContext(instance, setup, requiredInstanceExtensions());
        } catch (RuntimeException | Error error) {
            if (device != null) {
                vkDestroyDevice(device, null);
            }
            if (instance != null) {
                vkDestroyInstance(instance, null);
            }
            throw error;
        }
    }

    private static VkInstance createInstance(MemoryStack stack) {
        List<String> available = VulkanQueries.instanceExtensions(stack);
        List<String> required = requiredInstanceExtensions();
        for (String extension : required) {
            if (!available.contains(extension)) {
                throw new IllegalStateException("extension d'instance Vulkan requise absente : " + extension);
            }
        }
        PointerBuffer names = stack.mallocPointer(required.size());
        for (String extension : required) {
            names.put(stack.UTF8(extension));
        }
        names.flip();
        VkApplicationInfo application = VkApplicationInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                .pApplicationName(stack.UTF8("XalVulkan"))
                .applicationVersion(1)
                .pEngineName(stack.UTF8("XalVulkan"))
                .engineVersion(1)
                .apiVersion(VK_API_VERSION_1_1);
        VkInstanceCreateInfo createInfo = VkInstanceCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                .pApplicationInfo(application)
                .ppEnabledExtensionNames(names);
        PointerBuffer handle = stack.mallocPointer(1);
        check(vkCreateInstance(createInfo, null, handle), "vkCreateInstance");
        return new VkInstance(handle.get(0), createInfo);
    }

    private static List<String> requiredInstanceExtensions() {
        List<String> required = new ArrayList<>();
        required.add("VK_KHR_surface");
        switch (Platform.get()) {
            case WINDOWS -> required.add("VK_KHR_win32_surface");
            case LINUX -> required.add("VK_KHR_xcb_surface");
            case MACOSX -> required.add("VK_EXT_metal_surface");
            default -> {
                // Plateforme sans extension de surface connue.
            }
        }
        return required;
    }

    private static DeviceSetup createDevice(MemoryStack stack, VkInstance instance) {
        IntBuffer count = stack.mallocInt(1);
        check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices");
        int total = count.get(0);
        if (total <= 0) {
            throw new IllegalStateException("aucun adaptateur Vulkan détecté");
        }
        PointerBuffer handles = stack.mallocPointer(total);
        check(vkEnumeratePhysicalDevices(instance, count, handles), "vkEnumeratePhysicalDevices");
        List<VkPhysicalDevice> physicalDevices = new ArrayList<>(total);
        List<AdapterChoice.Candidate> candidates = new ArrayList<>(total);
        List<Integer> families = new ArrayList<>(total);
        for (int index = 0; index < total; index++) {
            VkPhysicalDevice physical = new VkPhysicalDevice(handles.get(index), instance);
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc();
            String name;
            String deviceType;
            int apiVersion;
            try {
                vkGetPhysicalDeviceProperties(physical, properties);
                name = properties.deviceNameString();
                deviceType = ProbeReport.deviceTypeName(properties.deviceType());
                apiVersion = properties.apiVersion();
            } finally {
                properties.free();
            }
            int family = VulkanQueries.graphicsQueueFamily(stack, physical);
            List<String> extensions = VulkanQueries.deviceExtensions(stack, physical);
            physicalDevices.add(physical);
            families.add(family);
            candidates.add(new AdapterChoice.Candidate(
                    index,
                    name,
                    deviceType,
                    apiVersion,
                    extensions.contains(SWAPCHAIN_EXTENSION),
                    family >= 0));
        }
        AdapterChoice.Selection selection = AdapterChoice.select(candidates);
        if (!selection.found()) {
            throw new IllegalStateException("aucun adaptateur Vulkan compatible : " + selection.reason());
        }
        int chosen = selection.chosen().index();
        VkPhysicalDevice physical = physicalDevices.get(chosen);
        int family = families.get(chosen);

        VkDeviceQueueCreateInfo.Buffer queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack);
        queueInfo.get(0)
                .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                .queueFamilyIndex(family)
                .pQueuePriorities(stack.floats(1.0f));
        List<String> enabledExtensions = new ArrayList<>();
        enabledExtensions.add(SWAPCHAIN_EXTENSION);
        boolean dynamicRendering = VulkanQueries.deviceExtensions(stack, physical).contains(DYNAMIC_RENDERING_EXTENSION);
        if (dynamicRendering) {
            enabledExtensions.add(DYNAMIC_RENDERING_EXTENSION);
        }
        PointerBuffer extensionNames = stack.mallocPointer(enabledExtensions.size());
        for (String extension : enabledExtensions) {
            extensionNames.put(stack.UTF8(extension));
        }
        extensionNames.flip();
        VkDeviceCreateInfo deviceInfo = VkDeviceCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                .pQueueCreateInfos(queueInfo)
                .ppEnabledExtensionNames(extensionNames);
        PointerBuffer deviceHandle = stack.mallocPointer(1);
        check(vkCreateDevice(physical, deviceInfo, null, deviceHandle), "vkCreateDevice");
        VkDevice device = new VkDevice(deviceHandle.get(0), physical, deviceInfo);

        PointerBuffer queueHandle = stack.mallocPointer(1);
        vkGetDeviceQueue(device, family, 0, queueHandle);
        VkQueue queue = new VkQueue(queueHandle.get(0), device);

        LongBuffer poolHandle = stack.mallocLong(1);
        VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(family);
        if (vkCreateCommandPool(device, poolInfo, null, poolHandle) != VK_SUCCESS) {
            vkDestroyDevice(device, null);
            throw new IllegalStateException("vkCreateCommandPool a échoué");
        }
        long commandPool = poolHandle.get(0);

        VkCommandBufferAllocateInfo allocateInfo = VkCommandBufferAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                .commandPool(commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1);
        PointerBuffer bufferHandle = stack.mallocPointer(1);
        if (vkAllocateCommandBuffers(device, allocateInfo, bufferHandle) != VK_SUCCESS) {
            vkDestroyCommandPool(device, commandPool, null);
            vkDestroyDevice(device, null);
            throw new IllegalStateException("vkAllocateCommandBuffers a échoué");
        }
        VkCommandBuffer commandBuffer = new VkCommandBuffer(bufferHandle.get(0), device);

        return new DeviceSetup(physical, device, queue, family, selection.chosen(), commandPool, commandBuffer,
                dynamicRendering);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " a échoué (VkResult " + result + ")");
        }
    }
}
