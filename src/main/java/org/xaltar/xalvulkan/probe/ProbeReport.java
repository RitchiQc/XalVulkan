package org.xaltar.xalvulkan.probe;

import java.util.List;

/** Résultat de la sonde Vulkan : données pures, formatables et testables. */
public record ProbeReport(boolean available, int loaderVersion, String error, List<Adapter> adapters) {
    public record Adapter(
            String name,
            int apiVersion,
            String deviceType,
            List<String> deviceExtensions,
            List<String> instanceExtensions) {
        public boolean supports(String extension) {
            return ExtensionCatalog.has(deviceExtensions, extension)
                    || ExtensionCatalog.has(instanceExtensions, extension);
        }

        public List<ExtensionCatalog.Entry> missingRequired() {
            return ExtensionCatalog.missing(deviceExtensions, instanceExtensions);
        }

        public int extensionCount() {
            return deviceExtensions.size() + instanceExtensions.size();
        }
    }

    public static ProbeReport unavailable(String error) {
        return new ProbeReport(false, 0, error, List.of());
    }

    public static ProbeReport of(int loaderVersion, List<Adapter> adapters) {
        return new ProbeReport(true, loaderVersion, null, List.copyOf(adapters));
    }

    /** Formate une version Vulkan encodée (`VK_MAKE_VERSION`) en `majeure.mineure.patch`. */
    public static String formatVersion(int version) {
        return (version >>> 22) + "." + ((version >>> 12) & 0x3FF) + "." + (version & 0xFFF);
    }

    public static String deviceTypeName(int type) {
        return switch (type) {
            case 0 -> "other";
            case 1 -> "integrated";
            case 2 -> "discrete";
            case 3 -> "virtual";
            case 4 -> "cpu";
            default -> "unknown(" + type + ")";
        };
    }

    public String format() {
        StringBuilder out = new StringBuilder();
        if (!available) {
            return out.append("Vulkan indisponible : ").append(error).toString();
        }
        out.append("chargeur Vulkan ").append(formatVersion(loaderVersion));
        if (adapters.isEmpty()) {
            return out.append("\n  aucun adaptateur Vulkan détecté").toString();
        }
        for (Adapter adapter : adapters) {
            out.append("\n  ")
                    .append(adapter.name())
                    .append(" (")
                    .append(adapter.deviceType())
                    .append(", Vulkan ")
                    .append(formatVersion(adapter.apiVersion()))
                    .append(", ")
                    .append(adapter.extensionCount())
                    .append(" extensions)");
            for (ExtensionCatalog.Entry entry : ExtensionCatalog.TRACKED) {
                out.append("\n    ")
                        .append(adapter.supports(entry.name()) ? "[x] " : "[ ] ")
                        .append(entry.name());
            }
        }
        return out.toString();
    }
}
