package org.xaltar.xalvulkan;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * État des shaderpacks Iris lu dans {@code config/iris.properties} : la composition
 * GL → Vulkan n'est utile que si un shaderpack est réellement actif
 * ({@code enableShaders=true} et {@code shaderpack} défini, différent de {@code off}).
 */
public final class IrisState {
    private IrisState() {
    }

    /**
     * Clé {@code enableShaders} absente : comportement historique (shaders considérés
     * comme activés) pour ne pas couper la composition sur une configuration inconnue.
     */
    public static boolean shadersActive(List<String> lines) {
        boolean enabled = true;
        String pack = "";
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            int separator = line.indexOf('=');
            if (separator <= 0) {
                continue;
            }
            String key = line.substring(0, separator).trim();
            String value = line.substring(separator + 1).trim();
            if (key.equalsIgnoreCase("enableShaders")) {
                enabled = !value.equalsIgnoreCase("false") && !value.equals("0");
            } else if (key.equalsIgnoreCase("shaderpack")) {
                pack = value;
            }
        }
        return enabled && packActive(pack);
    }

    public static boolean packActive(String pack) {
        if (pack == null || pack.isEmpty()) {
            return false;
        }
        return !pack.equalsIgnoreCase("off") && !pack.equalsIgnoreCase("(off)");
    }

    public static boolean shadersActive(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return false;
        }
        try {
            return shadersActive(Files.readAllLines(file));
        } catch (IOException error) {
            return false;
        }
    }

    public static boolean installed() {
        try {
            return FabricLoader.getInstance().isModLoaded("iris");
        } catch (Throwable unavailable) {
            return false;
        }
    }

    public static Path file() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("iris.properties");
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** Vrai quand Iris est chargé et qu'un shaderpack y est activé. */
    public static boolean active() {
        return installed() && shadersActive(file());
    }
}
