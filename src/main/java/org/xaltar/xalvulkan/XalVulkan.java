package org.xaltar.xalvulkan;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.MemoryStack;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.nativevk.NativePipelines;
import org.xaltar.xalvulkan.nativevk.NativeTexturedQuadPresenter;
import org.xaltar.xalvulkan.probe.ProbeReport;
import org.xaltar.xalvulkan.probe.VulkanProbe;
import org.xaltar.xalvulkan.vk.FrameCompositor;
import org.xaltar.xalvulkan.vk.Swapchain;
import org.xaltar.xalvulkan.vk.TriangleRenderer;
import org.xaltar.xalvulkan.vk.VkSurface;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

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
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    private static volatile ProbeReport report;
    private static volatile VulkanContext context;
    private static volatile VkSurface surface;
    private static volatile Swapchain swapchain;
    private static volatile TriangleRenderer triangleRenderer;
    private static volatile NativeTexturedQuadPresenter nativePresenter;
    private static volatile FrameCompositor.Readback nativeReadback;
    private static volatile ByteBuffer nativeFrameBuffer;
    private static volatile int nativeFrameWidth;
    private static volatile int nativeFrameHeight;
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
    private static final long IRIS_POLL_NANOS = 100_000_000L;
    private static final long IRIS_SETTLE_NANOS = 500_000_000L;
    private static final int IRIS_DEBOUNCE_POLLS = 2;
    private static volatile ComposeMode composeMode = ComposeMode.OFF;
    private static volatile boolean composeForced;
    private static volatile boolean autoToggleArmed;
    private static volatile long irisNextPollNanos;
    private static volatile boolean irisCandidate;
    private static volatile int irisCandidatePolls;
    private static volatile long irisFileStamp;
    private static volatile long irisFileChangedNanos;
    private static volatile Path irisConfigFile;
    private static volatile long nativeFrames;
    private static volatile long nativeWindowStart;
    private static volatile long demoWindowStartNanos;
    private static volatile long demoWindowFrames;
    /** Sondage du redimensionnement : une frame sur N (appel JNI GLFW évité entre-temps). */
    private static final long RESIZE_POLL_FRAMES = 16L;
    private static volatile long nativeRetryAtNanos;
    private static volatile int nativeRetryAttempts;
    private static final int NATIVE_RETRY_LIMIT = 20;
    private static final int[] demoRecentPhases = new int[4];
    private static int demoPhaseCursor;
    private static final long DEMO_REPORT_NANOS = 2_000_000_000L;

    @Override
    public void onInitializeClient() {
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
        configureComposition();
        try {
            context = VulkanContext.create();
            LOG.info("Contexte Vulkan V1 : " + context.describe());
            LOG.info("Contexte Vulkan V1 : " + context.recordEmptyCommandBuffer());
        } catch (Throwable error) {
            // Un OutOfMemoryError (pile LWJGL saturée) ne doit jamais tuer le jeu.
            LOG.warn("Contexte Vulkan V1 indisponible : " + describe(error));
        }
        if (nativeRequested()) {
            LOG.info("Natif : " + nativeSmokeTest());
        }
    }

    /** Lit le mode de composition (-Dxalvulkan.compose=auto|true|false) et l'état Iris. */
    private static void configureComposition() {
        String composeFlag = System.getProperty("xalvulkan.compose");
        if (composeFlag == null) {
            composeFlag = System.getenv("XALVULKAN_COMPOSE");
        }
        composeMode = ComposeMode.parse(composeFlag);
        composeForced = flag("xalvulkan.compose.force", "XALVULKAN_COMPOSE_FORCE");
        irisConfigFile = IrisState.file();
        autoToggleArmed = composeMode.watchesIris();
        if (composeMode == ComposeMode.AUTO) {
            LOG.info("Composition en mode auto : uniquement si XALVULKAN_SCALE < 1 (shaders Iris en flip OpenGL natif)");
        } else if (composeMode == ComposeMode.AUTO_SHADERS) {
            LOG.info("Composition en mode auto-shaders : si un shaderpack Iris est actif ou si XALVULKAN_SCALE < 1");
        }
    }

    /**
     * Options lues **une seule fois** à l'initialisation : {@code System.getProperty} /
     * {@code System.getenv} (appel natif) ne doivent pas être interrogés dans le hook par frame.
     */
    private static final boolean NATIVE_REQUESTED = flag("xalvulkan.native", "XALVULKAN_NATIVE");
    private static final boolean DEMO_SWAPCHAIN = flag("xalvulkan.demoSwapchain", "XALVULKAN_DEMO");
    private static final boolean FRAME_DEMO = flag("xalvulkan.frame", "XALVULKAN_FRAME");
    private static final boolean RESIZE_TEST = flag("xalvulkan.resizeTest", "XALVULKAN_RESIZETEST");

    private static boolean nativeRequested() {
        return NATIVE_REQUESTED;
    }

    /**
     * Source de la démo native : {@code damier} (défaut, 64×64 animé) ou {@code game}
     * ({@code -Dxalvulkan.native.source=game} : frame du jeu lue en OpenGL et blitée en Vulkan).
     */
    private static boolean nativeSourceGame() {
        String value = System.getProperty("xalvulkan.native.source");
        if (value == null) {
            value = System.getenv("XALVULKAN_NATIVE_SOURCE");
        }
        return value != null && value.trim().equalsIgnoreCase("game");
    }

    /** Crée le presenter natif adapté à la source (damier ou frame du jeu) et ses ressources hôte. */
    private static NativeTexturedQuadPresenter createNativePresenter(
            VulkanContext currentContext, Swapchain currentSwapchain) {
        if (!nativeSourceGame()) {
            releaseNativeFrame();
            return NativeTexturedQuadPresenter.create(currentContext, currentSwapchain);
        }
        NativeTexturedQuadPresenter presenter =
                NativeTexturedQuadPresenter.createGameFrame(currentContext, currentSwapchain);
        releaseNativeFrame();
        // La lecture GL écrit directement dans le staging mappé du presenter : une seule copie.
        nativeReadback = FrameCompositor.Readback.create(currentSwapchain.width(), currentSwapchain.height());
        nativeFrameBuffer = presenter.stagingView();
        nativeFrameWidth = currentSwapchain.width();
        nativeFrameHeight = currentSwapchain.height();
        return presenter;
    }

    private static void releaseNativeFrame() {
        FrameCompositor.Readback readback = nativeReadback;
        nativeReadback = null;
        if (readback != null) {
            try {
                readback.close();
            } catch (Throwable ignored) {
                // libération GL best-effort
            }
        }
        nativeFrameBuffer = null;
        nativeFrameWidth = 0;
        nativeFrameHeight = 0;
    }

    /**
     * Reprise paresseuse de la démo native : quand {@code vkCreateSwapchainKHR} a échoué au
     * démarrage ({@code VK_ERROR_NATIVE_WINDOW_IN_USE_KHR} : plein écran exclusif OpenGL ou
     * swapchain DXGI précédente encore attachée à la fenêtre), on retente une fois par seconde
     * pendant 20 s en début de frame, sans bloquer le jeu plus d'une tentative courte.
     */
    private static void maybeRetryNativeSwapchain() {
        if (!frameDemo() || !nativeRequested()) {
            return;
        }
        if (nativePresenter != null || swapchain != null || surface == null || context == null) {
            return;
        }
        if (nativeRetryAttempts >= NATIVE_RETRY_LIMIT) {
            return;
        }
        long now = System.nanoTime();
        if (now < nativeRetryAtNanos) {
            return;
        }
        nativeRetryAtNanos = now + 1_000_000_000L;
        nativeRetryAttempts++;
        try {
            Swapchain created = Swapchain.create(context, surface, gameVsync);
            swapchain = created;
            LOG.info("Swapchain V2 (reprise " + nativeRetryAttempts + "/" + NATIVE_RETRY_LIMIT
                    + ") : " + created.describe());
            activeMode = MODE_FRAME;
            frameStartNanos = System.nanoTime();
            nativePresenter = createNativePresenter(context, created);
            LOG.info("Natif (nativevk) : " + nativePresenter.describe());
            LOG.info("Natif (nativevk) : boucle de présentation active (flipFrame intercepté, "
                    + (nativeSourceGame()
                    ? "frame du jeu lue en OpenGL puis blit Vulkan dans la même soumission)"
                    : "damier 64x64 défilant)"));
        } catch (Throwable error) {
            if (nativeRetryAttempts == 1 || nativeRetryAttempts % 10 == 0) {
                LOG.warn("Swapchain V2 (reprise " + nativeRetryAttempts + "/" + NATIVE_RETRY_LIMIT
                        + ") : " + describe(error));
            }
            if (nativeRetryAttempts >= NATIVE_RETRY_LIMIT) {
                LOG.warn("Swapchain V2 : reprises épuisées (" + NATIVE_RETRY_LIMIT + " sur 20 s) —"
                        + " fenêtre toujours détenue par le plein écran exclusif OpenGL ;"
                        + " relancer le jeu en mode fenêtré pour activer la démo native");
            }
        }
    }

    /** Lit la frame OpenGL courante dans le buffer hôte (anneau PBO, repli lecture synchrone). */
    private static void readNativeFrame(ByteBuffer destination, int width, int height) {
        destination.clear();
        FrameCompositor.Readback readback = nativeReadback;
        if (readback == null || !readback.read(destination, width, height)) {
            destination.clear();
            FrameCompositor.readFrame(destination, width, height);
        }
        destination.clear();
    }

    /** Test de fumée du backend natif (Phase 0–1) : pipeline Vulkan compilé puis détruit. */
    private static String nativeSmokeTest() {
        VulkanContext current = context;
        if (current == null) {
            return "aucun contexte Vulkan, test ignoré";
        }
        try {
            return NativePipelines.smokeTest(current);
        } catch (Throwable error) {
            return "pipeline natif indisponible : " + describe(error);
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
            } else if (composeMode.requestsComposition(renderScale() < 0.99f, irisShadersActive())) {
                float renderScale = renderScale();
                boolean upscale = renderScale < 0.99f;
                if (!composeMode.composes(upscale, irisShadersActive(), composeForced)) {
                    // Composition 1:1 = copie complète par frame sans aucun gain : on laisse
                    // le flip OpenGL natif (aucun coût FPS).
                    LOG.info("Rendu V3.2 : composition 1:1 sans effet ignorée : rendu OpenGL natif (aucun coût FPS)"
                            + " (-Dxalvulkan.compose.force=true pour la forcer)");
                } else {
                    activeMode = MODE_COMPOSE;
                    frameCompositor = FrameCompositor.create(context, swapchain, renderScale, renderSharpen());
                    LOG.info("Rendu V3.2 : " + frameCompositor.describe());
                    LOG.info("Rendu V3.2 : composition OpenGL → Vulkan active (flipFrame intercepté)");
                    if (composeMode.watchesIris()) {
                        LOG.info("Rendu V3.2 (" + composeMode.name().toLowerCase() + ") : "
                                + (upscale
                                ? "upscale demandé → composition"
                                : "shaderpack Iris actif → composition"));
                    }
                    if (upscale) {
                        upscaleActive = true;
                        resizeRequested = true;
                        LOG.info("Render scale x" + renderScale
                                + " : framebuffer GL réduit, upscale Vulkan actif");
                    }
                }
            } else if (frameDemo()) {
                activeMode = MODE_FRAME;
                frameStartNanos = System.nanoTime();
                if (nativeRequested()) {
                    nativePresenter = createNativePresenter(context, swapchain);
                    LOG.info("Natif (nativevk) : " + nativePresenter.describe());
                    LOG.info("Natif (nativevk) : boucle de présentation active (flipFrame intercepté,"
                            + (nativeSourceGame()
                            ? " frame du jeu lue en OpenGL puis blit Vulkan dans la même soumission)"
                            : " damier 64x64 défilant "
                            + NativeTexturedQuadPresenter.PATTERN_PIXELS_PER_SECOND
                            + " px/s via staging → image dans la même soumission)"));
                } else {
                    triangleRenderer = TriangleRenderer.create(context, swapchain);
                    LOG.info("Rendu V3.1 : " + triangleRenderer.describe());
                    LOG.info("Rendu V3.1 : boucle de présentation active (flipFrame intercepté)");
                }
            } else if (composeMode == ComposeMode.AUTO) {
                LOG.info("Rendu V3.2 (auto) : flip OpenGL natif"
                        + (irisShadersActive()
                        ? " (shaderpack Iris actif, composition 1:1 inutile : copie sans gain évitée)"
                        : " (aucune composition)"));
            } else if (composeMode == ComposeMode.AUTO_SHADERS) {
                LOG.info("Rendu V3.2 (auto-shaders) : aucun shaderpack Iris actif → flip OpenGL natif (aucune composition)");
            } else {
                LOG.info("Swapchain V2 : présentation de démonstration désactivée "
                        + "(-Dxalvulkan.demoSwapchain=true pour la vider, "
                        + "-Dxalvulkan.frame=true pour le triangle V3, "
                        + "-Dxalvulkan.compose=true + XALVULKAN_SCALE<1 pour la composition/upscale V3.2)");
            }
        } catch (Throwable error) {
            LOG.warn("Swapchain V2 indisponible : " + describe(error));
            if (String.valueOf(error.getMessage()).contains("NATIVE_WINDOW_IN_USE")) {
                LOG.warn("Swapchain V2 : la fenêtre est déjà détenue par une autre API"
                        + " (plein écran exclusif OpenGL ou swapchain DXGI précédente) —"
                        + " la démo native redémarre d'elle-même une fois la fenêtre libérée"
                        + " (passer en mode fenêtré, Alt+Entrée, si le blocage persiste)");
            }
        }
    }

    /**
     * La présentation d'une image mauve de démonstration (V2) recouvre la
     * fenêtre du jeu (même HWND que le contexte OpenGL) : elle n'a donc lieu
     * que sur demande explicite.
     */
    private static boolean demoSwapchain() {
        return DEMO_SWAPCHAIN;
    }

    /** Rendu d'un triangle Vulkan (V3) à la place de l'image du jeu, sur demande explicite. */
    private static boolean frameDemo() {
        return FRAME_DEMO;
    }

    /** État courant des shaders Iris (config/iris.properties), relu à chaque sondage. */
    private static boolean irisShadersActive() {
        Path file = irisConfigFile;
        return file != null && IrisState.installed() && IrisState.shadersActive(file);
    }

    /** Empreinte (mtime + taille) de iris.properties, -1 si illisible. */
    private static long irisFileStamp() {
        Path file = irisConfigFile;
        if (file == null) {
            return -1L;
        }
        try {
            return Files.getLastModifiedTime(file).toMillis() * 31L + Files.size(file);
        } catch (IOException | RuntimeException error) {
            return -1L;
        }
    }

    /**
     * Bascule à chaud (mode auto) : active ou coupe la composition selon l'état des
     * shaderpacks Iris. Sondage toutes les 100 ms, temporisation de 500 ms après le
     * dernier changement de iris.properties (Iris écrit puis recharge son pipeline)
     * et débounce de deux sondages avant d'agir.
     */
    private static void maybeToggleComposition() {
        if (!autoToggleArmed || context == null || windowHandle == 0L) {
            return;
        }
        long now = System.nanoTime();
        if (now < irisNextPollNanos) {
            return;
        }
        irisNextPollNanos = now + IRIS_POLL_NANOS;
        long stamp = irisFileStamp();
        if (stamp != irisFileStamp) {
            irisFileStamp = stamp;
            irisFileChangedNanos = now;
        }
        if (now - irisFileChangedNanos < IRIS_SETTLE_NANOS) {
            irisCandidatePolls = 0;
            return;
        }
        boolean active = irisShadersActive();
        if (active == irisCandidate) {
            irisCandidatePolls++;
        } else {
            irisCandidate = active;
            irisCandidatePolls = 1;
        }
        if (irisCandidatePolls < IRIS_DEBOUNCE_POLLS) {
            return;
        }
        boolean desired = renderScale() < 0.99f
                || (composeMode == ComposeMode.AUTO_SHADERS && irisCandidate);
        if (desired == (frameCompositor != null)) {
            return;
        }
        if (desired) {
            enableCompositionHot();
        } else {
            disableCompositionHot();
        }
    }

    private static void enableCompositionHot() {
        long started = System.nanoTime();
        try {
            if (surface == null) {
                surface = VkSurface.create(context, windowHandle);
                LOG.info("Surface Vulkan V2 : " + surface.description());
            }
            if (swapchain == null) {
                swapchain = Swapchain.create(context, surface, gameVsync);
                LOG.info("Swapchain V2 : " + swapchain.describe());
            }
            float scale = renderScale();
            FrameCompositor created = FrameCompositor.create(context, swapchain, scale, renderSharpen());
            frameCompositor = created;
            activeMode = MODE_COMPOSE;
            if (scale < 0.99f) {
                upscaleActive = true;
                resizeRequested = true;
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            LOG.info("Rendu V3.2 (auto) : composition activée à chaud ("
                    + elapsedMs + " ms)");
            LOG.info("Rendu V3.2 : " + created.describe());
        } catch (Throwable error) {
            frameCompositor = null;
            LOG.warn("Rendu V3.2 (auto) : activation de la composition impossible : " + describe(error));
        }
    }

    private static void disableCompositionHot() {
        long started = System.nanoTime();
        FrameCompositor current = frameCompositor;
        frameCompositor = null;
        activeMode = "";
        if (upscaleActive) {
            upscaleActive = false;
            resizeRequested = true;
        }
        VulkanContext currentContext = context;
        if (currentContext != null) {
            try {
                currentContext.waitIdle();
            } catch (Throwable error) {
                LOG.warn("Rendu V3.2 (auto) : attente du device : " + describe(error));
            }
        }
        if (current != null) {
            try {
                current.close();
            } catch (Throwable error) {
                LOG.warn("Rendu V3.2 (auto) : libération du compositeur : " + describe(error));
            }
        }
        // La swapchain DXGI garde la main sur le HWND après avoir présenté : détruite avec
        // la surface, elle rend l'affichage au flip OpenGL (recréées à la prochaine activation).
        try {
            if (swapchain != null) {
                swapchain.close();
                swapchain = null;
            }
            if (surface != null) {
                surface.close();
                surface = null;
            }
        } catch (Throwable error) {
            LOG.warn("Rendu V3.2 (auto) : libération de la swapchain : " + describe(error));
        }
        nativeFrames = 0L;
        nativeWindowStart = 0L;
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        LOG.info("Rendu V3.2 (auto) : composition coupée, flip OpenGL natif ("
                + elapsedMs + " ms)");
    }

    /** Compteur de cadence en flip OpenGL natif (aucune composition) : une ligne / 600 frames. */
    private static void recordNativeFrame() {
        long count = ++nativeFrames;
        long now = System.nanoTime();
        if (count % 600 == 1) {
            nativeWindowStart = now;
        } else if (count % 600 == 0) {
            double seconds = (now - nativeWindowStart) / 1_000_000_000.0;
            double msPerFrame = seconds * 1000.0 / 600.0;
            long fps = seconds > 0 ? Math.round(600 / seconds) : 0;
            LOG.info(String.format(java.util.Locale.ROOT,
                    "Rendu OpenGL natif : %d frames, %d FPS (%.2f ms/frame)", count, fps, msPerFrame));
        }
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
        if (BlazeBridge.present()) {
            return true;
        }
        maybeRetryNativeSwapchain();
        maybeResize();
        maybeToggleComposition();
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
            NativeTexturedQuadPresenter presenter = nativePresenter;
            if (presenter != null) {
                try {
                    long count = ++frameCount;
                    long now = System.nanoTime();
                    ByteBuffer frameBuffer = nativeFrameBuffer;
                    int phase = 0;
                    if (frameBuffer != null && nativeSourceGame()) {
                        // Attendre la fin du blit précédent AVANT d'écrire dans le staging mappé :
                        // sinon la lecture GL écrase les pixels encore lus par le GPU.
                        presenter.awaitPreviousSubmit();
                        readNativeFrame(frameBuffer, presenter.textureWidth(), presenter.textureHeight());
                        presenter.renderAndPresentStaged();
                    } else {
                        phase = NativeTexturedQuadPresenter.patternPhase(now - frameStartNanos);
                        demoRecentPhases[demoPhaseCursor++ & 3] = phase;
                        presenter.renderAndPresent(NativeTexturedQuadPresenter.patternForPhase(phase));
                    }
                    if (count == 1L) {
                        LOG.info("Natif (nativevk) : première frame présentée (phase " + phase + "/"
                                + NativeTexturedQuadPresenter.PATTERN_PHASES + ")");
                    }
                    if (demoWindowStartNanos == 0L) {
                        demoWindowStartNanos = now;
                    }
                    demoWindowFrames++;
                    if (now - demoWindowStartNanos >= DEMO_REPORT_NANOS) {
                        double window = (now - demoWindowStartNanos) / 1_000_000_000.0;
                        long fps = window > 0 ? Math.round(demoWindowFrames / window) : 0;
                        double elapsed = (now - frameStartNanos) / 1_000_000_000.0;
                        LOG.info(String.format(java.util.Locale.ROOT,
                                "Natif (nativevk) : %d frames, %d FPS, t=%.3f s,"
                                        + " acquire %.2f ms, présent %.2f ms, frame %.2f ms, source %s%s",
                                count, fps, elapsed,
                                presenter.acquireNanos() / 1_000_000.0,
                                presenter.presentNanos() / 1_000_000.0,
                                presenter.frameNanos() / 1_000_000.0, presenter.source(),
                                nativeSourceGame()
                                        ? ""
                                        : String.format(java.util.Locale.ROOT,
                                        ", phase %d/%d, phases des 4 dernières frames %d,%d,%d,%d",
                                        phase, NativeTexturedQuadPresenter.PATTERN_PHASES,
                                        demoRecentPhases[demoPhaseCursor & 3],
                                        demoRecentPhases[(demoPhaseCursor + 1) & 3],
                                        demoRecentPhases[(demoPhaseCursor + 2) & 3],
                                        demoRecentPhases[(demoPhaseCursor + 3) & 3])));
                        demoWindowStartNanos = now;
                        demoWindowFrames = 0;
                    }
                    return true;
                } catch (Throwable error) {
                    LOG.warn("Natif (nativevk) interrompu : " + describe(error));
                    nativePresenter = null;
                    return false;
                }
            }
            recordNativeFrame();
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

    /**
     * Détecte un changement de taille de fenêtre et recrée swapchain + renderer. Le sondage
     * GLFW (appel JNI) n'a lieu qu'une frame sur {@value #RESIZE_POLL_FRAMES} : à 800+ FPS
     * cela retire ~1 appel natif par frame du hook de présentation, sans retard perceptible
     * (16 frames ≈ 20 ms à 800 FPS, 1 frame au pire si le FPS s'effondre).
     */
    private static void maybeResize() {
        long window = windowHandle;
        if (window == 0L) {
            return;
        }
        try {
            if (RESIZE_TEST && frameCount == 300) {
                LOG.info("Test de redimensionnement : 1024x600");
                GLFW.glfwSetWindowSize(window, 1024, 600);
            }
            if (frameCount % RESIZE_POLL_FRAMES != 0) {
                return;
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
        if (currentContext == null || surface == null) {
            return;
        }
        String mode = activeMode;
        try {
            currentContext.waitIdle();
            BlazeBridge.beforeSwapchainClose();
            if (frameCompositor != null) {
                frameCompositor.close();
                frameCompositor = null;
            }
            if (triangleRenderer != null) {
                triangleRenderer.close();
                triangleRenderer = null;
            }
            if (nativePresenter != null) {
                nativePresenter.close();
                nativePresenter = null;
            }
            releaseNativeFrame();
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
                if (nativeRequested()) {
                    nativePresenter = createNativePresenter(currentContext, swapchain);
                    LOG.info("Natif (nativevk) : " + nativePresenter.describe());
                } else {
                    triangleRenderer = TriangleRenderer.create(currentContext, swapchain);
                    LOG.info("Rendu V3.1 : " + triangleRenderer.describe());
                }
            }
        } catch (Throwable error) {
            LOG.warn("Redimensionnement impossible : " + describe(error));
        }
    }

    private static boolean resizeTest() {
        return RESIZE_TEST;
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

    /** Swapchain Vulkan courante (utilisée par le backend Blaze3D pour présenter). */
    public static Swapchain vulkanSwapchain() {
        return swapchain;
    }

    /** Handle GLFW de la fenêtre du jeu. */
    public static long glfwWindowHandle() {
        return windowHandle;
    }

    /** Recrée la swapchain à la taille demandée (redimensionnement du backend Blaze3D). */
    public static void rebuildSwapchain(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        recreateForSize(width, height);
    }

    /** Avant recreation du device logique (device perdu) : libere la swapchain sur l'ancien device (sinon fenetre native encore occupee). */
    public static void dropSwapchainForDeviceLost() {
        Swapchain current = swapchain;
        swapchain = null;
        frameCompositor = null;
        triangleRenderer = null;
        nativePresenter = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable ignored) {
            }
        }
    }
   public static VulkanContext context() {
        return context;
    }

    public static Swapchain swapchain() {
        return swapchain;
    }
}
