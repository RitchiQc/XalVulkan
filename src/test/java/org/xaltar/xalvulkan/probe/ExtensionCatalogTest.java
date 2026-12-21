package org.xaltar.xalvulkan.probe;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionCatalogTest {
    @Test
    void detectsTrackedExtensions() {
        List<String> extensions = List.of(
                "VK_KHR_surface",
                "VK_KHR_swapchain",
                "VK_AMD_anti_lag",
                "VK_EXT_hdr_metadata");
        assertTrue(ExtensionCatalog.has(extensions, "VK_AMD_anti_lag"));
        assertFalse(ExtensionCatalog.has(extensions, "VK_NV_low_latency2"));
        assertFalse(ExtensionCatalog.has(null, "VK_AMD_anti_lag"));
    }

    @Test
    void filtersPresentExtensionsByRole() {
        List<String> device = List.of("VK_KHR_swapchain", "VK_AMD_anti_lag");
        List<String> instance = List.of("VK_KHR_surface", "VK_KHR_win32_surface");
        List<ExtensionCatalog.Entry> latency = ExtensionCatalog.present(device, instance, ExtensionCatalog.Role.LATENCY);
        assertEquals(1, latency.size());
        assertEquals("VK_AMD_anti_lag", latency.get(0).name());

        assertTrue(ExtensionCatalog.present(device, instance, ExtensionCatalog.Role.HDR).isEmpty());
        assertEquals(2, ExtensionCatalog.present(device, instance, ExtensionCatalog.Role.SURFACE).size());
        assertEquals(1, ExtensionCatalog.present(device, instance, ExtensionCatalog.Role.SWAPCHAIN).size());
    }

    @Test
    void listsMissingRequiredExtensions() {
        List<ExtensionCatalog.Entry> missing = ExtensionCatalog.missing(List.of("VK_KHR_swapchain"), List.of());
        assertEquals(List.of("VK_KHR_surface"), missing.stream().map(ExtensionCatalog.Entry::name).toList());

        assertTrue(ExtensionCatalog
                .missing(List.of("VK_KHR_swapchain"), List.of("VK_KHR_surface"))
                .isEmpty());
    }
}
