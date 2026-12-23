package org.xaltar.xalvulkan;

import java.lang.reflect.Method;

/**
 * Pont sans dépendance de compilation vers le backend Blaze3D Vulkan (package {@code blaze},
 * présent uniquement sur 1.21.11). Résolution par réflexion : no-op si le backend est absent
 * (build 26.1) ou désactivé.
 */
public final class BlazeBridge {
    private static final org.xaltar.xallib.log.XalLog LOG = org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private static final Method PRESENT = lookup("presentHook");
    private static final Method RESIZE = lookup("resizeHook");
    private static final Method BEFORE_SWAPCHAIN = lookup("beforeSwapchainCloseHook");
    private static boolean reported;

    private BlazeBridge() {
    }

    private static Method lookup(String name) {
        try {
            Class<?> blaze = Class.forName("org.xaltar.xalvulkan.blaze.Blaze");
            Method method = blaze.getMethod(name);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Vrai si le backend Vulkan a présenté la frame (annule le flip OpenGL). */
    public static boolean present() {
        return call(PRESENT);
    }

    /** Vrai si une reconstruction des cibles est demandée après bascule de device. */
    public static boolean resizePending() {
        return call(RESIZE);
    }

    /** Préviens le backend Blaze3D Vulkan que la swapchain va être détruite (resize). */
    public static void beforeSwapchainClose() {
        invoke(BEFORE_SWAPCHAIN);
    }

    private static void invoke(Method method) {
        if (method == null) {
            return;
        }
        try {
            method.invoke(null);
        } catch (Throwable error) {
            if (!reported) {
                reported = true;
                LOG.warn("Blaze3D Vulkan : pont en erreur : " + error);
            }
        }
    }

    private static boolean call(Method method) {
        if (method == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (Throwable error) {
            if (!reported) {
                reported = true;
                LOG.warn("Blaze3D Vulkan : pont en erreur : " + error);
            }
            return false;
        }
    }
}
