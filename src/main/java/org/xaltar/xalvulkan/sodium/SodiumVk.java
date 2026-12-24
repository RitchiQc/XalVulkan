package org.xaltar.xalvulkan.sodium;

import net.fabricmc.loader.api.FabricLoader;
import org.xaltar.xalvulkan.blaze.BlazeVulkanBridge;

/** Support Sodium : le renderer de terrain OpenGL de Sodium est redirige sur le backend Vulkan de XalVulkan. */
public final class SodiumVk {
    /** Opt-in tant que le renderer de terrain Sodium-Vulkan n est pas branche (-Dxalvulkan.blaze.sodium). */
    private static final boolean ENABLED = System.getProperty("xalvulkan.blaze.sodium") != null;

    private SodiumVk() {
    }

    public static boolean installed() {
        try {
            return FabricLoader.getInstance().isModLoaded("sodium");
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Vrai quand le device Vulkan de XalVulkan est actif, Sodium charge et le module Sodium-Vulkan active. */
    public static boolean active() {
        return ENABLED && BlazeVulkanBridge.available() && installed();
    }
}