package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.XalVulkan;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * Runtime du backend Vulkan natif Blaze3D (Phase 2.0). Désactivé par défaut :
 * {@code -Dxalvulkan.blaze=vulkan} (ou {@code XALVULKAN_BLAZE=vulkan}). L'installation passe
 * par réflexion sur le champ statique {@link GpuDevice} de {@link RenderSystem} (indépendant
 * du mapping). Toute erreur fatale rebascule sur le {@code GlDevice} sans crash.
 */
public final class Blaze {
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    private static final String MODE = detectMode();
    public static final boolean REQUESTED = MODE != null;
    public static final boolean AUTO = "auto".equals(MODE);

    private static volatile VkBlazeEncoder encoder;
    private static Field deviceField;
    private static GpuDevice glDevice;
    private static VkBlazeDevice vkDevice;
    private static boolean tried;
    private static boolean active;
    private static boolean failed;
    private static boolean presented;
    private static boolean resizePending;
    private static long nextIrisPoll;

    private Blaze() {
    }

    private static String detectMode() {
        String value = System.getProperty("xalvulkan.blaze");
        if (value == null) {
            value = System.getenv("XALVULKAN_BLAZE");
        }
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toLowerCase();
        if (normalized.equals("auto")) {
            return "auto";
        }
        return switch (normalized) {
            case "true", "on", "1", "vulkan" -> "vulkan";
            default -> null;
        };
    }

    /** Tente l'installation (une seule fois). Vrai si le device Vulkan est en place. */
    public static boolean tryInstall() {
        if (tried || !REQUESTED) {
            return active;
        }
        tried = true;
        try {
            deviceField = findDeviceField();
            if (deviceField == null) {
                throw new IllegalStateException("champ DEVICE introuvable dans RenderSystem");
            }
            GpuDevice current = (GpuDevice) deviceField.get(null);
            if (current instanceof VkBlazeDevice blaze) {
                vkDevice = blaze;
                active = true;
                return true;
            }
            if (current == null || current.getBackendName() == null
                    || !current.getBackendName().toLowerCase().contains("opengl")) {
                throw new IllegalStateException("device courant non OpenGL");
            }
            glDevice = current;
            if (AUTO && org.xaltar.xalvulkan.IrisState.installed()
                    && org.xaltar.xalvulkan.IrisState.active()) {
                LOG.info("Blaze3D Vulkan (auto) : shaderpack Iris actif → OpenGL");
                return false;
            }
            if (BlazeShaders.source() == null) {
                BlazeShaders.source(new BlazeShaderSource(
                        net.minecraft.client.Minecraft.getInstance().getResourceManager()));
            }
            vkDevice = VkBlazeDevice.create();
            deviceField.set(null, vkDevice);
            active = true;
            resizePending = true;
            LOG.info("Blaze3D Vulkan : backend natif actif (" + vkDevice.getImplementationInformation() + ")");
        } catch (Throwable error) {
            failed = true;
            LOG.warn("Blaze3D Vulkan indisponible, repli OpenGL : " + error);
            restoreGl();
        }
        return active;
    }

    private static Field findDeviceField() {
        for (Field field : RenderSystem.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == GpuDevice.class) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    /** Hook appelé à chaque flip : installe le device si demandé, vrai si Vulkan a présenté. */
    public static boolean presentHook() {
        if (!REQUESTED) {
            return false;
        }
        if (AUTO) {
            maybeHotSwap();
        }
        if (!active) {
            tryInstall();
        }
        return consumePresented();
    }

    /** Bascule à chaud selon l'état des shaderpacks Iris (mode {@code auto}). */
    private static void maybeHotSwap() {
        long now = System.nanoTime();
        if (now < nextIrisPoll) {
            return;
        }
        nextIrisPoll = now + 100_000_000L;
        boolean shaders = org.xaltar.xalvulkan.IrisState.installed()
                && org.xaltar.xalvulkan.IrisState.active();
        if (shaders && active) {
            active = false;
            restoreGl();
            resizePending = true;
            LOG.info("Blaze3D Vulkan : shaderpack Iris actif → retour OpenGL (flip natif)");
        } else if (!shaders && !active && !failed && tried && glDevice != null && deviceField != null) {
            try {
                if (vkDevice == null) {
                    vkDevice = VkBlazeDevice.create();
                }
                deviceField.set(null, vkDevice);
                active = true;
                resizePending = true;
                LOG.info("Blaze3D Vulkan : shaders Iris coupés → backend Vulkan réactivé");
            } catch (Throwable error) {
                failed = true;
                LOG.warn("Blaze3D Vulkan : réactivation impossible : " + error);
                restoreGl();
            }
        }
    }

    /** Hook appelé au tick : vrai si les cibles doivent être recréées (bascule de device). */
    public static boolean resizeHook() {
        return REQUESTED && consumeResize();
    }

    public static boolean active() {
        return active;
    }

    public static boolean failed() {
        return failed;
    }

    /** Le backend a présenté la frame : annuler le flip OpenGL. */
    public static void markPresented() {
        presented = true;
    }

    /** Consommé par {@code XalVulkan.presentFrame}. */
    public static boolean consumePresented() {
        boolean value = presented && active;
        presented = false;
        return value;
    }

    /** Consommé par le mixin Minecraft : reconstruction des cibles après bascule. */
    public static boolean consumeResize() {
        boolean value = resizePending;
        resizePending = false;
        return value;
    }

    /** Erreur fatale pendant une frame : retour immédiat à OpenGL, sans crash. */
    public static void fail(Throwable error) {
        if (failed) {
            return;
        }
        failed = true;
        boolean wasActive = active;
        active = false;
        LOG.warn("Blaze3D Vulkan interrompu, retour OpenGL : " + error);
        restoreGl();
        if (wasActive) {
            resizePending = true;
        }
    }

    private static void restoreGl() {
        if (deviceField == null || glDevice == null) {
            return;
        }
        try {
            deviceField.set(null, glDevice);
        } catch (Throwable error) {
            LOG.warn("Blaze3D Vulkan : restauration OpenGL impossible : " + error);
        }
    }

    static void encoder(VkBlazeEncoder value) {
        encoder = value;
    }

    /** Une image/vue détruite : purge son layout et les framebuffers associés. */
    static void forget(long handle) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.forget(handle);
        }
    }

    static VulkanContext context() {
        return XalVulkan.context();
    }
}
