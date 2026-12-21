package org.xaltar.xalvulkan.probe;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProbeReportTest {
    private static int version(int major, int minor, int patch) {
        return (major << 22) | (minor << 12) | patch;
    }

    @Test
    void formatsPackedVulkanVersions() {
        assertEquals("1.3.280", ProbeReport.formatVersion(version(1, 3, 280)));
        assertEquals("1.4.359", ProbeReport.formatVersion(version(1, 4, 359)));
        assertEquals("1.1.0", ProbeReport.formatVersion(version(1, 1, 0)));
    }

    @Test
    void namesDeviceTypes() {
        assertEquals("discrete", ProbeReport.deviceTypeName(2));
        assertEquals("integrated", ProbeReport.deviceTypeName(1));
        assertEquals("other", ProbeReport.deviceTypeName(0));
        assertEquals("unknown(9)", ProbeReport.deviceTypeName(9));
    }

    @Test
    void aggregeAdaptersAndTrackedExtensions() {
        ProbeReport.Adapter adapter = new ProbeReport.Adapter(
                "Fake GPU",
                version(1, 4, 300),
                "discrete",
                List.of("VK_KHR_swapchain", "VK_AMD_anti_lag"),
                List.of("VK_KHR_surface", "VK_KHR_win32_surface"));
        ProbeReport report = ProbeReport.of(version(1, 4, 359), List.of(adapter));

        assertTrue(report.available());
        assertTrue(adapter.supports("VK_AMD_anti_lag"));
        assertTrue(adapter.supports("VK_KHR_win32_surface"));
        assertFalse(adapter.supports("VK_NV_low_latency2"));
        assertTrue(adapter.missingRequired().isEmpty());
        assertEquals(4, adapter.extensionCount());

        String text = report.format();
        assertTrue(text.contains("chargeur Vulkan 1.4.359"));
        assertTrue(text.contains("Fake GPU (discrete, Vulkan 1.4.300, 4 extensions)"));
        assertTrue(text.contains("[x] VK_KHR_swapchain"));
        assertTrue(text.contains("[x] VK_KHR_win32_surface"));
        assertTrue(text.contains("[x] VK_AMD_anti_lag"));
        assertTrue(text.contains("[ ] VK_NV_low_latency2"));
        assertTrue(text.contains("[ ] VK_EXT_hdr_metadata"));
    }

    @Test
    void listsMissingRequiredExtensions() {
        ProbeReport.Adapter adapter = new ProbeReport.Adapter(
                "Fake GPU", version(1, 4, 0), "discrete", List.of("VK_AMD_anti_lag"), List.of());
        assertEquals(
                List.of("VK_KHR_surface", "VK_KHR_swapchain"),
                adapter.missingRequired().stream().map(ExtensionCatalog.Entry::name).toList());
    }

    @Test
    void reportsUnavailableRuns() {
        ProbeReport report = ProbeReport.unavailable("vulkan-1.dll introuvable");
        assertFalse(report.available());
        assertEquals("Vulkan indisponible : vulkan-1.dll introuvable", report.format());

        ProbeReport empty = ProbeReport.of(version(1, 3, 0), List.of());
        assertTrue(empty.format().contains("aucun adaptateur Vulkan détecté"));
    }
}
