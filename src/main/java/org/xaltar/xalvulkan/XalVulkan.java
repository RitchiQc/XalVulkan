package org.xaltar.xalvulkan;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xaltar.xallib.log.LogRecord;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.probe.ProbeReport;
import org.xaltar.xalvulkan.probe.VulkanProbe;
import org.xaltar.xalvulkan.vk.FrameCompositor;
import org.xaltar.xalvulkan.vk.Swapchain;
import org.xaltar.xalvulkan.vk.TriangleRenderer;
import org.xaltar.xalvulkan.vk.VkSurface;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.IntBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;

/**
 * Point d'entrée client de XalVulkan.
 *
 * <p>V0 : au démarrage, la sonde Vulkan énumère les adaptateurs et leurs
 * extensions (swapchain, latence AMD/NVIDIA, HDR…) et journalise le rapport.
 * Rien n'est encore substitué au rendu OpenGL de Minecraft : le backend
 * Vulkan viendra dans une étape ultérieure.
 */
public final class XalVulkan implements ClientModInitializer {
    public static final String MOD_ID = "xalvulkan";
    private static final Logger SLF4J = LoggerFactory.getLogger("XalVulkan");
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    private static volatile ProbeReport report;
    private static volatile VulkanContext context;
    private static volatile VkSurface surface;
    private static volatile Swapchain swapchain;
    private static volatile TriangleRenderer triangleRenderer;
    private static volatile FrameCompositor frameCompositor;
    private static volatile long windowHandle;
    private static volatile String activeMode = "";
    private static final String MODE_COMPOSE = "compose";
    private static final String MODE_FRAME = "frame";
    private static volatile long frameStartNanos;
    private static volatile long frameCount;
    private static volatile boolean gameVsync = true;
    private static volatile long fpsWindowStart;
    private static volatile boolean upscaleActive;
    private static volatile boolean resizeRequested;
    private static volatile boolean tickHandled;

    @Override
    public void onInitializeClient() {
        XalLog.addSink(XalVulkan::forwardLog);
        String version = FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("dev");
        LOG.info("XalVulkan " + version + " - sonde des capacités Vulkan");
        ProbeReport result = VulkanProbe.run();
        report = result;
        for (String line : result.format().split("\n")) {
            LOG.info(line);
        }
        try {
            context = VulkanContext.create();
            LOG.info("Contexte Vulkan V1 : " + context.describe());
            LOG.info("Contexte Vulkan V1 : " + context.recordEmptyCommandBuffer());
        } catch (Throwable error) {
            // Un OutOfMemoryError (pile LWJGL saturée) ne doit jamais tuer le jeu.
            LOG.warn("Contexte Vulkan V1 indisponible : " + describe(error));
        }
    }

    public static boolean isTickHandled() {
        return tickHandled;
    }

    /** Appelé au premier tick (la fenêtre GLFW existe) : surface, swapchain et présentation. */
    public static void onFirstTick(long glfwWindow) {
        onFirstTick(glfwWindow, true);
    }

    /** {@code vsync} reflète l option V-Sync du jeu : désactivée → présentation non plafonnée. */
    public static void onFirstTick(long glfwWindow, boolean vsync) {
        tickHandled = true;
        windowHandle = glfwWindow;
        gameVsync = vsync;
        LOG.info("Options du jeu : V-Sync " + (vsync ? "activé" : "désactivé"));
        if (context == null) {
            LOG.warn("Swapchain V2 ignorée : aucun contexte Vulkan");
            return;
        }
        try {
            LOG.info("Fenêtre GLFW : 0x" + Long.toHexString(glfwWindow));
            surface = VkSurface.create(context, glfwWindow);
            LOG.info("Surface Vulkan V2 : " + surface.description());
            swapchain = Swapchain.create(context, surface, gameVsync);
            LOG.info("Swapchain V2 : " + swapchain.describe());
            if (demoSwapchain()) {
                LOG.info("Swapchain V2 : " + swapchain.clearAndPresent());
            } else if (composeDemo()) {
                float renderScale = renderScale();
                boolean upscale = renderScale < 0.99f;
                if (!upscale && !composeForced()) {
                    // Composition 1:1 = copie complète par frame sans aucun gain : on laisse
                    // le flip OpenGL natif (aucun coût FPS).
                    LOG.info("Rendu V3.2 : composition 1:1 sans effet ignorée : rendu OpenGL natif (aucun coût FPS)"
                            + " (-Dxalvulkan.compose.force=true pour la forcer)");
                } else {
                    activeMode = MODE_COMPOSE;
                    frameCompositor = FrameCompositor.create(context, swapchain, renderScale, renderSharpen());
                    LOG.info("Rendu V3.2 : " + frameCompositor.describe());
                    LOG.info("Rendu V3.2 : composition OpenGL → Vulkan active (flipFrame intercepté)");
                    if (upscale) {
                        upscaleActive = true;
                        resizeRequested = true;
                        LOG.info("Render scale x" + renderScale
                                + " : framebuffer GL réduit, upscale Vulkan actif");
                    }
                }
            } else if (frameDemo()) {
                activeMode = MODE_FRAME;
                triangleRenderer = TriangleRenderer.create(context, swapchain);
                frameStartNanos = System.nanoTime();
                LOG.info("Rendu V3.1 : " + triangleRenderer.describe());
                LOG.info("Rendu V3.1 : boucle de présentation active (flipFrame intercepté)");
            } else {
                LOG.info("Swapchain V2 : présentation de démonstration désactivée "
                        + "(-Dxalvulkan.demoSwapchain=true pour la vider, "
                        + "-Dxalvulkan.frame=true pour le triangle V3, "
                        + "-Dxalvulkan.compose=true + XALVULKAN_SCALE<1 pour la composition/upscale V3.2)");
            }
        } catch (Throwable error) {
            LOG.warn("Swapchain V2 indisponible : " + describe(error));
        }
    }

    /**
     * La présentation d'une image mauve de démonstration (V2) recouvre la
     * fenêtre du jeu (même HWND que le contexte OpenGL) : elle n'a donc lieu
     * que sur demande explicite.
     */
    private static boolean demoSwapchain() {
        return flag("xalvulkan.demoSwapchain", "XALVULKAN_DEMO");
    }

    /** Rendu d'un triangle Vulkan (V3) à la place de l'image du jeu, sur demande explicite. */
    private static boolean frameDemo() {
        return flag("xalvulkan.frame", "XALVULKAN_FRAME");
    }

    /**
     * Composition OpenGL → Vulkan (V3.2) : la frame du jeu passe par la swapchain
     * Vulkan. Activée explicitement ou automatiquement dès qu'un render scale
     * (XALVULKAN_SCALE < 1) est demandé, même sans drapeau compose.
     */
    private static boolean composeDemo() {
        return flag("xalvulkan.compose", "XALVULKAN_COMPOSE") || renderScale() < 0.99f;
    }

    /** Force la composition 1:1 malgré l\'absence d\'effet (`-Dxalvulkan.compose.force=true`). */
    private static boolean composeForced() {
        return flag("xalvulkan.compose.force", "XALVULKAN_COMPOSE_FORCE");
    }

    /** Render scale effectif du framebuffer GL du jeu (1.0 si l\'upscale Vulkan est inactif). */
    public static float framebufferScale() {
        return upscaleActive ? renderScale() : 1.0f;
    }

    /** Consommé par MinecraftMixin : force un redimensionnement du framebuffer principal. */
    public static boolean consumeResizeRequest() {
        boolean requested = resizeRequested;
        resizeRequested = false;
        return requested;
    }

    /**
     * Facteur de rendu interne (0,25 à 1,0) pour la chaîne d'upscaling (V4) :
     * la frame est réduite dans une cible intermédiaire puis agrandie vers la
     * swapchain. 1,0 = composition directe (V3.2).
     */
    private static float renderScale() {
        String value = System.getProperty("xalvulkan.scale");
        if (value == null) {
            value = System.getenv("XALVULKAN_SCALE");
        }
        if (value == null || value.isBlank()) {
            return 1.0f;
        }
        try {
            return Math.max(0.25f, Math.min(1.0f, Float.parseFloat(value.trim())));
        } catch (NumberFormatException error) {
            return 1.0f;
        }
    }

    /** Force de la netteté adaptative (0 à 1, défaut 0,5) appliquée en mode upscale. */
    private static float renderSharpen() {
        String value = System.getProperty("xalvulkan.sharpen");
        if (value == null) {
            value = System.getenv("XALVULKAN_SHARPEN");
        }
        if (value == null || value.isBlank()) {
            return 0.5f;
        }
        try {
            return Math.max(0.0f, Math.min(1.0f, Float.parseFloat(value.trim())));
        } catch (NumberFormatException error) {
            return 0.5f;
        }
    }

    private static boolean flag(String property, String environment) {
        String value = System.getProperty(property);
        if (value == null) {
            value = System.getenv(environment);
        }
        return value != null && Boolean.parseBoolean(value);
    }

    /**
     * Appelée à chaque fin de frame du jeu (mixins sur `flipFrame`) : présente
     * la frame Vulkan à la place du flip OpenGL. Retourne {@code true} si la
     * frame a été présentée (le flip GL est alors annulé).
     */
    public static boolean presentFrame() {
        maybeResize();
        FrameCompositor compositor = frameCompositor;
        if (compositor != null) {
            try {
                compositor.captureAndPresent();
                long count = ++frameCount;
                if (count % 600 == 1) {
                    fpsWindowStart = System.nanoTime();
                } else if (count % 600 == 0) {
                    double seconds = (System.nanoTime() - fpsWindowStart) / 1_000_000_000.0;
                    long fps = seconds > 0 ? Math.round(600 / seconds) : 0;
                    LOG.info("Rendu V3.2 : " + count + " frames composées (OpenGL → Vulkan), "
                            + fps + " FPS");
                }
                return true;
            } catch (Throwable error) {
                LOG.warn("Rendu V3.2 interrompu : " + describe(error));
                frameCompositor = null;
                return false;
            }
        }
        TriangleRenderer renderer = triangleRenderer;
        if (renderer == null) {
            return false;
        }
        try {
            float seconds = (System.nanoTime() - frameStartNanos) / 1_000_000_000.0f;
            renderer.renderAndPresent(seconds);
            long count = ++frameCount;
            if (count % 600 == 0) {
                LOG.info("Rendu V3.1 : " + count + " frames Vulkan présentées");
            }
            return true;
        } catch (Throwable error) {
            LOG.warn("Rendu V3.1 interrompu : " + describe(error));
            triangleRenderer = null;
            return false;
        }
    }

    /** Détecte un changement de taille de fenêtre et recrée swapchain + renderer. */
    private static void maybeResize() {
        long window = windowHandle;
        if (window == 0L) {
            return;
        }
        try {
            if (resizeTest() && frameCount == 300) {
                LOG.info("Test de redimensionnement : 1024x600");
                GLFW.glfwSetWindowSize(window, 1024, 600);
            }
            Swapchain current = swapchain;
            if (current == null) {
                return;
            }
            try (MemoryStack stack = stackPush()) {
                IntBuffer width = stack.mallocInt(1);
                IntBuffer height = stack.mallocInt(1);
                GLFW.glfwGetFramebufferSize(window, width, height);
                int framebufferWidth = width.get(0);
                int framebufferHeight = height.get(0);
                if (framebufferWidth > 0 && framebufferHeight > 0
                        && (framebufferWidth != current.width() || framebufferHeight != current.height())) {
                    recreateForSize(framebufferWidth, framebufferHeight);
                }
            }
        } catch (Throwable error) {
            LOG.warn("Redimensionnement : " + describe(error));
        }
    }

    private static void recreateForSize(int width, int height) {
        VulkanContext currentContext = context;
        if (currentContext == null) {
            return;
        }
        String mode = activeMode;
        try {
            currentContext.waitIdle();
            if (frameCompositor != null) {
                frameCompositor.close();
                frameCompositor = null;
            }
            if (triangleRenderer != null) {
                triangleRenderer.close();
                triangleRenderer = null;
            }
            if (swapchain != null) {
                swapchain.close();
                swapchain = null;
            }
            swapchain = Swapchain.create(currentContext, surface, gameVsync);
            LOG.info("Redimensionnement : " + width + "x" + height + " → swapchain "
                    + swapchain.width() + "x" + swapchain.height());
            if (MODE_COMPOSE.equals(mode)) {
                frameCompositor = FrameCompositor.create(currentContext, swapchain, renderScale(), renderSharpen());
                LOG.info("Rendu V3.2 : " + frameCompositor.describe());
            } else if (MODE_FRAME.equals(mode)) {
                triangleRenderer = TriangleRenderer.create(currentContext, swapchain);
                LOG.info("Rendu V3.1 : " + triangleRenderer.describe());
            }
        } catch (Throwable error) {
            LOG.warn("Redimensionnement impossible : " + describe(error));
        }
    }

    private static boolean resizeTest() {
        return flag("xalvulkan.resizeTest", "XALVULKAN_RESIZETEST");
    }

    private static String describe(Throwable error) {
        StackTraceElement[] frames = error.getStackTrace();
        String first = frames.length > 0 ? frames[0].toString() : "?";
        String second = frames.length > 1 ? frames[1].toString() : "?";
        String message = error.getMessage() == null ? "(sans message)" : error.getMessage();
        return error.getClass().getSimpleName() + " : " + message
                + " @ " + first + " <- " + second;
    }

    /** Dernier rapport de sonde, ou {@code null} si le client n'a pas encore démarré. */
    public static ProbeReport report() {
        return report;
    }

    public static VulkanContext context() {
        return context;
    }

    public static Swapchain swapchain() {
        return swapchain;
    }

    private static void forwardLog(LogRecord record) {
        switch (record.level()) {
            case ERROR -> {
                if (record.error() == null) {
                    SLF4J.error(record.format());
                } else {
                    SLF4J.error(record.format(), record.error());
                }
            }
            case WARN -> {
                if (record.error() == null) {
                    SLF4J.warn(record.format());
                } else {
                    SLF4J.warn(record.format(), record.error());
                }
            }
            case INFO -> SLF4J.info(record.format());
            case DEBUG -> SLF4J.debug(record.format());
            case TRACE -> SLF4J.trace(record.format());
        }
    }
}
