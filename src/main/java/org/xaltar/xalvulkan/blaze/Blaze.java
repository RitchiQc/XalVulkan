package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.DynamicUniforms;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.XalVulkan;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * Runtime du backend Vulkan natif Blaze3D. Active par {@code -Dxalvulkan.blaze=vulkan} (ou
 * {@code auto} : OpenGL si un shaderpack Iris est actif au demarrage). L'installation se fait
 * dans {@code RenderSystem.initRenderer} via le mixin {@code RenderSystemInitMixin}, donc avant
 * toute creation de ressource GPU. Toute erreur rebascule sur le {@code GlDevice} sans crash.
 */
public final class Blaze {
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    private static final String MODE = detectMode();
    public static final boolean REQUESTED = MODE != null;
    public static final boolean AUTO = "auto".equals(MODE);
    /** -Dxalvulkan.blaze.force : ignore les garde-fous (test des renderers en cours de portage). */
    private static final boolean FORCE_GUARD = System.getProperty("xalvulkan.blaze.force") != null;

    private static volatile VkBlazeEncoder encoder;
    private static Field deviceField;
    private static GpuDevice glDevice;
    private static VkBlazeDevice vkDevice;
    private static boolean tried;
    private static boolean active;
    private static boolean failed;
    private static boolean presented;
    private static boolean resizePending;
    private static volatile String lastStep = "demarrage";

    static {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                String safe = thread.getName().replaceAll("[^A-Za-z0-9]", "_");
                java.io.StringWriter sw = new java.io.StringWriter();
                sw.append("thread=").append(thread.getName()).append(" etape=").append(lastStep)
                        .append(System.lineSeparator());
                error.printStackTrace(new java.io.PrintWriter(sw));
                java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),
                        "xal-uncaught-" + safe + ".txt"), sw.toString());
            } catch (Throwable ignored) {
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            dumpDiagnostics("arret");
            flushTrace();
            System.out.println("[XalVulkan] Blaze3D derniere etape avant arret : " + lastStep);
        }, "xalvulkan-blaze-trace"));
    }

    private static final java.nio.file.Path TRACE_FILE = java.nio.file.Path.of("xalvulkan-blaze.log");
    private static final boolean TRACE_ENABLED = System.getenv("XALVULKAN_BLAZE_TRACE") != null;
    private static final StringBuilder TRACE_BUFFER = new StringBuilder(1 << 16);
    private static int tracePending;
    private static final java.util.ArrayDeque<String> STEP_RING = new java.util.ArrayDeque<>();

    private static synchronized void recordStep(String message) {
        STEP_RING.addLast((System.currentTimeMillis() % 3600000L) + " " + message);
        while (STEP_RING.size() > 80) {
            STEP_RING.removeFirst();
        }
    }

    /** Ecrit l'etat au moment de l'arret (derniere etape, anneau des etapes, piles de tous les threads). */
    static synchronized void dumpDiagnostics(String reason) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("=== ").append(reason).append(" : ").append(lastStep).append(System.lineSeparator());
        if (STEP_RING != null) {
            for (String entry : STEP_RING) {
                sb.append("  ").append(entry).append(System.lineSeparator());
            }
        }
        sb.append("--- threads ---").append(System.lineSeparator());
        try {
            for (java.util.Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                Thread thread = entry.getKey();
                sb.append('"').append(thread.getName()).append("\" ").append(thread.getState())
                        .append(System.lineSeparator());
                for (StackTraceElement element : entry.getValue()) {
                    sb.append("    at ").append(element).append(System.lineSeparator());
                }
                if (sb.length() > 300000) {
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            java.nio.file.Files.writeString(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir"), "xal-shutdown.txt"), sb.toString());
        } catch (Exception ignored) {
        }
    }

    /** Trace une erreur du backend (meme si elle est ensuite relancee) dans %TEMP%\xal-fail.txt. */
    static void logFailure(String context, Throwable error) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            sw.append("=== ").append(context).append(" (thread ").append(Thread.currentThread().getName())
                    .append(", etape ").append(lastStep).append(')').append(System.lineSeparator());
            error.printStackTrace(new java.io.PrintWriter(sw));
            System.err.println("[XalVulkan] echec " + context + " : " + error);
            error.printStackTrace();
            java.nio.file.Files.writeString(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir"), "xal-fail.txt"), sw.toString(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    private static synchronized void append(String message) {
        try {
            TRACE_BUFFER.append(message).append(System.lineSeparator());
            if (++tracePending >= 128) {
                flushTrace();
            }
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void flushTrace() {
        try {
            if (TRACE_BUFFER.length() == 0) {
                return;
            }
            java.nio.file.Files.writeString(TRACE_FILE, TRACE_BUFFER.toString(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            TRACE_BUFFER.setLength(0);
            tracePending = 0;
        } catch (Throwable ignored) {
        }
    }

    static boolean traceEnabled() {
        return TRACE_ENABLED;
    }

    public static void trace(String message) {
        lastStep = message;
        recordStep(message);
        if (TRACE_ENABLED) {
            append(message);
        }
    }

    static void step(String value) {
        trace(value);
    }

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
        if (normalized.equals("true") || normalized.equals("on") || normalized.equals("1")
                || normalized.equals("vulkan") || normalized.equals("force")
                || normalized.equals("forced") || normalized.equals("always")) {
            return "vulkan";
        }
        return null;
    }

    /**
     * Appelee par le mixin {@code RenderSystem.initRenderer} (TAIL, thread de rendu) : prepare le
     * device Vulkan avant la creation de toute ressource GPU. Vrai si DEVICE doit etre remplace
     * par {@link #vkDevice()}.
     */
    public static boolean beginInstall(ShaderSource source, GpuDevice current) {
        if (!REQUESTED || tried) {
            return false;
        }
        tried = true;
        try {
            deviceField = findDeviceField();
            if (deviceField == null) {
                throw new IllegalStateException("champ DEVICE introuvable dans RenderSystem");
            }
            if (current == null) {
                throw new IllegalStateException("device OpenGL absent");
            }
            glDevice = current;
            BlazeShaders.source(source);
            java.util.List<String> blockers = blockingMods();
            if (!blockers.isEmpty()) {
                if (AUTO && !FORCE_GUARD) {
                    LOG.info("Blaze3D Vulkan (auto) : mods OpenGL-only charges " + blockers + ", OpenGL au demarrage");
                    return false;
                }
                LOG.warn("Blaze3D Vulkan force avec mods OpenGL-only " + blockers + " : terrain GL, crash attendu");
            }
            if (AUTO && org.xaltar.xalvulkan.IrisState.installed()
                    && org.xaltar.xalvulkan.IrisState.active()) {
                LOG.info("Blaze3D Vulkan (auto) : shaderpack Iris actif, OpenGL au demarrage");
                return false;
            }
            vkDevice = VkBlazeDevice.create();
            return true;
        } catch (Throwable error) {
            failed = true;
            LOG.warn("Blaze3D Vulkan indisponible, repli OpenGL : " + error);
            return false;
        }
    }

    /** Mods dont le renderer de terrain est OpenGL-only en 1.21.x (Sodium 0.8.x, Voxy) : bloquants en mode auto. */
    private static java.util.List<String> blockingMods() {
        java.util.List<String> mods = new java.util.ArrayList<>();
        for (String id : new String[]{"sodium", "voxy"}) {
            try {
                if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded(id)) {
                    mods.add(id);
                }
            } catch (Throwable unavailable) {
            }
        }
        return mods;
    }

    /** Device Vulkan a installer dans {@code RenderSystem.DEVICE}. */
    public static GpuDevice vkDevice() {
        return vkDevice;
    }

    /**
     * Appele juste apres la bascule de DEVICE : re-heberge les ressources persistantes creees
     * par initRenderer sur l'ancien device (UBO statiques, DynamicUniforms, samplers).
     */
    public static void afterInstall() {
        try {
            rehomeRenderSystemState();
            if (RenderSystem.getSamplerCache() != null) {
                RenderSystem.getSamplerCache().initialize();
            }
        } catch (Throwable error) {
            fail(error);
            return;
        }
        active = true;
        LOG.info("Blaze3D Vulkan : backend natif actif (" + vkDevice.getImplementationInformation() + ")");
    }

    private static void rehomeRenderSystemState() throws Exception {
        for (Field field : RenderSystem.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers())) {
                continue;
            }
            if (field.getType() == GpuBufferSlice.class) {
                field.setAccessible(true);
                if (field.get(null) instanceof GpuBufferSlice slice) {
                    GpuBuffer buffer = slice.buffer();
                    if (buffer != null && !(buffer instanceof BlazeResources.BlazeBuffer)) {
                        GpuBuffer fresh = RenderSystem.getDevice().createBuffer(() -> "XalVulkan RenderSystem UBO",
                                buffer.usage(), buffer.size());
                        field.set(null, fresh.slice(slice.offset(), slice.length()));
                    }
                }
            } else if (field.getType() == DynamicUniforms.class) {
                field.setAccessible(true);
                field.set(null, new DynamicUniforms());
            }
        }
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

    /** Hook appele a chaque flip : vrai si Vulkan a presente la frame. */
    public static boolean presentHook() {
        return REQUESTED && consumePresented();
    }

    /** Hook appele au tick : vrai si les cibles doivent etre recreees. */
    public static boolean resizeHook() {
        return REQUESTED && consumeResize();
    }

    /** Hook appele par XalVulkan juste avant de detruire la swapchain (resize) : vide la frame et libere nos caches lies. */
    public static void beforeSwapchainCloseHook() {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.beforeSwapchainClose();
        }
    }

    /** Entree dans le journal circulaire de diagnostic (commandes structurelles). */
    static void ring(String entry) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.ring(entry);
        }
    }

    /** Une image vient d'etre creee : son layout memori repart d'UNDEFINED (handle recycle par le driver). */
    static void resetLayout(long handle) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.resetLayout(handle);
        }
    }

    /** Un buffer vient d'etre detruit : libere sa vue texel eventuelle. */
    static void forgetBuffer(long buffer) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.forgetBuffer(buffer);
        }
    }

    /** Purge les caches de descriptor sets (texture/sampler/buffer detruit : handles recyclables). */
    static void invalidateDescriptors() {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.invalidateDescriptors();
        }
    }

    /** Derniere etape enregistree par le backend (diagnostic). */
    public static String lastStep() {
        return lastStep;
    }

    public static boolean active() {
        return active;
    }

    public static boolean failed() {
        return failed;
    }

    /** Le backend a presente la frame : annuler le flip OpenGL. */
    public static void markPresented() {
        presented = true;
    }

    /** Consomme par {@code XalVulkan.presentFrame}. */
    public static boolean consumePresented() {
        boolean value = presented && active;
        presented = false;
        return value;
    }

    /** Consomme par le mixin Minecraft : reconstruction des cibles apres bascule. */
    public static boolean consumeResize() {
        boolean value = resizePending;
        resizePending = false;
        return value;
    }

    private static int recoveryCount;
    private static long recoveryWindowStart;

    /** Ecrit le detail d'un echec dans %TEMP%/xal-fail.txt (sans lever). */
    private static void writeFailure(Throwable error) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            sw.append("thread=").append(Thread.currentThread().getName())
                    .append(", etape=").append(lastStep).append(System.lineSeparator());
            error.printStackTrace(new java.io.PrintWriter(sw));
            java.nio.file.Files.writeString(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir"), "xal-fail.txt"), sw.toString(),
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {
        }
    }

    /**
     * Erreur fatale du backend. Avant activation (installation) : repli OpenGL historique. En cours de partie :
     * jamais de repli OpenGL (le jeu tient des references vers des ressources Vulkan -> ClassCastException) ;
     * on recree le device logique Vulkan et on re-lie les ressources vivantes, ou a defaut on arrete proprement.
     */
    public static void fail(Throwable error) {
        if (failed) {
            trace("fail (deja en echec) : " + error);
            return;
        }
        if (!active) {
            failed = true;
            LOG.warn("Blaze3D Vulkan interrompu avant activation, retour OpenGL : " + error);
            writeFailure(error);
            append("FAIL (avant activation) " + error);
            flushTrace();
            restoreGl();
            try {
                rehomeRenderSystemState();
                if (RenderSystem.getSamplerCache() != null) {
                    RenderSystem.getSamplerCache().initialize();
                }
            } catch (Throwable rehomeError) {
                LOG.warn("Blaze3D Vulkan : re-hebergement OpenGL impossible : " + rehomeError);
            }
            return;
        }
        failed = true;
        active = false;
        boolean deviceLost = BlazeResources.isDeviceLost(error);
        LOG.warn("Blaze3D Vulkan : echec en cours de partie (" + (deviceLost ? "device perdu" : "erreur")
                + "), recuperation Vulkan : " + error);
        writeFailure(error);
        append("FAIL " + error);
        StackTraceElement[] frames = error.getStackTrace();
        for (int i = 0; i < frames.length && i < 8; i++) {
            append("  at " + frames[i]);
        }
        VkBlazeEncoder currentEncoder = encoder;
        if (currentEncoder != null) {
            try {
                currentEncoder.dumpRing("echec en cours de partie : " + error);
            } catch (Throwable ignored) {
            }
        }
        long now = System.currentTimeMillis();
        if (recoveryWindowStart == 0L || now - recoveryWindowStart > 120_000L) {
            recoveryWindowStart = now;
            recoveryCount = 0;
        }
        recoveryCount++;
        boolean recovered = false;
        if (recoveryCount <= 3) {
            try {
                recoverVulkanDevice();
                recovered = true;
            } catch (Throwable fatal) {
                LOG.warn("Blaze3D Vulkan : recuperation du device impossible : " + fatal);
                append("RECOVERY FAIL " + fatal);
                writeFailure(fatal);
            }
        } else {
            LOG.warn("Blaze3D Vulkan : trop d'echecs (" + recoveryCount + " en 2 min), arret du client");
        }
        if (recovered) {
            failed = false;
            active = true;
            presented = true;
            LOG.warn("Blaze3D Vulkan : device Vulkan recree, rendu repris (reload des ressources GPU demande)");
            flushTrace();
            return;
        }
        dumpDiagnostics("arret apres echec fatal");
        flushTrace();
        System.exit(1);
    }

    /** Recree le device Vulkan et re-lie toutes les ressources vivantes (images, vues, buffers, samplers). */
    private static void recoverVulkanDevice() {
        VkBlazeEncoder currentEncoder = encoder;
        if (currentEncoder == null) {
            throw new IllegalStateException("encodeur Blaze3D absent");
        }
        org.xaltar.xalvulkan.vk.VulkanContext context = XalVulkan.context();
        if (context == null) {
            throw new IllegalStateException("contexte Vulkan absent");
        }
        currentEncoder.dropPresenterForDeviceLost();
        XalVulkan.dropSwapchainForDeviceLost();
        context.recreateDevice();
        currentEncoder.resetForNewDevice();
        BlazePipelines.clear();
        try {
            SodiumVkTerrains.resetForDeviceLost();
        } catch (Throwable ignored) {
        }
        BlazeTextures.recreateAll(context);
        BlazeResources.recreateAll(context);
        BlazeSampler.recreateAll(context);
        int width = 0;
        int height = 0;
        long window = XalVulkan.glfwWindowHandle();
        if (window != 0L) {
            try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
                java.nio.IntBuffer w = stack.mallocInt(1);
                java.nio.IntBuffer h = stack.mallocInt(1);
                org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(window, w, h);
                width = w.get(0);
                height = h.get(0);
            }
        }
        if (width > 0 && height > 0) {
            XalVulkan.rebuildSwapchain(width, height);
            if (XalVulkan.vulkanSwapchain() == null) {
                throw new IllegalStateException("swapchain non recreee apres recreation du device");
            }
        }
        resizePending = true;
        try {
            net.minecraft.client.Minecraft minecraft = net.minecraft.client.Minecraft.getInstance();
            if (minecraft != null) {
                minecraft.execute(() -> {
                    try {
                        minecraft.reloadResourcePacks();
                    } catch (Throwable reloadError) {
                        LOG.warn("Blaze3D Vulkan : reload des ressources impossible : " + reloadError);
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }
    private static void restoreGl() {
        if (deviceField == null || glDevice == null) {
            return;
        }
        try {
            trace("restoreGl : DEVICE = " + glDevice);
            deviceField.set(null, glDevice);
        } catch (Throwable error) {
            LOG.warn("Blaze3D Vulkan : restauration OpenGL impossible : " + error);
        }
    }

    static VkBlazeEncoder encoder() {
        return encoder;
    }

    static void encoder(VkBlazeEncoder value) {
        encoder = value;
    }

    /** Destruction Vulkan differee si un command buffer est en cours (evite de detruire un objet reference). */
    static void destroyLater(Runnable action) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.destroyOrDefer(action);
            return;
        }
        action.run();
    }

    /** Une image detruite : retire et detruit ses framebuffers/vues d'attachment (cleanup differe, thread de rendu). */
    static void forget(long handle) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.forget(handle);
        }
    }

    /** Sampler detruit : purge les caches de sets et detruit le handle apres attente GPU (differe). */
    static void destroySampler(long handle) {
        VkBlazeEncoder current = encoder;
        if (current != null) {
            current.destroySampler(handle);
            return;
        }
        VulkanContext context = context();
        if (context != null) {
            org.lwjgl.vulkan.VK10.vkDestroySampler(context.device(), handle, null);
        }
    }

    static VulkanContext context() {
        return XalVulkan.context();
    }
}
