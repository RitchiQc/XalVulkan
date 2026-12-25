package org.xaltar.xalvulkan.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExtent2D;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Swapchain Vulkan (étape V2) branchée sur la fenêtre du jeu : images de
 * présentation, sémaphores et fence. {@link #clearAndPresent()} efface une
 * image et la présente pour valider la chaîne de bout en bout ; le rendu
 * Minecraft lui-même reste encore assuré par OpenGL.
 */
public final class Swapchain implements AutoCloseable {
    private static final long NO_TIMEOUT = ~0L;

    private final VulkanContext context;
    private final long handle;
    private final int width;
    private final int height;
    private final int format;
    private final int presentMode;
    private final long[] images;
    private final long imageAvailable;
    private final long renderFinished;
    private final long fence;
    private boolean closed;

    private Swapchain(
            VulkanContext context,
            long handle,
            int width,
            int height,
            int format,
            int presentMode,
            long[] images,
            long imageAvailable,
            long renderFinished,
            long fence) {
        this.context = context;
        this.handle = handle;
        this.width = width;
        this.height = height;
        this.format = format;
        this.presentMode = presentMode;
        this.images = images;
        this.imageAvailable = imageAvailable;
        this.renderFinished = renderFinished;
        this.fence = fence;
    }

    private record SurfaceOptions(
            int minImageCount,
            int maxImageCount,
            int currentTransform,
            int supportedUsage,
            SwapchainChoice.Extent extent,
            SwapchainChoice.Format format,
            int presentMode) {
    }

    private static SurfaceOptions readSurface(
            VkPhysicalDevice physical, VkSurface surface, boolean vsync, MemoryStack stack) {
        VkSurfaceCapabilitiesKHR capabilities = VkSurfaceCapabilitiesKHR.calloc(stack);
        check(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physical, surface.handle(), capabilities),
                "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");

        IntBuffer count = stack.mallocInt(1);
        check(vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface.handle(), count, null),
                "vkGetPhysicalDeviceSurfaceFormatsKHR");
        int formatCount = count.get(0);
        if (formatCount <= 0) {
            throw new IllegalStateException("aucun format de surface disponible");
        }
        VkSurfaceFormatKHR.Buffer formatBuffer = VkSurfaceFormatKHR.calloc(formatCount, stack);
        check(vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface.handle(), count, formatBuffer),
                "vkGetPhysicalDeviceSurfaceFormatsKHR");
        List<SwapchainChoice.Format> formats = new ArrayList<>(formatCount);
        for (int index = 0; index < formatCount; index++) {
            VkSurfaceFormatKHR entry = formatBuffer.get(index);
            formats.add(new SwapchainChoice.Format(entry.format(), entry.colorSpace()));
        }

        check(vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface.handle(), count, null),
                "vkGetPhysicalDeviceSurfacePresentModesKHR");
        int modeCount = count.get(0);
        List<Integer> modes = new ArrayList<>(Math.max(modeCount, 0));
        if (modeCount > 0) {
            IntBuffer modeBuffer = stack.mallocInt(modeCount);
            check(vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface.handle(), count, modeBuffer),
                    "vkGetPhysicalDeviceSurfacePresentModesKHR");
            for (int index = 0; index < modeCount; index++) {
                modes.add(modeBuffer.get(index));
            }
        }

        SwapchainChoice.Format format = SwapchainChoice.chooseFormat(
                formats, VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM);
        if (format == null) {
            throw new IllegalStateException("aucun format de surface exploitable");
        }
        int presentMode = selectPresentMode(modes, vsync);
        SwapchainChoice.Extent extent = SwapchainChoice.chooseExtent(
                capabilities.currentExtent().width(), capabilities.currentExtent().height(),
                capabilities.minImageExtent().width(), capabilities.minImageExtent().height(),
                capabilities.maxImageExtent().width(), capabilities.maxImageExtent().height());
        return new SurfaceOptions(
                capabilities.minImageCount(),
                capabilities.maxImageCount(),
                capabilities.currentTransform(),
                capabilities.supportedUsageFlags(),
                extent,
                format,
                presentMode);
    }

    public static Swapchain create(VulkanContext context, VkSurface surface) {
        return create(context, surface, true);
    }

    /** {@code vsync} = option V-Sync du jeu : activee -> FIFO, desactivee -> non plafonne. */
    public static Swapchain create(VulkanContext context, VkSurface surface, boolean vsync) {
        VkPhysicalDevice physical = context.physical();
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            SurfaceOptions options = readSurface(physical, surface, vsync, stack);
            // Une image de plus que le minimum : condition pour que MAILBOX depasse le
            // taux de rafraichissement (l'acquisition ne bloque plus sur la presentation).
            int extraImages = 3;
            String imageSetting = System.getProperty("xalvulkan.blaze.images");
            if (imageSetting == null) {
                imageSetting = System.getenv("XALVULKAN_BLAZE_IMAGES");
            }
            if (imageSetting != null) {
                try {
                    extraImages = Math.max(1, Math.min(4, Integer.parseInt(imageSetting.trim())));
                } catch (NumberFormatException ignored) {
                }
            }
            int imageCount = Math.max(2, options.minImageCount() + extraImages);
            if (options.maxImageCount() > 0) {
                imageCount = Math.min(imageCount, options.maxImageCount());
            }
            if ((options.supportedUsage() & VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) {
                throw new IllegalStateException("la surface ne supporte pas VK_IMAGE_USAGE_TRANSFER_DST_BIT");
            }
            int usage = (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    & options.supportedUsage();
            VkExtent2D vkExtent = VkExtent2D.calloc(stack)
                    .width(options.extent().width())
                    .height(options.extent().height());
            VkSwapchainCreateInfoKHR createInfo = VkSwapchainCreateInfoKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                    .surface(surface.handle())
                    .minImageCount(imageCount)
                    .imageFormat(options.format().format())
                    .imageColorSpace(options.format().colorSpace())
                    .imageExtent(vkExtent)
                    .imageArrayLayers(1)
                    .imageUsage(usage)
                    .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .preTransform(options.currentTransform())
                    .compositeAlpha(VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                    .presentMode(options.presentMode())
                    .clipped(true)
                    .oldSwapchain(VK_NULL_HANDLE);
            LongBuffer swapchainHandle = stack.mallocLong(1);
            check(createSwapchain(device, createInfo, swapchainHandle), "vkCreateSwapchainKHR");
            long swapchain = swapchainHandle.get(0);

            IntBuffer count = stack.mallocInt(1);
            check(vkGetSwapchainImagesKHR(device, swapchain, count, (LongBuffer) null), "vkGetSwapchainImagesKHR");
            int actualImages = count.get(0);
            LongBuffer imageBuffer = stack.mallocLong(actualImages);
            check(vkGetSwapchainImagesKHR(device, swapchain, count, imageBuffer), "vkGetSwapchainImagesKHR");
            long[] images = new long[actualImages];
            for (int index = 0; index < actualImages; index++) {
                images[index] = imageBuffer.get(index);
            }

            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            LongBuffer semaphoreHandle = stack.mallocLong(1);
            check(vkCreateSemaphore(device, semaphoreInfo, null, semaphoreHandle), "vkCreateSemaphore");
            long imageAvailable = semaphoreHandle.get(0);
            check(vkCreateSemaphore(device, semaphoreInfo, null, semaphoreHandle), "vkCreateSemaphore");
            long renderFinished = semaphoreHandle.get(0);

            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                    .flags(VK_FENCE_CREATE_SIGNALED_BIT);
            LongBuffer fenceHandle = stack.mallocLong(1);
            check(vkCreateFence(device, fenceInfo, null, fenceHandle), "vkCreateFence");

            return new Swapchain(context, swapchain, options.extent().width(), options.extent().height(),
                    options.format().format(), options.presentMode(), images, imageAvailable, renderFinished,
                    fenceHandle.get(0));
        }
    }

    /**
     * Acquiert une image, l'efface en violet Xaltar (#8b5cf6), puis la présente.
     * Valide la chaîne surface → swapchain → file → présentation.
     */
    public String clearAndPresent() {
        VkDevice device = context.device();
        VkQueue queue = context.graphicsQueue();
        VkCommandBuffer commandBuffer = context.commandBuffer();
        try (MemoryStack stack = stackPush()) {
            IntBuffer imageIndex = stack.mallocInt(1);
            int acquire = vkAcquireNextImageKHR(device, handle, NO_TIMEOUT, imageAvailable, VK_NULL_HANDLE, imageIndex);
            if (acquire != VK_SUCCESS && acquire != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkAcquireNextImageKHR a échoué (VkResult " + acquire + ")");
            }
            int index = imageIndex.get(0);
            long image = images[index];

            check(vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer");
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer");

            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1);
            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
            barrier.get(0)
                    .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .srcAccessMask(0)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .subresourceRange(range);
            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, barrier);

            VkClearColorValue color = VkClearColorValue.calloc(stack)
                    .float32(0, 0.545f)
                    .float32(1, 0.361f)
                    .float32(2, 0.965f)
                    .float32(3, 1.0f);
            vkCmdClearColorImage(commandBuffer, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, color, range);

            barrier.get(0)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(0)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .newLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    0, null, null, barrier);
            check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");

            LongBuffer waitSemaphore = stack.longs(imageAvailable);
            IntBuffer waitStages = stack.ints(VK_PIPELINE_STAGE_TRANSFER_BIT);
            PointerBuffer commandBuffers = stack.pointers(commandBuffer);
            LongBuffer signalSemaphore = stack.longs(renderFinished);
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(waitSemaphore)
                    .pWaitDstStageMask(waitStages)
                    .pCommandBuffers(commandBuffers)
                    .pSignalSemaphores(signalSemaphore);
            check(vkQueueSubmit(queue, submit, fence), "vkQueueSubmit");
            check(vkWaitForFences(device, fence, true, NO_TIMEOUT), "vkWaitForFences");
            check(vkResetFences(device, fence), "vkResetFences");

            VkPresentInfoKHR present = VkPresentInfoKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .pWaitSemaphores(signalSemaphore)
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(handle))
                    .pImageIndices(stack.ints(index));
            int presented = vkQueuePresentKHR(queue, present);
            if (presented != VK_SUCCESS && presented != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkQueuePresentKHR a échoué (VkResult " + presented + ")");
            }
            check(vkQueueWaitIdle(queue), "vkQueueWaitIdle");
            return "image " + index + " effacée puis présentée";
        }
    }

    public long handle() {
        return handle;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public int format() {
        return format;
    }

    public long[] images() {
        return images.clone();
    }

    public long imageAvailable() {
        return imageAvailable;
    }

    public long renderFinished() {
        return renderFinished;
    }

    public long fence() {
        return fence;
    }

    public String describe() {
        return width + "x" + height + ", " + images.length + " images, format " + format
                + ", mode de présentation " + presentModeName(presentMode);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        VkDevice device = context.device();
        vkDeviceWaitIdle(device);
        vkDestroyFence(device, fence, null);
        vkDestroySemaphore(device, renderFinished, null);
        vkDestroySemaphore(device, imageAvailable, null);
        vkDestroySwapchainKHR(device, handle, null);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " a échoué ("
                    + resultName(result) + " / VkResult " + result + ")");
        }
    }

    /**
     * Création de la swapchain avec une courte reprise sur les erreurs transitoires : la
     * fenêtre peut encore porter la swapchain DXGI d'une session précédente ou d'une recréation
     * GL en cours ({@code VK_ERROR_NATIVE_WINDOW_IN_USE_KHR}, {@code VK_ERROR_SURFACE_LOST_KHR}).
     * Deux essais espacés de 50 ms : au-delà, la reprise est orchestrée par l'appelant
     * (cadence longue, hors chemin critique d'une frame).
     */
    private static int createSwapchain(
            VkDevice device, VkSwapchainCreateInfoKHR info, LongBuffer out) {
        int result = VK_SUCCESS;
        for (int attempt = 0; attempt < 2; attempt++) {
            result = vkCreateSwapchainKHR(device, info, null, out);
            if (result == VK_SUCCESS) {
                return result;
            }
            if (result != VK_ERROR_NATIVE_WINDOW_IN_USE_KHR && result != VK_ERROR_SURFACE_LOST_KHR) {
                return result;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return result;
            }
        }
        return result;
    }

    /** Nom lisible des VkResult courants pour les journaux. */
    static String resultName(int result) {
        return switch (result) {
            case VK_ERROR_OUT_OF_HOST_MEMORY -> "VK_ERROR_OUT_OF_HOST_MEMORY";
            case VK_ERROR_OUT_OF_DEVICE_MEMORY -> "VK_ERROR_OUT_OF_DEVICE_MEMORY";
            case VK_ERROR_INITIALIZATION_FAILED -> "VK_ERROR_INITIALIZATION_FAILED";
            case VK_ERROR_DEVICE_LOST -> "VK_ERROR_DEVICE_LOST";
            case VK_ERROR_SURFACE_LOST_KHR -> "VK_ERROR_SURFACE_LOST_KHR";
            case VK_ERROR_NATIVE_WINDOW_IN_USE_KHR -> "VK_ERROR_NATIVE_WINDOW_IN_USE_KHR";
            case VK_ERROR_OUT_OF_DATE_KHR -> "VK_ERROR_OUT_OF_DATE_KHR";
            case VK_SUBOPTIMAL_KHR -> "VK_SUBOPTIMAL_KHR";
            case VK_TIMEOUT -> "VK_TIMEOUT";
            default -> "VK_ERROR";
        };
    }
    /** Mode de présentation : override explicite, sinon option V-Sync du jeu. */
    private static int selectPresentMode(List<Integer> modes, boolean vsync) {
        String request = System.getProperty("xalvulkan.present");
        if (request == null) {
            request = System.getenv("XALVULKAN_PRESENT");
        }
        if (request != null && !request.isBlank()) {
            int wanted = switch (SwapchainChoice.normalizePresent(request)) {
                case "immediate" -> VK_PRESENT_MODE_IMMEDIATE_KHR;
                case "fifo" -> VK_PRESENT_MODE_FIFO_KHR;
                default -> VK_PRESENT_MODE_MAILBOX_KHR;
            };
            // Mode demandé s'il est réellement proposé par la surface, sinon FIFO (V-Sync)
            // plutôt qu'un vkCreateSwapchainKHR en échec.
            return SwapchainChoice.choosePresentMode(modes, wanted, VK_PRESENT_MODE_FIFO_KHR);
        }
        if (vsync) {
            return VK_PRESENT_MODE_FIFO_KHR;
        }
        return SwapchainChoice.chooseUncappedPresentMode(modes,
                VK_PRESENT_MODE_IMMEDIATE_KHR, VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_FIFO_KHR);
    }

    /** Nom lisible du mode de présentation pour les journaux. */
    private static String presentModeName(int presentMode) {
        return switch (presentMode) {
            case VK_PRESENT_MODE_IMMEDIATE_KHR -> "immediate (non plafonne, tearing possible ;"
                    + " en fenetre Windows DXGI peut malgre tout plafonner au rafraichissement)";
            case VK_PRESENT_MODE_MAILBOX_KHR -> "mailbox (non plafonne, sans tearing)";
            case VK_PRESENT_MODE_FIFO_KHR -> "fifo (V-Sync)";
            case VK_PRESENT_MODE_FIFO_RELAXED_KHR -> "fifo relaxe";
            default -> String.valueOf(presentMode);
        };
    }
}