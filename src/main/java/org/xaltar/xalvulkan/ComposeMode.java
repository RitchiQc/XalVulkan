package org.xaltar.xalvulkan;

/**
 * Mode de composition GL → Vulkan demandé par {@code -Dxalvulkan.compose} /
 * {@code XALVULKAN_COMPOSE}.
 */
public enum ComposeMode {
    /** Aucun drapeau : composition uniquement si un render scale (XALVULKAN_SCALE < 1) est demandé. */
    OFF,
    /** Drapeau explicite (true/on/1) : comportement historique, la composition 1:1 exige compose.force. */
    ON,
    /** auto : composition si un shaderpack Iris est actif ou si un render scale < 1 est demandé. */
    AUTO;

    public static ComposeMode parse(String value) {
        if (value == null || value.isBlank()) {
            return OFF;
        }
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("auto")) {
            return AUTO;
        }
        if (trimmed.equalsIgnoreCase("true") || trimmed.equalsIgnoreCase("on") || trimmed.equals("1")) {
            return ON;
        }
        return OFF;
    }

    /** La composition est-elle demandée (avant la règle « 1:1 sans force ignorée ») ? */
    public boolean requestsComposition(boolean upscale, boolean irisShaders) {
        return switch (this) {
            case ON -> true;
            case AUTO -> upscale || irisShaders;
            case OFF -> upscale;
        };
    }

    /** La composition démarre-t-elle (ou reste-t-elle active) dans cet état ? */
    public boolean composes(boolean upscale, boolean irisShaders, boolean forced) {
        return switch (this) {
            case ON -> upscale || forced;
            case AUTO -> upscale || irisShaders;
            case OFF -> upscale;
        };
    }
}
