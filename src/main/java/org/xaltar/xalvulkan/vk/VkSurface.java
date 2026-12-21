package org.xaltar.xalvulkan.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.Platform;
import org.lwjgl.vulkan.KHRWin32Surface;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkWin32SurfaceCreateInfoKHR;

import java.nio.LongBuffer;

import static org.lwjgl.glfw.GLFWNativeWin32.glfwGetWin32Window;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;

/**
 * Surface Vulkan de présentation, créée sur la fenêtre GLFW du jeu sans toucher
 * à sa configuration OpenGL : sous Windows, le HWND est récupéré par
 * {@code glfwGetWin32Window} puis {@code vkCreateWin32SurfaceKHR}.
 */
public final class VkSurface implements AutoCloseable {
    private final VkInstance instance;
    private final long handle;
    private final String description;
    private boolean closed;

    private VkSurface(VkInstance instance, long handle, String description) {
        this.instance = instance;
        this.handle = handle;
        this.description = description;
    }

    public long handle() {
        return handle;
    }

    public String description() {
        return description;
    }

    public static VkSurface create(VulkanContext context, long glfwWindow) {
        if (glfwWindow == 0L) {
            throw new IllegalStateException("handle de fenêtre GLFW nul");
        }
        if (Platform.get() != Platform.WINDOWS) {
            throw new IllegalStateException("surface Vulkan : seule la plateforme Windows est prise en charge ("
                    + Platform.get().name().toLowerCase() + ")");
        }
        long hwnd = glfwGetWin32Window(glfwWindow);
        if (hwnd == 0L) {
            throw new IllegalStateException("HWND Windows introuvable pour la fenêtre GLFW");
        }
        try (MemoryStack stack = stackPush()) {
            VkWin32SurfaceCreateInfoKHR info = VkWin32SurfaceCreateInfoKHR.calloc(stack)
                    .sType(KHRWin32Surface.VK_STRUCTURE_TYPE_WIN32_SURFACE_CREATE_INFO_KHR)
                    // Le loader Vulkan ne se sert que du HWND ; LWJGL interdit hinstance = 0.
                    .hinstance(1L)
                    .hwnd(hwnd);
            LongBuffer out = stack.mallocLong(1);
            int result = KHRWin32Surface.vkCreateWin32SurfaceKHR(context.instance(), info, null, out);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkCreateWin32SurfaceKHR a échoué (VkResult " + result + ")");
            }
            return new VkSurface(context.instance(), out.get(0), "Win32 HWND 0x" + Long.toHexString(hwnd));
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        KHRSurface.vkDestroySurfaceKHR(instance, handle, null);
    }
}
