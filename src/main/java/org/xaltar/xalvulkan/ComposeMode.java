package org.xaltar.xalvulkan;

/**
 * Mode de composition GL → Vulkan demandé par {@code -Dxalvulkan.compose} /
 * {@code XALVULKAN_COMPOSE}.
 *
 * <p>La composition 1:1 n'apporte rien à l'image et coûte {@code lecture + Vulkan}
 * ≈ 0,45–0,55 ms/frame : {@link #AUTO} ne compose donc plus que pour un render scale
 * ({@code XALVULKAN_SCALE < 1}) ; les shaderpacks Iris restent en flip OpenGL natif.
 * {@link #AUTO_SHADERS} conserve l'ancien comportement (composition à chaud quand un
 * shaderpack est actif) pour les tests A/B.
 */
public enum ComposeMode {
    /** Aucun drapeau : composition uniquement si un render scale (XALVULKAN_SCALE < 1) est demandé. */
    OFF,
    /** Drapeau explicite (true/on/1) : comportement historique, la composition 1:1 exige compose.force. */
    ON,
    /** auto : composition uniquement si un render scale (XALVULKAN_SCALE < 1) est demandé. */
    AUTO,
    /** auto-shaders : comme l'ancien auto — composition si un shaderpack Iris est actif ou si scale < 1. */
    AUTO_SHADERS;

    public static ComposeMode parse(String value) {
        if (value == null || value.isBlank()) {
            return OFF;
        }
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("auto")) {
            return AUTO;
        }
        if (trimmed.equalsIgnoreCase("auto-shaders") || trimmed.equalsIgnoreCase("autoshaders")) {
            return AUTO_SHADERS;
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
            case AUTO -> upscale;
            case AUTO_SHADERS -> upscale || irisShaders;
            case OFF -> upscale;
        };
    }

    /** La composition démarre-t-elle (ou reste-t-elle active) dans cet état ? */
    public boolean composes(boolean upscale, boolean irisShaders, boolean forced) {
        return switch (this) {
            case ON -> upscale || forced;
            case AUTO -> upscale;
            case AUTO_SHADERS -> upscale || irisShaders;
            case OFF -> upscale;
        };
    }

    /** Mode pilote par l'état des shaderpacks Iris (bascule à chaud armée) ? */
    public boolean watchesIris() {
        return this == AUTO || this == AUTO_SHADERS;
    }
}

