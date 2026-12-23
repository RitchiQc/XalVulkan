package org.xaltar.xalvulkan.probe;

import java.util.List;

/**
 * Extensions Vulkan suivies par XalVulkan et XalOptimizer, avec leur rôle et
 * leur caractère indispensable. Sert à la fois à la sonde de capacités et au
 * futur backend (swapchain, latence, upscaling).
 */
public final class ExtensionCatalog {
    public enum Role {
        SURFACE,
        SWAPCHAIN,
        LATENCY,
        HDR,
        DEBUG
    }

    public enum Scope {
        /** Déclarée à la création de l'instance (`vkEnumerateInstanceExtensionProperties`). */
        INSTANCE,
        /** Déclarée à la création du device (`vkEnumerateDeviceExtensionProperties`). */
        DEVICE
    }

    public record Entry(String name, Role role, Scope scope, boolean required, String purpose) {
    }

    public static final List<Entry> TRACKED = List.of(
            new Entry("VK_KHR_surface", Role.SURFACE, Scope.INSTANCE, true, "surface de présentation"),
            new Entry("VK_KHR_win32_surface", Role.SURFACE, Scope.INSTANCE, false, "surface Windows"),
            new Entry("VK_KHR_xcb_surface", Role.SURFACE, Scope.INSTANCE, false, "surface Linux X11"),
            new Entry("VK_EXT_metal_surface", Role.SURFACE, Scope.INSTANCE, false, "surface macOS"),
            new Entry("VK_KHR_swapchain", Role.SWAPCHAIN, Scope.DEVICE, true, "échange d'images avec la fenêtre"),
            new Entry("VK_KHR_present_id", Role.SWAPCHAIN, Scope.DEVICE, false, "suivi des présentations"),
            new Entry("VK_EXT_full_screen_exclusive", Role.SWAPCHAIN, Scope.DEVICE, false,
                    "plein écran exclusif (présentation non plafonnée en fenêtré Windows)"),
            new Entry("VK_AMD_anti_lag", Role.LATENCY, Scope.DEVICE, false, "AMD Anti-Lag 2"),
            new Entry("VK_NV_low_latency2", Role.LATENCY, Scope.DEVICE, false, "NVIDIA Reflex"),
            new Entry("VK_EXT_hdr_metadata", Role.HDR, Scope.DEVICE, false, "métadonnées HDR"),
            new Entry("VK_EXT_debug_utils", Role.DEBUG, Scope.INSTANCE, false, "messages de validation")
    );

    private ExtensionCatalog() {
    }

    public static boolean has(List<String> extensions, String name) {
        return extensions != null && extensions.contains(name);
    }

    private static boolean present(Entry entry, List<String> device, List<String> instance) {
        return has(entry.scope() == Scope.INSTANCE ? instance : device, entry.name());
    }

    /** Extensions suivies présentes sur le périphérique ou l'instance, filtrées par rôle. */
    public static List<Entry> present(List<String> deviceExtensions, List<String> instanceExtensions, Role role) {
        return TRACKED.stream()
                .filter(entry -> entry.role() == role && present(entry, deviceExtensions, instanceExtensions))
                .toList();
    }

    /** Extensions indispensables absentes du périphérique ou de l'instance. */
    public static List<Entry> missing(List<String> deviceExtensions, List<String> instanceExtensions) {
        return TRACKED.stream()
                .filter(entry -> entry.required() && !present(entry, deviceExtensions, instanceExtensions))
                .toList();
    }
}
