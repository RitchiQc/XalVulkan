package org.xaltar.xalvulkan.sodium;

import net.fabricmc.loader.api.FabricLoader;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.blaze.Blaze;
import org.xaltar.xalvulkan.blaze.BlazeVulkanBridge;

/** Support Sodium : le renderer de terrain OpenGL de Sodium est redirige sur le backend Vulkan de XalVulkan. */
public final class SodiumVk {
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    /** Opt-in tant que le renderer de terrain Sodium-Vulkan n est pas valide en jeu (-Dxalvulkan.blaze.sodium). */
    private static final boolean ENABLED = System.getProperty("xalvulkan.blaze.sodium") != null
            || System.getenv("XALVULKAN_BLAZE_SODIUM") != null;
    private static boolean announced;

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
        if (!ENABLED) {
            return false;
        }
        if (BlazeVulkanBridge.available() && installed()) {
            return true;
        }
        if (!announced) {
            announced = true;
            if (!Blaze.REQUESTED) {
                LOG.warn("Sodium-Vulkan : -Dxalvulkan.blaze.sodium actif mais backend Vulkan inactif :"
                        + " ajouter -Dxalvulkan.blaze=vulkan (ou auto)");
            } else if (!Blaze.active()) {
                LOG.warn("Sodium-Vulkan : backend Vulkan inactif (" + Blaze.lastStep()
                        + ") : rendu OpenGL");
            } else if (!installed()) {
                LOG.warn("Sodium-Vulkan : mod sodium absent");
            }
        }
        return false;
    }
}