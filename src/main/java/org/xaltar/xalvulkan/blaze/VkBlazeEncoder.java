package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.*;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.*;
import com.mojang.blaze3d.textures.*;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.*;
import java.util.function.Supplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Encodeur Blaze3D Vulkan : un command buffer primaire par frame, soumis a presentTexture (swapchain XalVulkan). Layouts suivis par image, cache render passes / framebuffers / sets, uploads staging, mipmaps, copies, captures. */
final class VkBlazeEncoder implements CommandEncoder {
    /** Presentation asynchrone (thread dedie "xalvulkan-present") : acquire/submit/present hors thread de rendu. */
    static final boolean PRESENT_THREAD = presentThreadEnabled();
    /** Trace ciblee du bake GUI (atlas UI items) : XALVULKAN_BLAZE_GTRACE=1. */
    static final boolean GTRACE = System.getenv("XALVULKAN_BLAZE_GTRACE") != null;
    /** Serialise les acces hote a la queue (soumissions du jeu et du thread de presentation). */
    static final Object QUEUE_LOCK = new Object();
    /** Anneau de diagnostic (xal-blaze-ring.txt en cas de device lost) : chaines construites seulement si actif. */
    static final boolean RING_ENABLED = true;

    private static boolean presentThreadEnabled() {
        String value = System.getProperty("xalvulkan.blaze.presentThread");
        if (value == null) {
            value = System.getenv("XALVULKAN_BLAZE_PRESENTTHREAD");
        }
        if (value == null) {
            return true;
        }
        String trimmed = value.trim();
        return !(trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("no") || trimmed.equals("0"));
    }

    static void profAcquire(long ns) {
        Prof.addAcquire(ns);
    }

    static void profSubmit(long ns) {
        Prof.addSubmit(ns);
    }

    static void profPresentKhr(long ns) {
        Prof.addPresentKhr(ns);
    }

    static void profPresentThread(long ns) {
        Prof.addPresentThread(ns);
    }

    static final boolean SUBMIT_EACH = System.getenv("XALVULKAN_BLAZE_SUBMIT_EACH") != null;
    private static final boolean NO_PASS = System.getenv("XALVULKAN_BLAZE_NOPASS") != null;
    private static final boolean NO_LOAD = System.getenv("XALVULKAN_BLAZE_NOLOAD") != null;
    /** Verifie la vivacite des handles (render pass / attachments / framebuffers) avant le driver (-Dxalvulkan.blaze.handlecheck). */
    private static final boolean HANDLE_CHECK = System.getProperty("xalvulkan.blaze.handlecheck") != null
            || System.getenv("XALVULKAN_BLAZE_HANDLECHECK") != null;
    /** Timestamps GPU par render pass (-Dxalvulkan.blaze.gputime=1 ou XALVULKAN_BLAZE_GPUTIME=1) -> %TEMP%/xal-gputime.txt. */
    static final boolean GPU_TIME = gpuTimeEnabled();
    private static boolean gpuTimeEnabled() {
        String value = System.getProperty("xalvulkan.blaze.gputime");
        if (value == null) {
            value = System.getenv("XALVULKAN_BLAZE_GPUTIME");
        }
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return !(trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("no") || trimmed.equals("0"));
    }
    private static final int GPU_MAX_PASSES = 48;
    private static final int BATCH_LIMIT = batchLimit();

    private static int batchLimit() {
        String value = System.getenv("XALVULKAN_BLAZE_BATCH");
        try {
            return value == null ? 256 : Math.max(1, Integer.parseInt(value.trim()));
        } catch (NumberFormatException error) {
            return 256;
        }
    }
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private static final int PASS_BATCH = passBatch();

    /** Nombre de render passes accumulees avant une soumission + attente synchrone (garde-fou des frames de bake d'atlas). */
    private static final int DEFAULT_PASS_BATCH = 512;

    /** -Dxalvulkan.blaze.passbatch=N (prioritaire) ou XALVULKAN_BLAZE_PASSBATCH : 512 par defaut (une frame de jeu en compte ~74). */
    private static int passBatch() {
        String value = System.getProperty("xalvulkan.blaze.passbatch");
        if (value == null) {
            value = System.getenv("XALVULKAN_BLAZE_PASSBATCH");
        }
        try {
            return value == null ? DEFAULT_PASS_BATCH : Math.max(1, Integer.parseInt(value.trim()));
        } catch (NumberFormatException error) {
            return DEFAULT_PASS_BATCH;
        }
    }

    private int pendingPasses;
    /** A/B : force l'ancien chemin staging de writeToBuffer (copie GPU par ecriture). */
    private static final boolean STAGE_WRITE = System.getProperty("xalvulkan.blaze.stageuniform") != null
            || System.getenv("XALVULKAN_BLAZE_STAGEUNIFORM") != null;
    /** Taille max d'une ecriture directe ombree (au-dela : copie hote simple). */
    private static final int DIRECT_WRITE_MAX = 1024 * 1024;
    /** Copies de staging en attente de barriere (une seule barriere par lot au lieu d'une par copie). */
    private boolean stagingDirty;
    /** Frames Vulkan en vol (pipelining CPU/GPU) : chaque slot a son CB, son fence, son pool et ses arenes. */
    static final int SLOTS = slots();
    private static int slots() {
        String value = System.getProperty("xalvulkan.blaze.slots");
        if (value == null) {
            value = System.getenv("XALVULKAN_BLAZE_SLOTS");
        }
        if (value == null) {
            return 3;
        }
        try {
            return Math.max(2, Math.min(4, Integer.parseInt(value.trim())));
        } catch (NumberFormatException error) {
            return 3;
        }
    }
    private static final long SNAPSHOT_BYTES = 16L * 1024 * 1024;
    private static final long STAGING_BYTES = 16L * 1024 * 1024;
    private int setsThisFrame;

    /** Temps cumules par section (ns) : ecrits dans %TEMP%\xal-perf.txt toutes les 200 frames, puis remis a zero. */
    static final class Prof {
        static long shadowNs, shadowN, uniformNs, uniformN, setNs, setN, dynNs, dynN, drawNs, drawN;
        static long bindNs, bindN, setUniNs, setUniN, vbindNs, vbindN, writeNs, writeN, stagingN, frameNs, frameCount;
    static long vbindPreNs, vbindNativeNs, vbindDiagN;
        static long mapN, fenceN, fenceNs, passNs, passN;
        static long sumPasses, sumDraws, sumSets, sumSnaps;
        static long bufCreated, itemClosed, cleanupCalls, waitsOnDestroy;
        static long slotWaitNs, sodiumNs, sodiumN, frameMaxNs;
        static long waitCalls, swCopy, swPass, swUpload, swPool, sodiumMerges, doubleEndSkip;
        static long stageCopyOk, stageFailPass, stageFailArena, stageFailBounds;
        static long sodiumFills, sodiumReuses;
        static long slotOpenWaitNs, uploadWaitNs, uploadWaits, lockWaitNs, lockWaitN;
        static final long[] SODIUM_REGIONS = new long[3];
        static final long[] SODIUM_DRAWS = new long[3];
        static final long[] SODIUM_INDICES = new long[3];
        static long frameCpuNs, presentCallNs;
        static long asyncPresentNs;
        static long gpuTotalNs, gpuPassN;
        static final Map<String, Long> gpuLabelNs = new java.util.concurrent.ConcurrentHashMap<>();
        static final Map<String, Long> gpuLabelCount = new java.util.concurrent.ConcurrentHashMap<>();
        static void recordGpu(String label, long ns) {
            gpuTotalNs += ns;
            gpuPassN++;
            gpuLabelNs.merge(label, ns, Long::sum);
            gpuLabelCount.merge(label, 1L, Long::sum);
        }
        static String memInfo;
        static void reportSamples() {
            if (SAMPLE_COUNTS.isEmpty()) {
                return;
            }
            StringBuilder sb = new StringBuilder();
            SAMPLE_COUNTS.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(30)
                    .forEach(entry -> sb.append(entry.getValue()).append("  ").append(entry.getKey())
                            .append(System.lineSeparator()));
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-samples.txt"), sb.toString());
            } catch (Exception ignored) {
            }
            SAMPLE_COUNTS.clear();
        }
        static long submitNs, waitIdleNs, cleanupNs, acquireNs, khrNs, waitFenceNs, releaseNs, submitCount;

        static void reset() {
            shadowNs = shadowN = uniformNs = uniformN = setNs = setN = dynNs = dynN = drawNs = drawN = 0L;
            bindNs = bindN = setUniNs = setUniN = vbindNs = vbindN = writeNs = writeN = stagingN = 0L;
        vbindPreNs = vbindNativeNs = vbindDiagN = 0L;
            mapN = fenceN = fenceNs = 0L;
            passNs = passN = 0L;
            slotWaitNs = sodiumNs = sodiumN = frameMaxNs = 0L;
            slotOpenWaitNs = uploadWaitNs = uploadWaits = 0L;
            lockWaitNs = lockWaitN = 0L;
            waitCalls = swCopy = swPass = swUpload = swPool = sodiumMerges = doubleEndSkip = 0L;
            stageCopyOk = stageFailPass = stageFailArena = stageFailBounds = 0L;
            sodiumFills = sodiumReuses = 0L;
            java.util.Arrays.fill(SODIUM_REGIONS, 0L);
            java.util.Arrays.fill(SODIUM_DRAWS, 0L);
            java.util.Arrays.fill(SODIUM_INDICES, 0L);
            frameCpuNs = presentCallNs = asyncPresentNs = 0L;
            gpuTotalNs = gpuPassN = 0L;
            gpuLabelNs.clear();
            gpuLabelCount.clear();
            sumPasses = sumDraws = sumSets = sumSnaps = 0L;
            bufCreated = itemClosed = cleanupCalls = waitsOnDestroy = 0L;
            submitNs = waitIdleNs = cleanupNs = acquireNs = khrNs = waitFenceNs = releaseNs = 0L;
            submitCount = 0L;
            frameNs = 0L;
            frameCount = 0L;
        }

        private static String f(long ns, long n) {
            return String.valueOf(n == 0L ? 0L : Math.round(ns / 1000.0 / n));
        }

        static synchronized void addAcquire(long ns) {
            acquireNs += ns;
        }

        static synchronized void addSubmit(long ns) {
            submitNs += ns;
            submitCount++;
        }

        static synchronized void addPresentKhr(long ns) {
            khrNs += ns;
        }

        static synchronized void addPresentThread(long ns) {
            asyncPresentNs += ns;
        }

        static void report() {
            double fc = Math.max(1L, frameCount);
            StringBuilder sb = new StringBuilder(320);
            sb.append("frames=").append(frameCount).append(" slots=").append(SLOTS)
                    .append(" msFrame=").append(String.format(java.util.Locale.ROOT, "%.2f", frameNs / 1e6 / fc))
                    .append(" msMax=").append(Math.round(frameMaxNs / 1e6))
                    .append(" shadowUs=").append(f(shadowNs, frameCount)).append('x').append(shadowN / Math.max(1L, frameCount))
                    .append(" uniformUs=").append(f(uniformNs, uniformN)).append('x').append(uniformN / Math.max(1L, frameCount))
                    .append(" setUs=").append(f(setNs, setN)).append('x').append(setN / Math.max(1L, frameCount))
                    .append(" dynUs=").append(f(dynNs, dynN)).append('x').append(dynN / Math.max(1L, frameCount))
                    .append(" bindUs=").append(f(bindNs, bindN)).append('x').append(bindN / Math.max(1L, frameCount))
                    .append(" setUniUs=").append(f(setUniNs, setUniN)).append('x').append(setUniN / Math.max(1L, frameCount))
                    .append(" vbindUs=").append(f(vbindNs, vbindN)).append('x').append(vbindN / Math.max(1L, frameCount))
                    .append(" drawUs=").append(f(drawNs, drawN)).append('x').append(drawN / Math.max(1L, frameCount))
                    .append(" writeUs=").append(f(writeNs, writeN)).append('x').append(writeN / Math.max(1L, frameCount))
                    .append(" staging=").append(stagingN / Math.max(1L, frameCount))
                    .append(" stageCopy=").append(stageCopyOk).append('/').append(stageFailPass)
                    .append('/').append(stageFailArena).append('/').append(stageFailBounds)
                    .append(" sodCopy=").append(org.xaltar.xalvulkan.sodium.SodiumVkCommandList.copyCounters())
                    .append(" passUs=").append(f(passNs, passN)).append('x').append(passN / Math.max(1L, frameCount))
                    .append(" passes=").append(Math.round(sumPasses / fc)).append(" draws=").append(Math.round(sumDraws / fc))
                    .append(" sets=").append(Math.round(sumSets / fc)).append(" snaps=").append(Math.round(sumSnaps / fc))
                    .append(" submits=").append(Math.round(submitCount / fc))
                    .append(" bufCreated=").append(Math.round(bufCreated / fc))
                    .append(" closed=").append(Math.round(itemClosed / fc))
                    .append(" cleanups=").append(Math.round(cleanupCalls / fc))
                    .append(" waitDestroy=").append(Math.round(waitsOnDestroy / fc))
                    .append(" maps=").append(mapN / Math.max(1L, frameCount))
                    .append(" fenceUs=").append(f(fenceNs, Math.max(1L, fenceN))).append('x').append(fenceN / Math.max(1L, frameCount))
                    .append(" submitUs=").append(f(submitNs, Math.max(1L, submitCount)))
                    .append(" waitIdleUs=").append(f(waitIdleNs, Math.max(1L, submitCount)))
                    .append(" cleanupUs=").append(f(cleanupNs, frameCount))
                    .append(" acquireUs=").append(f(acquireNs, frameCount))
                    .append(" khrUs=").append(f(khrNs, frameCount))
                    .append(" waitFenceUs=").append(f(waitFenceNs, frameCount))
                    .append(" slotWaitUs=").append(f(slotWaitNs, frameCount))
                    .append(" slotOpenWaitUs=").append(f(slotOpenWaitNs, frameCount))
                    .append(" uploadWaitUs=").append(f(uploadWaitNs, frameCount))
                    .append(" uploadWaits=").append(Math.round(uploadWaits / fc))
                    .append(" lockWaitUs=").append(f(lockWaitNs, frameCount))
                    .append(" lockWaits=").append(Math.round(lockWaitN / fc))
                    .append(" deviceBuffers=").append(BlazeResources.deviceBuffersEnabled() ? 1 : 0)
                    .append(" sodiumUs=").append(f(sodiumNs, frameCount)).append('x').append(sodiumN / Math.max(1L, frameCount))
                    .append(" sodiumMerge=").append(Math.round(sodiumMerges / fc))
                    .append(" doubleEndSkip=").append(doubleEndSkip)
                    .append(" waitCalls=").append(String.format(java.util.Locale.ROOT, "%.1f", waitCalls / fc))
                    .append(" waitCopy=").append(swCopy).append(" waitPass=").append(swPass)
                    .append(" waitUp=").append(swUpload).append(" waitPool=").append(swPool)
                    .append(" releaseUs=").append(f(releaseNs, frameCount))
                    .append(" frameCpuUs=").append(f(frameCpuNs, frameCount))
                    .append(" presentCallUs=").append(f(presentCallNs, frameCount))
                    .append(" presentThreadUs=").append(f(asyncPresentNs, frameCount))
                    .append(" shadowTotUs=").append(f(shadowNs, frameCount))
                    .append(" uniformTotUs=").append(f(uniformNs, frameCount))
                    .append(" setTotUs=").append(f(setNs, frameCount))
                    .append(" dynTotUs=").append(f(dynNs, frameCount))
                    .append(" bindTotUs=").append(f(bindNs, frameCount))
                    .append(" setUniTotUs=").append(f(setUniNs, frameCount))
                    .append(" vbindTotUs=").append(f(vbindNs, frameCount))
                    .append(" drawTotUs=").append(f(drawNs, frameCount))
                    .append(" writeTotUs=").append(f(writeNs, frameCount))
                    .append(" passTotUs=").append(f(passNs, frameCount))
                    .append(" gpuUs=").append(f(gpuTotalNs, frameCount))
                    .append(" vbindPreUs=").append(f(vbindPreNs, Math.max(1L, vbindDiagN)))
                    .append(" vbindNativeUs=").append(f(vbindNativeNs, Math.max(1L, vbindDiagN)))
                    .append(" vbindDiagN=").append(vbindDiagN / Math.max(1L, frameCount))
                    .append(" mem=").append(memInfo == null ? "?" : memInfo);
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-perf.txt"), sb.toString());
            } catch (Exception ignored) {
            }
            if (SODIUM_REGIONS[0] + SODIUM_REGIONS[1] + SODIUM_REGIONS[2]
                    + SODIUM_INDICES[0] + SODIUM_INDICES[1] + SODIUM_INDICES[2] > 0L) {
                String[] names = {"solid", "cutout", "translucent"};
                StringBuilder sodium = new StringBuilder("window=").append(frameCount)
                        .append(" fills=").append(sodiumFills).append(" reuses=").append(sodiumReuses);
                for (int i = 0; i < 3; i++) {
                    sodium.append(' ').append(names[i]).append("Regions=")
                            .append(String.format(java.util.Locale.ROOT, "%.1f", SODIUM_REGIONS[i] / fc))
                            .append(' ').append(names[i]).append("Draws=")
                            .append(String.format(java.util.Locale.ROOT, "%.1f", SODIUM_DRAWS[i] / fc))
                            .append(' ').append(names[i]).append("Indices=")
                            .append(String.format(java.util.Locale.ROOT, "%.0f", SODIUM_INDICES[i] / fc));
                }
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(
                            System.getProperty("java.io.tmpdir"), "xal-sodiumperf.txt"),
                            sodium.toString());
                } catch (Exception ignored) {
                }
            }
            if (GPU_TIME || gpuTotalNs > 0L) {
                StringBuilder gpu = new StringBuilder("frames=").append(frameCount)
                        .append(" gpuUs=").append(f(gpuTotalNs, frameCount))
                    .append(" vbindPreUs=").append(f(vbindPreNs, Math.max(1L, vbindDiagN)))
                    .append(" vbindNativeUs=").append(f(vbindNativeNs, Math.max(1L, vbindDiagN)))
                    .append(" vbindDiagN=").append(vbindDiagN / Math.max(1L, frameCount))
                        .append(" passes=").append(Math.round(gpuPassN / fc))
                        .append(" C=clear D=profondeur")
                        .append(System.lineSeparator());
                gpuLabelNs.entrySet().stream()
                        .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                        .limit(25)
                        .forEach(entry -> gpu.append(String.format(java.util.Locale.ROOT,
                                "%6d us/frame  x%-4.1f  %s%n",
                                Math.round(entry.getValue() / fc / 1000.0),
                                gpuLabelCount.getOrDefault(entry.getKey(), 0L) / fc,
                                entry.getKey())));
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(
                            System.getProperty("java.io.tmpdir"), "xal-gputime.txt"), gpu.toString());
                } catch (Exception ignored) {
                }
            }
            reportSamples();
            reset();
        }
    }

    private static final boolean SAMPLES = System.getenv("XALVULKAN_BLAZE_SAMPLES") != null;
    static final Map<String, Integer> SAMPLE_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile Thread renderThread;
    private static volatile boolean samplerStarted;

    /** Echantillonnage 500 Hz de la pile du thread de rendu (XALVULKAN_BLAZE_SAMPLES=1) -> xal-samples.txt. */
    private static void startSampler() {
        if (!SAMPLES || samplerStarted) {
            return;
        }
        samplerStarted = true;
        Thread thread = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException interrupted) {
                    return;
                }
                Thread target = renderThread;
                if (target == null) {
                    continue;
                }
                StackTraceElement[] stack = target.getStackTrace();
                StringBuilder sb = new StringBuilder(160);
                int depth = 0;
                for (StackTraceElement element : stack) {
                    String cls = element.getClassName();
                    if (cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.")) {
                        continue;
                    }
                    if (depth > 0) {
                        sb.append(" <- ");
                    }
                    sb.append(cls).append('.').append(element.getMethodName()).append(':').append(element.getLineNumber());
                    if (++depth >= 6) {
                        break;
                    }
                }
                if (depth > 0) {
                    SAMPLE_COUNTS.merge(sb.toString(), 1, Integer::sum);
                }
            }
        }, "xalvulkan-sampler");
        thread.setDaemon(true);
        thread.start();
    }

    private int drawsThisFrame;
    private int passesThisFrame;
    private int snapshotsThisFrame;

    void countDraw() {
        drawsThisFrame++;
        Prof.sumDraws++;
    }

    void countPass() {
        passesThisFrame++;
        Prof.sumPasses++;
    }
    private int passCount;
    private int guiDescTrace;
    private int presentTrace;
    private int writeTrace;
    private int usageTrace;
    private int traceUploads;
    private int mipTrace;
    private int uploadCount;
    private int presentCount;
    private final VkBlazeDevice device;
    private final VulkanContext context;
    private VkDevice vk;
    private final FrameSlot[] slots = new FrameSlot[SLOTS];
    private float gpuTimestampPeriodNs = 1f;
    private int activeSlot = -1;
    private BlazePass lingeringPass;
    private long lingeringColor;
    private long lingeringDepth;
    private int lingeringWidth;
    private int lingeringHeight;
    private int lastSlot = -1;
    private volatile boolean frameOpen;
    private boolean closed;
    /** Maps de layouts en acces concurrent (creation de textures vs cleanup differe). */
    private final Map<Long, Integer> layouts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, Integer> layoutAspects = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, Long> renderPasses = new HashMap<>();
    private final Map<FbKey, Long> framebuffers = new HashMap<>();
    private final Map<Long, Long> attachmentViews = new HashMap<>();
    /** Registres optionnels (HANDLE_CHECK) : un handle detruit ne doit jamais atteindre le driver. */
    private final Set<Long> liveAttachmentViews = HANDLE_CHECK
            ? java.util.concurrent.ConcurrentHashMap.newKeySet() : null;
    private final Set<Long> liveFramebuffers = HANDLE_CHECK
            ? java.util.concurrent.ConcurrentHashMap.newKeySet() : null;
    private final Set<Long> liveRenderPasses = HANDLE_CHECK
            ? java.util.concurrent.ConcurrentHashMap.newKeySet() : null;
    /** Fast-paths sans boxing des caches de passes (le dernier render pass / framebuffer / vue se repete). */
    private long lastRenderPassKey = -1L;
    private long lastRenderPassHandle;
    private long lastFbRenderPass, lastFbColor, lastFbDepth, lastFbHandle;
    private int lastFbWidth, lastFbHeight;
    private final long[] attachmentCacheKeys = new long[16];
    private final long[] attachmentCacheValues = new long[16];
    private final java.util.concurrent.locks.ReentrantLock frameLock = new java.util.concurrent.locks.ReentrantLock();
    private final List<Runnable> deferredUploads = new ArrayList<>();
    private long currentRenderPass;
    /** Render pass Vulkan laissee ouverte apres close() pour fusionner la passe logique suivante. */
    private BlazePass deferredPass;
    private int frameSerial;
    private GpuTextureView dummyView;
    private boolean cleaningUp;

    /** Cache de descriptor sets a signature primitive (longs) : pas de String ni de boxing par flush. */
    private static final class DescCache {
        private long[] hashes = new long[256];
        private int[] offsets = new int[256];
        private int[] lengths = new int[256];
        private long[] sets = new long[256];
        private long[] values = new long[2048];
        private int valueCount;
        private int size;
        private int mask = 255;

        void clear() {
            if (size > 0) {
                java.util.Arrays.fill(sets, 0L);
            }
            size = 0;
            valueCount = 0;
        }

        long find(long hash, long[] sig, int len) {
            int i = (int) hash & mask;
            while (sets[i] != 0L) {
                if (hashes[i] == hash && lengths[i] == len && equalsAt(offsets[i], sig, len)) {
                    return sets[i];
                }
                i = (i + 1) & mask;
            }
            return 0L;
        }

        void put(long hash, long[] sig, int len, long set) {
            if ((size + 1) * 2 > sets.length) {
                grow();
            }
            if (valueCount + len > values.length) {
                values = java.util.Arrays.copyOf(values, Math.max(values.length * 2, valueCount + len));
            }
            int i = (int) hash & mask;
            while (sets[i] != 0L) {
                i = (i + 1) & mask;
            }
            hashes[i] = hash;
            lengths[i] = len;
            offsets[i] = valueCount;
            System.arraycopy(sig, 0, values, valueCount, len);
            valueCount += len;
            sets[i] = set;
            size++;
        }

        private boolean equalsAt(int offset, long[] sig, int len) {
            for (int i = 0; i < len; i++) {
                if (values[offset + i] != sig[i]) {
                    return false;
                }
            }
            return true;
        }

        private void grow() {
            int capacity = sets.length * 2;
            long[] oldHashes = hashes;
            int[] oldOffsets = offsets;
            int[] oldLengths = lengths;
            long[] oldSets = sets;
            hashes = new long[capacity];
            offsets = new int[capacity];
            lengths = new int[capacity];
            sets = new long[capacity];
            mask = capacity - 1;
            for (int j = 0; j < oldSets.length; j++) {
                if (oldSets[j] == 0L) {
                    continue;
                }
                int i = (int) oldHashes[j] & mask;
                while (sets[i] != 0L) {
                    i = (i + 1) & mask;
                }
                hashes[i] = oldHashes[j];
                offsets[i] = oldOffsets[j];
                lengths[i] = oldLengths[j];
                sets[i] = oldSets[j];
            }
        }
    }

    /** Etat d'une frame en vol : CB, fence, pool de descripteurs, arenes staging/snapshot, ressources differees. */
    private static final class FrameSlot {
        VkCommandBuffer cmd;
        long commandHandle;
        long fence;
        boolean fencePending;
        long queryPool;
        int gpuQueryCount;
        int gpuOpenIndex = -1;
        int gpuLabelCount;
        final String[] gpuLabels = new String[GPU_MAX_PASSES];
        long descriptorPool;
        final Map<Long, Long> descriptorSets = new HashMap<>();
        final DescCache setCache = new DescCache();
        BlazeResources.BlazeBuffer staging;
        long stagingCursor;
        BlazeResources.BlazeBuffer uniformSnapshot;
        long snapshotCursor;
        java.nio.ByteBuffer snapshotDst;
        int shadowEpoch;
        boolean descriptorStale;
        int setsAllocated;
        final List<AutoCloseable> graveyard = new ArrayList<>();
        final List<Runnable> pendingDestroy = new ArrayList<>();
        boolean submitted;
    }
    private GpuSampler dummySampler;
    private GpuBuffer dummyUniform;
    private BlazePresenter presenter;
    private BlazeTextures.BlazeTexture targetColor;
    private BlazeTextures.BlazeTextureView targetColorView;
    private BlazeTextures.BlazeTexture targetDepth;
    private BlazeTextures.BlazeTextureView targetDepthView;

    private record FbKey(long renderPass, long colorView, long depthView, int width, int height) {
    }

    /** Frame cloturee prete a etre presentee par le thread de presentation. */
    record PresentTicket(int slot, long commandBuffer, long fence) {
    }

    VkBlazeEncoder(VkBlazeDevice device, VulkanContext context) {
        this.device = device;
        this.context = context;
        this.vk = context.device();
        if (GPU_TIME) {
            try (MemoryStack stack = stackPush()) {
                VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(context.physical(), properties);
                float period = properties.limits().timestampPeriod();
                if (period > 0f) {
                    gpuTimestampPeriodNs = period;
                }
            } catch (Throwable ignored) {
            }
        }
        for (int i = 0; i < SLOTS; i++) {
            FrameSlot slot = new FrameSlot();
            allocateSlot(slot);
            slots[i] = slot;
        }
    }

    /** Alloue CB, pool de descripteurs, fence et pool de requetes d'un slot sur le device courant. */
    private void allocateSlot(FrameSlot slot) {
        slot.queryPool = 0L;
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocate = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(context.commandPool())
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            PointerBuffer out = stack.mallocPointer(1);
            BlazeResources.check(vkAllocateCommandBuffers(vk, allocate, out), "vkAllocateCommandBuffers (blaze)");
            slot.cmd = new VkCommandBuffer(out.get(0), vk);
            slot.commandHandle = out.get(0);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(4, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(262144);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(393216);
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(16384);
            sizes.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(393216);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO).maxSets(65536).pPoolSizes(sizes);
            LongBuffer pool = stack.mallocLong(1);
            BlazeResources.check(vkCreateDescriptorPool(vk, poolInfo, null, pool), "vkCreateDescriptorPool (blaze)");
            slot.descriptorPool = pool.get(0);
            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            LongBuffer fenceOut = stack.mallocLong(1);
            BlazeResources.check(vkCreateFence(vk, fenceInfo, null, fenceOut), "vkCreateFence (blaze)");
            slot.fence = fenceOut.get(0);
            if (GPU_TIME) {
                VkQueryPoolCreateInfo queryInfo = VkQueryPoolCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(GPU_MAX_PASSES * 2);
                LongBuffer queryPoolOut = stack.mallocLong(1);
                BlazeResources.check(vkCreateQueryPool(vk, queryInfo, null, queryPoolOut),
                        "vkCreateQueryPool (blaze gpu)");
                slot.queryPool = queryPoolOut.get(0);
            }
        }
    }
    VulkanContext context() {
        return context;
    }

    /** Debut de frame paresseux : choisit un slot libre (2 frames en vol), attend son fence puis reinitialise CB/pool/arenes. */
    VkCommandBuffer frame() {
        finalizeDeferredPass();
        if (!frameOpen) {
            openFrameLocked();
        }
        return slots[activeSlot].cmd;
    }

    /**
     * Attend un fence en bouclant sur VK_TIMEOUT : certains pilotes (AMD Windows) renvoient VK_TIMEOUT
     * au lieu d'attendre avec UINT64_MAX ; en presentation asynchrone le fence peut aussi ne pas avoir
     * encore ete soumis par le thread de presentation.
     */
    private void awaitFence(long fence, String call) {
        while (true) {
            int result = vkWaitForFences(vk, fence, true, 500_000_000L);
            if (result == VK_SUCCESS) {
                return;
            }
            if (result != VK_TIMEOUT) {
                BlazeResources.check(result, call);
            }
            java.util.concurrent.locks.LockSupport.parkNanos(50_000L);
        }
    }

    private void openFrameLocked() {
        int next = lastSlot < 0 ? 0 : (lastSlot + 1) % SLOTS;
        FrameSlot slot = slots[next];
        if (slot.fencePending) {
            long pW = System.nanoTime();
            awaitFence(slot.fence, "vkWaitForFences (blaze slot)");
            long waited = System.nanoTime() - pW;
            Prof.slotWaitNs += waited;
            Prof.slotOpenWaitNs += waited;
            BlazeResources.check(vkResetFences(vk, slot.fence), "vkResetFences (blaze slot)");
            slot.fencePending = false;
            slot.submitted = false;
            cleanupSlot(slot);
        }
        BlazeResources.check(vkResetCommandBuffer(slot.cmd, 0), "vkResetCommandBuffer (blaze)");
        try (MemoryStack stack = stackPush()) {
            BlazeResources.check(vkBeginCommandBuffer(slot.cmd, VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer (blaze)");
        }
        slot.gpuQueryCount = 0;
        slot.gpuOpenIndex = -1;
        slot.gpuLabelCount = 0;
        if (GPU_TIME && slot.queryPool != 0L) {
            vkCmdResetQueryPool(slot.cmd, slot.queryPool, 0, GPU_MAX_PASSES * 2);
        }
        frameOpen = true;
        activeSlot = next;
        lastSlot = next;
        frameSerial++;
        slot.snapshotCursor = 0L;
        slot.stagingCursor = 0L;
        slot.shadowEpoch = frameSerial;
        stagingDirty = false;
        shadowPerfFrames++;
        if (shadowPerfFrames % 200 == 0) {
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-shadowperf.txt"),
                        "frames=" + shadowPerfFrames + " shadowCalls=" + shadowPerfCalls
                                + " shadowBytes=" + shadowPerfBytes
                                + " arenaAllocs=" + shadowPerfAllocs
                                + " draws=" + perfDraws + " sets=" + perfSets
                                + " updDesc=" + perfUpdateDesc + " snaps=" + perfSnapshots
                                + " submits=" + perfSubmits + " binds=" + perfBinds
                                + " idxCalls=" + idxCalls + " idxReuse=" + idxReuse
                                + " idxBucketMiss=" + idxBucketMiss + " idxPrefixMiss=" + idxPrefixMiss
                                + System.lineSeparator());
            } catch (Exception ignored) {
            }
            shadowPerfCalls = 0;
            shadowPerfBytes = 0;
            perfDraws = 0;
            perfSets = 0;
            perfUpdateDesc = 0;
            perfSnapshots = 0;
            perfSubmits = 0;
            perfBinds = 0;
            idxCalls = 0;
            idxReuse = 0;
            idxBucketMiss = 0;
            idxPrefixMiss = 0;
        }
        snapshotsThisFrame = 0;
        setsThisFrame = 0;
        drawsThisFrame = 0;
        passesThisFrame = 0;
        if (slot.descriptorStale || slot.setsAllocated >= 16384) {
            BlazeResources.check(vkResetDescriptorPool(vk, slot.descriptorPool, 0), "vkResetDescriptorPool (blaze)");
            slot.descriptorSets.clear();
            slot.setCache.clear();
            slot.descriptorStale = false;
            slot.setsAllocated = 0;
        }
    }

    /** Libere les ressources differees par slot (apres attente de son fence). */
    /** Debut de mesure GPU d'une render pass (timestamp BOTTOM_OF_PIPE avant vkCmdBeginRenderPass). */
    void gpuBeginPass(String label) {
        if (!GPU_TIME || activeSlot < 0) {
            return;
        }
        FrameSlot slot = slots[activeSlot];
        if (slot.queryPool == 0L || slot.gpuLabelCount >= GPU_MAX_PASSES) {
            slot.gpuOpenIndex = -1;
            return;
        }
        int index = slot.gpuLabelCount * 2;
        slot.gpuLabels[slot.gpuLabelCount++] = label == null ? "pass" : label;
        slot.gpuQueryCount = slot.gpuLabelCount * 2;
        slot.gpuOpenIndex = index;
        vkCmdWriteTimestamp(slot.cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, slot.queryPool, index);
    }

    void gpuEndPass() {
        if (!GPU_TIME || activeSlot < 0) {
            return;
        }
        FrameSlot slot = slots[activeSlot];
        if (slot.gpuOpenIndex < 0) {
            return;
        }
        vkCmdWriteTimestamp(slot.cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, slot.queryPool,
                slot.gpuOpenIndex + 1);
        slot.gpuOpenIndex = -1;
    }

    private void readGpuTimings(FrameSlot slot) {
        if (!GPU_TIME || slot.queryPool == 0L || slot.gpuLabelCount == 0 || slot.gpuQueryCount == 0) {
            slot.gpuLabelCount = 0;
            slot.gpuQueryCount = 0;
            slot.gpuOpenIndex = -1;
            return;
        }
        int queries = slot.gpuQueryCount;
        try (MemoryStack stack = stackPush()) {
            ByteBuffer data = stack.malloc(queries * Long.BYTES);
            int result = vkGetQueryPoolResults(vk, slot.queryPool, 0, queries, data, Long.BYTES,
                    VK_QUERY_RESULT_64_BIT);
            if (result == VK_SUCCESS) {
                for (int p = 0; p < slot.gpuLabelCount; p++) {
                    long start = data.getLong(p * 2 * Long.BYTES);
                    long end = data.getLong((p * 2 + 1) * Long.BYTES);
                    if (end > start) {
                        Prof.recordGpu(slot.gpuLabels[p],
                                Math.round((end - start) * (double) gpuTimestampPeriodNs));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        slot.gpuLabelCount = 0;
        slot.gpuQueryCount = 0;
        slot.gpuOpenIndex = -1;
    }

    private void cleanupSlot(FrameSlot slot) {
        lockFrame();
        try {
            cleanupSlotLocked(slot);
        } finally {
            unlockFrame();
        }
    }

    private void cleanupSlotLocked(FrameSlot slot) {
        readGpuTimings(slot);
        List<AutoCloseable> items = new ArrayList<>(slot.graveyard);
        slot.graveyard.clear();
        Prof.itemClosed += items.size();
        Prof.cleanupCalls++;
        for (AutoCloseable item : items) {
            try {
                item.close();
            } catch (Exception ignored) {
            }
        }
        List<Runnable> actions;
        synchronized (slot.pendingDestroy) {
            actions = new ArrayList<>(slot.pendingDestroy);
            slot.pendingDestroy.clear();
        }
        for (Runnable action : actions) {
            try {
                action.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private long[] sigBuf = new long[128];
    private int[] dynBuf = new int[0];
    private static final int[] NO_INTS = new int[0];

    /**
     * Set de descripteurs par etat (pipeline + textures/samplers + texels + handle et taille des UBO) : les UBO sont en
     * UNIFORM_BUFFER_DYNAMIC (offset dans l'arene passe au bind), donc deux draws qui ne different que par les
     * offsets des uniformes reutilisent le meme set. Cache vide a chaque frame (le pool de descripteurs est reset).
     */
    long cachedSet(BlazePipelines.Pipeline pipeline, Map<String, Long> views, Map<String, Long> samplers,
            Map<String, long[]> uniformValues) {
        long pT = System.nanoTime();
        long result = cachedSet0(pipeline, views, samplers, uniformValues);
        Prof.setNs += System.nanoTime() - pT;
        Prof.setN++;
        return result;
    }

    private long cachedSet0(BlazePipelines.Pipeline pipeline, Map<String, Long> views, Map<String, Long> samplers,
            Map<String, long[]> uniformValues) {
        Object[] names = bindingNames(pipeline);
        List<Integer> types = pipeline.descriptorTypes();
        long[] sig = sigBuf;
        int len = 0;
        if (sig.length < 4) {
            sig = sigBuf = new long[128];
        }
        sig[len++] = pipeline.handle();
        for (int b = 0; b < types.size(); b++) {
            int type = types.get(b);
            String name = names[b] == null ? "" : (String) names[b];
            if (len + 4 > sig.length) {
                sig = sigBuf = java.util.Arrays.copyOf(sig, sig.length * 2);
            }
            if (type == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER) {
                Long v = views.get(name);
                Long s = samplers.get(name);
                sig[len++] = 1L;
                sig[len++] = v == null ? 0L : v;
                sig[len++] = s == null ? 0L : s;
            } else if (type == VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER) {
                long[] u = uniformValues.get(name);
                sig[len++] = 2L;
                sig[len++] = u == null ? -1L : u[0];
                sig[len++] = u == null ? -1L : u[1];
            } else {
                long[] u = uniformValues.get(name);
                // Le handle du buffer fait partie de la cle : deux buffers de meme taille
                // (ex. Projection du monde, de l'entite GUI et de l'atlas items) ne doivent pas partager un set.
                sig[len++] = 3L;
                sig[len++] = u == null ? -1L : u[0];
                sig[len++] = u == null ? -1L : u[2];
            }
        }
        long hash = hash62(sig, len);
        FrameSlot slot = slots[activeSlot];
        long existing = slot.setCache.find(hash, sig, len);
        if (existing != 0L) {
            return existing;
        }
        long set = freshDescriptorSet(pipeline);
        updateDescriptors(pipeline, set, views, samplers, uniformValues);
        slot.setCache.put(hash, sig, len, set);
        return set;
    }

    private static long hash62(long[] values, int length) {
        long h = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < length; i++) {
            h ^= values[i] + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
        }
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return h;
    }

    private static Object[] bindingNames(BlazePipelines.Pipeline pipeline) {
        return BlazePipelines.bindingNames(pipeline);
    }

    /** Offsets dynamiques (UBO dans l'arene) dans l'ordre croissant des bindings. */
    int[] dynamicOffsets(BlazePipelines.Pipeline pipeline, Map<String, long[]> uniformValues) {
        long pT = System.nanoTime();
        int[] result = dynamicOffsets0(pipeline, uniformValues);
        Prof.dynNs += System.nanoTime() - pT;
        Prof.dynN++;
        return result;
    }

    private int[] dynamicOffsets0(BlazePipelines.Pipeline pipeline, Map<String, long[]> uniformValues) {
        List<Integer> types = pipeline.descriptorTypes();
        int count = 0;
        for (int b = 0; b < types.size(); b++) {
            if (types.get(b) == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC) {
                count++;
            }
        }
        if (count == 0) {
            return NO_INTS;
        }
        Object[] names = bindingNames(pipeline);
        if (dynBuf.length != count) {
            dynBuf = new int[count];
        }
        int[] offsets = dynBuf;
        int k = 0;
        for (int b = 0; b < types.size(); b++) {
            if (types.get(b) == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC) {
                long[] u = names[b] == null ? null : uniformValues.get(names[b]);
                offsets[k++] = u == null ? 0 : (int) u[1];
            }
        }
        return offsets;
    }

    /** Copie immediate des octets d'un slice d'uniform dans un buffer interne : le ring DynamicUniforms du jeu peut reecrire le source avant l'execution du draw. */
    void snapshotUniformInto(BlazeResources.BlazeBuffer source, long offset, long length, long[] out) { perfSnapshots++;
        Prof.sumSnaps++;
        long pT = System.nanoTime();
        snapshotUniform0(source, offset, length, out);
        Prof.uniformNs += System.nanoTime() - pT;
        Prof.uniformN++;
    }

    private void snapshotUniform0(BlazeResources.BlazeBuffer source, long offset, long length, long[] out) {
        ByteBuffer view = source.view;
        long size = Math.max(16L, Math.min(65536L, length));
        if (view == null || offset < 0L || offset >= view.capacity()) {
            out[0] = source.buffer;
            out[1] = offset;
            out[2] = Math.max(16L, length);
            return;
        }
        FrameSlot slot = slots[activeSlot];
        long aligned = (slot.snapshotCursor + 255L) & ~255L;
        long need = (size + 255L) & ~255L;
        if (slot.uniformSnapshot == null || aligned + need > slot.uniformSnapshot.size()) {
            if (slot.uniformSnapshot != null) {
                slot.graveyard.add(slot.uniformSnapshot);
                snapshotsThisFrame++;
            }
            slot.uniformSnapshot = new BlazeResources.BlazeBuffer(context,
                    BlazeState.BUFFER_UNIFORM | BlazeState.BUFFER_MAP_WRITE | BlazeState.BUFFER_VERTEX | BlazeState.BUFFER_INDEX,
                    SNAPSHOT_BYTES, null);
            slot.snapshotCursor = 0L;
            aligned = 0L;
            slot.snapshotDst = null;
        }
        int count = (int) Math.min(size, view.capacity() - offset);
        ByteBuffer src = source.copyView();
        src.limit(src.capacity());
        src.position((int) offset).limit((int) offset + count);
        ByteBuffer dst = slot.snapshotDst;
        if (dst == null) {
            dst = slot.uniformSnapshot.view.duplicate();
            slot.snapshotDst = dst;
        }
        dst.limit(dst.capacity());
        dst.position((int) aligned);
        dst.put(src);
        slot.snapshotCursor = aligned + need;
        out[0] = slot.uniformSnapshot.buffer;
        out[1] = aligned;
        out[2] = need;
    }

    private static final int GRAPHICS_STAGES = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
            | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;

    /** Paires stage/access ciblees pour une image dans ce layout (evite ALL_COMMANDS tout en couvrant les passes precedentes). */
    private static int stageForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> GRAPHICS_STAGES;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ->
                    VK_PIPELINE_STAGE_TRANSFER_BIT;
            case VK_IMAGE_LAYOUT_GENERAL -> GRAPHICS_STAGES | VK_PIPELINE_STAGE_TRANSFER_BIT;
            default -> VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        };
    }

    private static int accessForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> 0;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> VK_ACCESS_SHADER_READ_BIT
                    | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_ACCESS_TRANSFER_READ_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_ACCESS_TRANSFER_WRITE_BIT;
            case VK_IMAGE_LAYOUT_GENERAL -> VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT
                    | VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
            default -> VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        };
    }

    void barrier(long image, int aspect, int oldLayout, int newLayout, int baseMip, int levelCount) {
        closeLingeringPass();
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
            barrier.get(0).sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .srcAccessMask(accessForLayout(oldLayout))
                    .dstAccessMask(accessForLayout(newLayout))
                    .oldLayout(oldLayout).newLayout(newLayout)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .subresourceRange(r -> r.aspectMask(aspect).baseMipLevel(baseMip)
                            .levelCount(levelCount).baseArrayLayer(0).layerCount(1));
            vkCmdPipelineBarrier(frame(), stageForLayout(oldLayout), stageForLayout(newLayout),
                    0, null, null, barrier);
        }
    }

    void transition(long image, int aspect, int newLayout) {
        int old = layouts.getOrDefault(image, VK_IMAGE_LAYOUT_UNDEFINED);
        Integer knownAspect = layoutAspects.get(image);
        if (knownAspect != null && knownAspect != aspect) {
            old = VK_IMAGE_LAYOUT_UNDEFINED;
        }
        if (old == newLayout) {
            return;
        }
        if (RING_ENABLED) {
            ring("transition image " + image + " aspect " + aspect + " " + old + " -> " + newLayout);
        }
        barrier(image, aspect, old, newLayout, 0, VK_REMAINING_MIP_LEVELS);
        layouts.put(image, newLayout);
        layoutAspects.put(image, aspect);
    }

    /** Une image vient d'etre creee : le driver peut recycler un handle, son layout repart d'UNDEFINED. */
    void resetLayout(long handle) {
        layouts.remove(handle);
        layoutAspects.remove(handle);
    }

    /**
     * Oublie une image detruite : retire de la caisse ses vues d'attachment et ses framebuffers, puis les detruit
     * dans l'ordre framebuffers -> vues. Appele uniquement depuis le cleanup differe (thread de rendu, apres
     * attente du slot ou du GPU) : aucune commande en vol ne doit encore referencer ces objets.
     */
    void forget(long handle) {
        lockFrame();
        try {
            if (RING_ENABLED) {
                ring("forget image " + handle + " (caches framebuffers=" + framebuffers.size()
                        + " attachmentViews=" + attachmentViews.size() + ")");
            }
            layouts.remove(handle);
            layoutAspects.remove(handle);
            invalidateDescriptors();
            if (attachmentViews.isEmpty()) {
                return;
            }
            Set<Long> imageViews = null;
            List<Long> views = null;
            Iterator<Map.Entry<Long, Long>> viewIt = attachmentViews.entrySet().iterator();
            while (viewIt.hasNext()) {
                Map.Entry<Long, Long> entry = viewIt.next();
                if (entry.getKey() / 31L == handle) {
                    if (imageViews == null) {
                        imageViews = new HashSet<>();
                        views = new ArrayList<>();
                    }
                    imageViews.add(entry.getValue());
                    views.add(entry.getValue());
                    viewIt.remove();
                    if (HANDLE_CHECK) {
                        liveAttachmentViews.remove(entry.getValue());
                    }
                }
            }
            List<Long> fbs = null;
            if (imageViews != null && !framebuffers.isEmpty()) {
                Iterator<Map.Entry<FbKey, Long>> fbIt = framebuffers.entrySet().iterator();
                while (fbIt.hasNext()) {
                    Map.Entry<FbKey, Long> entry = fbIt.next();
                    FbKey key = entry.getKey();
                    if (imageViews.contains(key.colorView())
                            || (key.depthView() != 0L && imageViews.contains(key.depthView()))) {
                        if (fbs == null) {
                            fbs = new ArrayList<>();
                        }
                        fbs.add(entry.getValue());
                        fbIt.remove();
                        if (HANDLE_CHECK) {
                            liveFramebuffers.remove(entry.getValue());
                        }
                    }
                }
            }
            lastFbHandle = 0L;
            java.util.Arrays.fill(attachmentCacheKeys, 0L);
            java.util.Arrays.fill(attachmentCacheValues, 0L);
            if (fbs != null) {
                for (long framebuffer : fbs) {
                    vkDestroyFramebuffer(vk, framebuffer, null);
                }
            }
            if (views != null) {
                for (long attachment : views) {
                    vkDestroyImageView(vk, attachment, null);
                }
            }
        } finally {
            unlockFrame();
        }
    }

    long currentRenderPassHandle() {
        return currentRenderPass;
    }

    /** Numero de frame Vulkan (incremente a chaque ouverture de frame). */
    int frameSerial() {
        return frameSerial;
    }

    void beginRenderPass(long handle) {
        currentRenderPass = handle;
    }

    void endRenderPass() {
        currentRenderPass = 0;
        if (!deferredUploads.isEmpty()) {
            List<Runnable> actions = new ArrayList<>(deferredUploads);
            deferredUploads.clear();
            for (Runnable action : actions) {
                action.run();
            }
        }
    }

    void lockFrame() {
        if (!frameLock.tryLock()) {
            long started = System.nanoTime();
            frameLock.lock();
            Prof.lockWaitNs += System.nanoTime() - started;
            Prof.lockWaitN++;
        }
    }

    void unlockFrame() {
        frameLock.unlock();
    }
    /** Exécute une opération GPU : toute erreur déclenche le repli OpenGL au lieu de crasher. */
    private static void guard(String operation, Runnable action) {
        try {
            action.run();
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan " + operation + " : " + error, error));
        }
    }

    private static RenderPass noopPass() {
        return new RenderPass() {
            @Override public void pushDebugGroup(Supplier<String> label) {}
            @Override public void popDebugGroup() {}
            @Override public void setPipeline(com.mojang.blaze3d.pipeline.RenderPipeline pipeline) {}
            @Override public void bindTexture(String name, GpuTextureView texture, GpuSampler sampler) {}
            @Override public void setUniform(String name, GpuBuffer buffer) {}
            @Override public void setUniform(String name, GpuBufferSlice slice) {}
            @Override public void enableScissor(int x, int y, int width, int height) {}
            @Override public void disableScissor() {}
            @Override public void setVertexBuffer(int slot, GpuBuffer buffer) {}
            @Override public void setIndexBuffer(GpuBuffer buffer, com.mojang.blaze3d.vertex.VertexFormat.IndexType type) {}
            @Override public void drawIndexed(int baseVertex, int firstIndex, int indexCount, int instanceCount) {}
            @Override public <T> void drawMultipleIndexed(Collection<Draw<T>> draws, GpuBuffer indexBuffer,
                    com.mojang.blaze3d.vertex.VertexFormat.IndexType indexType,
                    Collection<String> dynamicUniforms, T extra) {}
            @Override public void draw(int firstVertex, int vertexCount) {}
            @Override public void close() {}
        };
    }

    long renderPassFor(int colorFormat, int depthFormat, boolean clearColor, boolean clearDepth) {
        long key = colorFormat | ((long) depthFormat << 32)
                | (clearColor ? 1L << 62 : 0L) | (clearDepth ? 1L << 63 : 0L);
        if (key == lastRenderPassKey && lastRenderPassHandle != 0L) {
            return lastRenderPassHandle;
        }
        Long existing = renderPasses.get(key);
        if (existing != null) {
            lastRenderPassKey = key;
            lastRenderPassHandle = existing;
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            int count = depthFormat != 0 ? 2 : 1;
            VkAttachmentDescription.Buffer att = VkAttachmentDescription.calloc(count, stack);
            att.get(0).format(colorFormat).samples(VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(clearColor ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (count == 2) {
                att.get(1).format(depthFormat).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(clearDepth ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            }
            VkAttachmentReference.Buffer colorRef = VkAttachmentReference.calloc(1, stack);
            colorRef.get(0).attachment(0).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkAttachmentReference.Buffer depthRef = count == 2 ? VkAttachmentReference.calloc(1, stack) : null;
            if (depthRef != null) {
                depthRef.get(0).attachment(1).layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            }
            VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
            subpass.get(0).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(1).pColorAttachments(colorRef);
            if (depthRef != null) {
                subpass.get(0).pDepthStencilAttachment(depthRef.get(0));
            }
            VkSubpassDependency.Buffer dep = VkSubpassDependency.calloc(1, stack);
            dep.get(0).srcSubpass(VK_SUBPASS_EXTERNAL).dstSubpass(0)
                    .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT)
                    .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT);
            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO)
                    .pAttachments(att).pSubpasses(subpass).pDependencies(dep);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateRenderPass(vk, info, null, out), "vkCreateRenderPass (blaze)");
            long handle = out.get(0);
            renderPasses.put(key, handle);
            if (HANDLE_CHECK) {
                liveRenderPasses.add(handle);
            }
            lastRenderPassKey = key;
            lastRenderPassHandle = handle;
            return handle;
        }
    }

    /** Vue d'attachment : mip 0 (ou baseMip) seul et 1 couche, exigence framebuffer Vulkan. */
    long attachmentView(BlazeTextures.BlazeTextureView view) {
        BlazeTextures.BlazeTexture texture = view.texture;
        long key = texture.image * 31L + view.baseMipLevel();
        long cached = cachedAttachment(key);
        if (cached != 0L) {
            return cached;
        }
        Long existing = attachmentViews.get(key);
        if (existing != null) {
            cacheAttachment(key, existing);
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(texture.image)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(texture.vkFormat)
                    .subresourceRange(r -> r.aspectMask(texture.aspect).baseMipLevel(view.baseMipLevel())
                            .levelCount(1).baseArrayLayer(0).layerCount(1));
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateImageView(vk, info, null, out), "vkCreateImageView (blaze attachment)");
            long handle = out.get(0);
            attachmentViews.put(key, handle);
            cacheAttachment(key, handle);
            if (HANDLE_CHECK) {
                liveAttachmentViews.add(handle);
            }
            return handle;
        }
    }

    long attachmentViewFor(BlazeTextures.BlazeTexture texture) {
        long key = texture.image * 31L;
        long cached = cachedAttachment(key);
        if (cached != 0L) {
            return cached;
        }
        Long existing = attachmentViews.get(key);
        if (existing != null) {
            cacheAttachment(key, existing);
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(texture.image)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(texture.vkFormat)
                    .subresourceRange(r -> r.aspectMask(texture.aspect).baseMipLevel(0)
                            .levelCount(1).baseArrayLayer(0).layerCount(1));
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateImageView(vk, info, null, out), "vkCreateImageView (blaze region)");
            long handle = out.get(0);
            attachmentViews.put(key, handle);
            cacheAttachment(key, handle);
            if (HANDLE_CHECK) {
                liveAttachmentViews.add(handle);
            }
            return handle;
        }
    }

    long framebuffer(long renderPass, long colorView, long depthView, int width, int height) {
        if (renderPass == lastFbRenderPass && colorView == lastFbColor && depthView == lastFbDepth
                && width == lastFbWidth && height == lastFbHeight && lastFbHandle != 0L) {
            return lastFbHandle;
        }
        FbKey key = new FbKey(renderPass, colorView, depthView, width, height);
        Long existing = framebuffers.get(key);
        if (existing != null) {
            rememberFramebuffer(renderPass, colorView, depthView, width, height, existing);
            return existing;
        }
        if (HANDLE_CHECK) {
            verifyHandle("vkCreateFramebuffer", "renderPass", renderPass, liveRenderPasses);
            verifyHandle("vkCreateFramebuffer", "colorAttachment", colorView, liveAttachmentViews);
            if (depthView != 0L) {
                verifyHandle("vkCreateFramebuffer", "depthAttachment", depthView, liveAttachmentViews);
            }
        }
        try (MemoryStack stack = stackPush()) {
            LongBuffer views = stack.mallocLong(depthView != 0 ? 2 : 1);
            views.put(0, colorView);
            if (depthView != 0) {
                views.put(1, depthView);
            }
            VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO)
                    .renderPass(renderPass).pAttachments(views).width(width).height(height).layers(1);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateFramebuffer(vk, info, null, out), "vkCreateFramebuffer (blaze)");
            long handle = out.get(0);
            framebuffers.put(key, handle);
            if (HANDLE_CHECK) {
                liveFramebuffers.add(handle);
            }
            rememberFramebuffer(renderPass, colorView, depthView, width, height, handle);
            return handle;
        }
    }

    /** HANDLE_CHECK : refuse un handle detruit avant d'appeler le driver (crash natif amdvlk sinon). */
    private static void verifyHandle(String where, String role, long handle, Set<Long> live) {
        if (live == null || live.contains(handle)) {
            return;
        }
        String message = "Blaze3D Vulkan : handle " + role + " detruit utilise par " + where + " (" + handle + ")";
        Blaze.ring(message);
        throw new IllegalStateException(message);
    }

    private void rememberFramebuffer(long renderPass, long colorView, long depthView, int width, int height,
            long handle) {
        lastFbRenderPass = renderPass;
        lastFbColor = colorView;
        lastFbDepth = depthView;
        lastFbWidth = width;
        lastFbHeight = height;
        lastFbHandle = handle;
    }

    private long cachedAttachment(long key) {
        int slot = (int) (key ^ (key >>> 32)) & 15;
        return attachmentCacheKeys[slot] == key ? attachmentCacheValues[slot] : 0L;
    }

    private void cacheAttachment(long key, long handle) {
        int slot = (int) (key ^ (key >>> 32)) & 15;
        attachmentCacheKeys[slot] = key;
        attachmentCacheValues[slot] = handle;
    }

    /** Alloue un descriptor set neuf : les commandes deja enregistrees gardent leurs bindings jusqu'a l'execution. */
    long freshDescriptorSet(BlazePipelines.Pipeline pipeline) { perfSets++;
        FrameSlot slot = slots[activeSlot];
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(slot.descriptorPool).pSetLayouts(stack.longs(pipeline.setLayout()));
            LongBuffer out = stack.mallocLong(1);
            int result = vkAllocateDescriptorSets(vk, info, out);
            if (result == org.lwjgl.vulkan.VK11.VK_ERROR_OUT_OF_POOL_MEMORY
                    && (currentRenderPass == 0 || deferredPass != null)) {
                ring("pool de descripteurs epuise (" + setsThisFrame + " sets) : soumission forcee");
                Prof.swPool++;
                submitAndWait();
                result = vkAllocateDescriptorSets(vk, info, out);
            }
            BlazeResources.check(result, "vkAllocateDescriptorSets (blaze)");
            setsThisFrame++;
            slot.setsAllocated++;
            Prof.sumSets++;
            return out.get(0);
        }
    }

    long descriptorSet(BlazePipelines.Pipeline pipeline) {
        FrameSlot slot = slots[activeSlot];
        Long existing = slot.descriptorSets.get(pipeline.handle());
        if (existing != null) {
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(slot.descriptorPool).pSetLayouts(stack.longs(pipeline.setLayout()));
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkAllocateDescriptorSets(vk, info, out), "vkAllocateDescriptorSets (blaze)");
            slot.descriptorSets.put(pipeline.handle(), out.get(0));
            slot.setsAllocated++;
            return out.get(0);
        }
    }
    private int descTrace;
    private final java.util.Set<String> dummySamplerTrace = new java.util.HashSet<>();

    void updateDescriptors(BlazePipelines.Pipeline pipeline, long set, Map<String, Long> views,
            Map<String, Long> samplers, Map<String, long[]> uniformValues) {
        perfUpdateDesc++;
        int total = pipeline.bindings().size();
        if (total == 0) {
            return;
        }
        if (Blaze.traceEnabled() && descTrace++ < 3
                && String.valueOf(pipeline.source().getLocation()).contains("animate_sprite_blit")) {
            long[] info = uniformValues.get("SpriteAnimationInfo");
            Blaze.trace("desc blit bindings " + pipeline.bindings()
                    + " spriteInfo " + (info == null ? "null" : (info[0] + "@" + info[1] + "+" + info[2]))
                    + " samplers " + pipeline.samplers() + " uniforms " + pipeline.uniformCount());
        }
        if (Blaze.traceEnabled() && String.valueOf(pipeline.source().getLocation()).contains("gui_text")
                && guiDescTrace++ < 6) {
            Blaze.trace("desc gui bindings " + pipeline.bindings() + " views " + views.keySet()
                    + " samplers " + samplers.keySet() + " uniforms " + uniformValues.keySet()
                    + " viewVal " + views.values());
        }
        int imageSlots = 0;
        int uniformSlots = 0;
        for (int descriptorType : pipeline.descriptorTypes()) {
            if (descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER) {
                imageSlots++;
            } else if (descriptorType == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                    || descriptorType == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC) {
                uniformSlots++;
            }
        }
        try (MemoryStack stack = stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(total, stack);
            VkDescriptorImageInfo.Buffer images =
                    VkDescriptorImageInfo.calloc(Math.max(1, imageSlots), stack);
            VkDescriptorBufferInfo.Buffer buffers =
                    VkDescriptorBufferInfo.calloc(Math.max(1, uniformSlots), stack);
            int slot = 0;
            int ii = 0;
            int bi = 0;
            for (Map.Entry<String, Integer> entry : pipeline.bindings().entrySet()) {
                int b = entry.getValue();
                String bindingName = entry.getKey();
                if (pipeline.isSampler(b)) {
                    Long viewHandle = views.get(bindingName);
                    Long samplerHandle = samplers.get(bindingName);
                    if (viewHandle == null && Blaze.traceEnabled()
                            && dummySamplerTrace.add(pipeline.source().getLocation() + " / " + bindingName)
                            && dummySamplerTrace.size() <= 40) {
                        Blaze.trace("sampler DUMMY (aucune vue liee) : " + pipeline.source().getLocation()
                                + " / " + bindingName);
                    }
                    long view = viewHandle == null ? dummyViewHandle() : viewHandle;
                    long sampler = samplerHandle == null ? dummySamplerHandle() : samplerHandle;
                    images.get(ii).sampler(sampler).imageView(view)
                            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    writes.get(slot).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(b)
                            .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(images.position(ii));
                    ii++;
                } else if (pipeline.isTexel(b)) {
                    long[] u = uniformValues.get(bindingName);
                    if (u == null) {
                        u = dummyUniformSlice();
                    }
                    long view = texelView(u[0], u[1]);
                    writes.get(slot).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(b)
                            .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
                            .pTexelBufferView(stack.longs(view));
                    slot++;
                    continue;
                } else {
                    long[] u = uniformValues.get(bindingName);
                    if (u == null) {
                        u = dummyUniformSlice();
                    }
                    int uboType = pipeline.descriptorTypes().get(b);
                    boolean dyn = uboType == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC;
                    buffers.get(bi).buffer(u[0]).offset(dyn ? 0L : u[1]).range(Math.max(16L, u[2]));
                    writes.get(slot).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(b)
                            .descriptorCount(1).descriptorType(uboType)
                            .pBufferInfo(buffers.position(bi));
                    bi++;
                }
                slot++;
            }
            vkUpdateDescriptorSets(vk, writes, null);
        }
    }

    /** Vue texel (R32_SINT, comme les isamplerBuffer du jeu) sur tout le buffer, en cache par buffer. */
    private final Map<Long, Long> texelViews = new HashMap<>();

    private long texelView(long buffer, long offset) {
        Long existing = texelViews.get(buffer);
        if (existing != null) {
            return existing;
        }
        long view;
        try (MemoryStack stack = stackPush()) {
            VkBufferViewCreateInfo info = VkBufferViewCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO)
                    .buffer(buffer).format(VK_FORMAT_R32_SINT)
                    .offset(offset & ~3L).range(VK_WHOLE_SIZE);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateBufferView(vk, info, null, out), "vkCreateBufferView (blaze texel)");
            view = out.get(0);
        }
        texelViews.put(buffer, view);
        return view;
    }

    /** Detruit la vue texel eventuelle d'un buffer detruit (cleanup differe, sous verrou). */
    void forgetBuffer(long buffer) {
        lockFrame();
        try {
            Long view = texelViews.remove(buffer);
            if (view != null) {
                vkDestroyBufferView(vk, view, null);
            }
            invalidateDescriptors();
        } finally {
            unlockFrame();
        }
    }

    /** Purge les caches de descriptor sets (ressource detruite : les handles peuvent etre recycles). */
    void invalidateDescriptors() {
        lockFrame();
        try {
            for (FrameSlot slot : slots) {
                slot.setCache.clear();
                slot.descriptorStale = true;
            }
        } finally {
            unlockFrame();
        }
    }

    /** Sampler detruit : invalide les sets puis detruit le handle apres attente GPU (differe, thread de rendu). */
    void destroySampler(long handle) {
        destroyOrDefer(() -> {
            invalidateDescriptors();
            synchronized (QUEUE_LOCK) {
                vkDeviceWaitIdle(vk);
            }
            vkDestroySampler(vk, handle, null);
        });
    }

    private long dummyViewHandle() {
        if (dummyView == null) {
            GpuTexture texture = device.createTexture("blaze dummy", GpuTexture.USAGE_TEXTURE_BINDING,
                    TextureFormat.RGBA8, 1, 1, 1, 1);
            dummyView = device.createTextureView(texture);
        }
        return ((BlazeTextures.BlazeTextureView) dummyView).view;
    }

    private long dummySamplerHandle() {
        if (dummySampler == null) {
            dummySampler = new BlazeSampler(context, AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty(), false);
        }
        return ((BlazeSampler) dummySampler).handle;
    }

    private long[] dummyUniformSlice() {
        if (dummyUniform == null) {
            dummyUniform = new BlazeResources.BlazeBuffer(context, BlazeState.BUFFER_UNIFORM, 4096L, null);
        }
        return new long[] {((BlazeResources.BlazeBuffer) dummyUniform).buffer, 0L, 4096L};
    }

    /** Termine et soumet la frame en cours, attend le GPU puis libère les ressources temporaires. */
    void submitAndWait() {
        lockFrame();
        try {
            submitAndWaitLocked();
        } finally {
            unlockFrame();
        }
    }

    /** Fin de render pass : soumet par lots (le jeu enchaine des milliers de passes d'animation d'atlas). */
    void passDone() {
        passesThisFrame++;
        if (++pendingPasses >= PASS_BATCH) {
            Prof.swPass++;
            submitAndWait();
        }
    }

    /** Soumet le travail enregistre si aucune render pass n'est ouverte (utilise par GpuFence.awaitCompletion). */
    void submitIfIdle() {
        lockFrame();
        try {
            if (frameOpen) {
                finalizeDeferredPassLocked();
            }
            if (frameOpen && currentRenderPass == 0) {
                submitAndWaitLocked();
            }
        } finally {
            unlockFrame();
        }
    }

    private final java.util.ArrayDeque<String> ring = new java.util.ArrayDeque<>();

    /** Journal circulaire des dernieres commandes structurelles (diagnostic device lost). */
    void ring(String entry) {
        synchronized (ring) {
            if (ring.size() >= 512) {
                ring.removeFirst();
            }
            ring.addLast(entry);
        }
    }

    void dumpRing(String reason) {
        StringBuilder sb = new StringBuilder("=== anneau des commandes Blaze3D (" + reason + ") ===");
        synchronized (ring) {
            for (String entry : ring) {
                sb.append(System.lineSeparator()).append(entry);
            }
        }
        LOG.info("Blaze3D Vulkan : " + sb);
        try {
            java.nio.file.Files.writeString(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir"), "xal-blaze-ring.txt"), sb.toString());
        } catch (Exception ignored) {
        }
    }

    /** Appele par XalVulkan juste avant de detruire la swapchain (resize) : vide la frame et libere nos caches lies. */
    void beforeSwapchainClose() {
        if (presenter != null) {
            presenter.quiesceWorker();
        }
        lockFrame();
        try {
            closeLingeringPass();
            if (frameOpen) {
                finalizeDeferredPassLocked();
            }
            if (frameOpen && currentRenderPass == 0) {
                submitAndWaitLocked();
            }
            synchronized (QUEUE_LOCK) {
                BlazeResources.check(vkDeviceWaitIdle(vk), "vkDeviceWaitIdle (avant swapchain)");
            }
            cleanupAllSlotsAfterIdle();
            if (presenter != null) {
                presenter.destroySwapchainCachesNow();
            }
        } finally {
            unlockFrame();
        }
    }

    /**
     * Attend le fence des autres slots avant une ecriture CPU (uploads Sodium, thread ouvrier).
     * Aucune remise a zero ni cleanup ici : le thread de rendu libere le slot a sa reutilisation
     * (les destructions differees ne doivent jamais s'executer sur un thread ouvrier).
     */
    private void awaitOtherSlotsForUpload() {
        Prof.uploadWaits++;
        for (int i = 0; i < SLOTS; i++) {
            if (i == activeSlot) {
                continue;
            }
            FrameSlot slot = slots[i];
            if (!slot.fencePending) {
                continue;
            }
            long pW = System.nanoTime();
            awaitFence(slot.fence, "vkWaitForFences (upload)");
            long waited = System.nanoTime() - pW;
            Prof.slotWaitNs += waited;
            Prof.uploadWaitNs += waited;
        }
    }

    /** Attend les autres slots avant une ecriture CPU dans une memoire que le GPU peut lire (uploads Sodium). */
    void awaitUploadSafety() {
        lockFrame();
        try {
            awaitOtherSlotsForUpload();
        } finally {
            unlockFrame();
        }
    }

    private void submitAndWaitLocked() { perfSubmits++;
        closeLingeringPass();
        if (!frameOpen) {
            return;
        }
        finalizeDeferredPassLocked();
        if (!frameOpen) {
            return;
        }
        Prof.waitCalls++;
        FrameSlot slot = slots[activeSlot];
        flushStagingBarrier();
        BlazeResources.check(vkEndCommandBuffer(slot.cmd), "vkEndCommandBuffer (blaze)");
        frameOpen = false;
        activeSlot = -1;
        pendingPasses = 0;
        long pT = System.nanoTime();
        if (RING_ENABLED) {
            Blaze.trace("submitAndWait soumission (" + slot.graveyard.size() + " ressources)");
            ring("submit frame (" + slot.graveyard.size() + " ressources, frameOpen -> false)");
        }
        int submitResult;
        synchronized (QUEUE_LOCK) {
            try (MemoryStack stack = stackPush()) {
                VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(stack.pointers(slot.commandHandle));
                submitResult = vkQueueSubmit(context.graphicsQueue(), submit, VK_NULL_HANDLE);
            }
        }
        if (submitResult != VK_SUCCESS) {
            dumpRing("vkQueueSubmit resultat " + submitResult);
            BlazeResources.check(submitResult, "vkQueueSubmit (blaze)");
        }
        Blaze.trace("submitAndWait ok");
        Prof.submitNs += System.nanoTime() - pT;
        Prof.submitCount++;
        long pW = System.nanoTime();
        int waitResult;
        synchronized (QUEUE_LOCK) {
            waitResult = vkQueueWaitIdle(context.graphicsQueue());
        }
        Prof.waitIdleNs += System.nanoTime() - pW;
        if (waitResult != VK_SUCCESS) {
            ring("waitIdle resultat " + waitResult);
            dumpRing("vkQueueWaitIdle resultat " + waitResult);
            Blaze.trace("submitAndWait waitIdle resultat " + waitResult);
        }
        long pC = System.nanoTime();
        cleanupAllSlotsAfterIdle();
        Prof.cleanupNs += System.nanoTime() - pC;
    }

    private void cleanupAllSlotsAfterIdle() {
        for (FrameSlot slot : slots) {
            if (slot.fencePending) {
                if (!slot.submitted) {
                    // job de presentation encore en file (thread xalvulkan-present) : ne pas toucher au slot,
                    // son fence sera soumis puis attendu a sa reutilisation (openFrameLocked).
                    continue;
                }
                awaitFence(slot.fence, "vkWaitForFences (blaze slot)");
                BlazeResources.check(vkResetFences(vk, slot.fence), "vkResetFences (blaze slot)");
                slot.fencePending = false;
                slot.submitted = false;
            }
            cleanupSlot(slot);
        }
    }

    VkCommandBuffer commandBuffer() {
        return slots[currentSlot()].cmd;
    }

    long commandBufferHandle() {
        return slots[currentSlot()].commandHandle;
    }

    int currentSlot() {
        return activeSlot < 0 ? 0 : activeSlot;
    }

    long slotFence(int slot) {
        return slots[slot].fence;
    }

    long slotCommandHandle(int slot) {
        return slots[slot].commandHandle;
    }

    boolean frameIsOpen() {
        return frameOpen;
    }

    /** Le thread de presentation a soumis le command buffer du slot : son fence est reellement en vol. */
    void markSlotSubmitted(int slot) {
        if (slot >= 0 && slot < slots.length) {
            slots[slot].submitted = true;
        }
    }

    /** Echec de la soumission de presentation (thread de presentation arrete) : remet les slots en vol a plat. */
    void resetSlotsAfterFailure() {
        for (int i = 0; i < slots.length; i++) {
            FrameSlot slot = slots[i];
            if (!slot.fencePending) {
                continue;
            }
            if (i == activeSlot && frameOpen) {
                continue;
            }
            if (slot.submitted) {
                awaitFence(slot.fence, "vkWaitForFences (blaze recover)");
            }
            try {
                vkResetFences(vk, slot.fence);
            } catch (Throwable ignored) {
            }
            slot.fencePending = false;
            slot.submitted = false;
            cleanupSlot(slot);
        }
    }

    /**
     * Recree l'etat de l'encodeur apres recreation du device logique (VK_ERROR_DEVICE_LOST) : toutes les
     * ressources de l'ancien device sont perdues, les caches sont abandonnes et les slots realloues.
     */
    void resetForNewDevice() {
        vk = context.device();
        frameOpen = false;
        activeSlot = -1;
        lastSlot = -1;
        currentRenderPass = 0;
        pendingPasses = 0;
        lingeringPass = null;
        deferredPass = null;
        lingeringColor = 0L;
        lingeringDepth = 0L;
        closed = false;
        layouts.clear();
        layoutAspects.clear();
        renderPasses.clear();
        framebuffers.clear();
        attachmentViews.clear();
        texelViews.clear();
        if (HANDLE_CHECK) {
            liveRenderPasses.clear();
            liveAttachmentViews.clear();
            liveFramebuffers.clear();
        }
        lastRenderPassKey = -1L;
        lastRenderPassHandle = 0L;
        lastFbHandle = 0L;
        java.util.Arrays.fill(attachmentCacheKeys, 0L);
        java.util.Arrays.fill(attachmentCacheValues, 0L);
        deferredUploads.clear();
        cpuWrittenEpoch++;
        stagingDirty = false;
        dummySamplerTrace.clear();
        presenter = null;
        BlazePipelines.clear();
        for (FrameSlot slot : slots) {
            slot.fencePending = false;
            slot.submitted = false;
            slot.gpuOpenIndex = -1;
            slot.gpuLabelCount = 0;
            slot.gpuQueryCount = 0;
            slot.graveyard.clear();
            synchronized (slot.pendingDestroy) {
                slot.pendingDestroy.clear();
            }
            slot.shadowEpoch = 0;
            slot.descriptorStale = false;
            slot.setsAllocated = 0;
            slot.descriptorSets.clear();
            slot.setCache.clear();
            if (slot.staging != null) {
                slot.staging.abandon();
                slot.staging = null;
            }
            if (slot.uniformSnapshot != null) {
                slot.uniformSnapshot.abandon();
                slot.uniformSnapshot = null;
            }
            slot.snapshotDst = null;
            slot.snapshotCursor = 0L;
            slot.stagingCursor = 0L;
            allocateSlot(slot);
        }
    }
    /** Fin de frame apres soumission de la presentation : le slot reste en vol jusqu'a son fence. */
    void markPresentedFrame(int slot) {
        closeLingeringPass();
        finalizeDeferredPass();
        deferredPass = null;
        slots[slot].fencePending = true;
        slots[slot].submitted = false;
        frameOpen = false;
        activeSlot = -1;
        currentRenderPass = 0;
        pendingPasses = 0;
        cpuWrittenEpoch++;
        stagingDirty = false;
        deferredUploads.clear();
    }

    /** Cible couleur/profondeur de la derniere render pass Blaze3D (pont BlazeVulkanBridge). */
    BlazeVulkanBridge.Target currentTarget() {
        BlazeTextures.BlazeTexture ct = targetColor;
        if (ct == null) {
            return null;
        }
        BlazeTextures.BlazeTextureView cv = targetColorView;
        BlazeTextures.BlazeTexture dt = targetDepth;
        BlazeTextures.BlazeTextureView dv = targetDepthView;
        return new BlazeVulkanBridge.Target(ct.image, attachmentView(cv), ct.vkFormat,
                dt == null ? 0L : dt.image, dt == null ? 0L : attachmentView(dv),
                dt == null ? 0 : dt.vkFormat, cv.getWidth(0), cv.getHeight(0));
    }

    /** Rendu externe (dynamic rendering) entre deux render passes : verrouille la frame et transitionne la cible. */
    BlazeVulkanBridge.External beginExternal(String label) {
        lockFrame();
        try {
            closeLingeringPass();
            finalizeDeferredPassLocked();
            if (currentRenderPass != 0) {
                throw new IllegalStateException("render pass Blaze3D ouverte : rendu externe impossible");
            }
            if (targetColor == null) {
                throw new IllegalStateException("aucune cible Blaze3D connue");
            }
            frame();
            flushStagingBarrier();
            transition(targetColor.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            if (targetDepth != null) {
                transition(targetDepth.image, VK_IMAGE_ASPECT_DEPTH_BIT,
                        VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            }
            ring("external begin " + (label == null ? "" : label) + " cible " + targetColor.image);
            return new BlazeVulkanBridge.External(this, targetColor, targetDepth);
        } catch (Throwable error) {
            unlockFrame();
            throw error;
        }
    }

    /** Fin du rendu externe : la cible reste en layout d attachment (dynamic rendering sans finalLayout). */
    void endExternal(BlazeTextures.BlazeTexture color, BlazeTextures.BlazeTexture depth) {
        layouts.put(color.image, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        layoutAspects.put(color.image, VK_IMAGE_ASPECT_COLOR_BIT);
        ring("external end " + color.image);
        if (depth != null) {
            layouts.put(depth.image, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            layoutAspects.put(depth.image, VK_IMAGE_ASPECT_DEPTH_BIT);
        }
    }

    void stage(AutoCloseable resource) {
        int target = activeSlot >= 0 ? activeSlot : lastSlot;
        if (target >= 0) {
            slots[target].graveyard.add(resource);
            return;
        }
        try {
            resource.close();
        } catch (Exception ignored) {
        }
    }

    private boolean anyFrameInFlight() {
        if (frameOpen || currentRenderPass != 0) {
            return true;
        }
        for (FrameSlot slot : slots) {
            if (slot.fencePending) {
                return true;
            }
        }
        return false;
    }

    private void enqueueDestroy(Runnable action) {
        int target = activeSlot >= 0 ? activeSlot : lastSlot;
        if (target < 0) {
            action.run();
            return;
        }
        FrameSlot slot = slots[target];
        synchronized (slot.pendingDestroy) {
            slot.pendingDestroy.add(action);
        }
    }

    boolean deferDestroy(Runnable action) {
        if (!anyFrameInFlight()) {
            return false;
        }
        enqueueDestroy(action);
        return true;
    }

    /** Destruction toujours differee jusqu'au prochain cleanup (apres attente GPU) : pas d'attente par ressource. */
    void destroyOrDefer(Runnable action) {
        enqueueDestroy(action);
    }
    private static void clearColor(VkClearColorValue value, int argb) {
        value.float32(0, ((argb >> 16) & 0xFF) / 255f).float32(1, ((argb >> 8) & 0xFF) / 255f)
                .float32(2, (argb & 0xFF) / 255f).float32(3, ((argb >>> 24) & 0xFF) / 255f);
    }

    @Override
    public RenderPass createRenderPass(Supplier<String> label, GpuTextureView colorView, OptionalInt clearColor) {
        return createRenderPass(label, colorView, clearColor, null, OptionalDouble.empty());
    }

    @Override
    public RenderPass createRenderPass(Supplier<String> label, GpuTextureView colorView, OptionalInt clearColor,
            GpuTextureView depthView, OptionalDouble clearDepth) {
        String name = null;
        try {
            name = label == null ? null : label.get();
            if (name != null && name.contains("panorama")) {
                BlazeTextures.MENU_SEEN = true;
            }
        } catch (Throwable ignored) {
        }
        if (NO_PASS) {
            return noopPass();
        }
        try {
            long pT = System.nanoTime();
            RenderPass created = beginPass(colorView, clearColor, depthView, clearDepth, name);
            Prof.passNs += System.nanoTime() - pT;
            Prof.passN++;
            return created;
        } catch (Throwable error) {
            if (frameLock.isHeldByCurrentThread()) {
                unlockFrame();
            }
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan createRenderPass : " + error, error));
            return noopPass();
        }
    }

    /** Passe de rendu ouverte par un module externe (Sodium) sur la cible courante : pas de clear. */
    RenderPass beginCustomPass(GpuTextureView colorView, GpuTextureView depthView) {
        return beginPass(colorView, OptionalInt.empty(), depthView, OptionalDouble.empty(), null);
    }

    RenderPass beginCustomPass(String tag, GpuTextureView colorView, GpuTextureView depthView) {
        return beginPass(colorView, OptionalInt.empty(), depthView, OptionalDouble.empty(), tag);
    }

    /** Passe Sodium reutilisable : garde la render pass ouverte si la cible suivante est identique. */
    void beginReusablePass(String tag, GpuTextureView colorView, GpuTextureView depthView) {
        BlazeTextures.BlazeTextureView cv = (BlazeTextures.BlazeTextureView) colorView;
        BlazeTextures.BlazeTextureView dv = depthView == null ? null : (BlazeTextures.BlazeTextureView) depthView;
        long colorAttachment;
        long depthAttachment;
        int width;
        int height;
        boolean reuse;
        lockFrame();
        try {
            colorAttachment = attachmentView(cv);
            depthAttachment = dv == null ? 0L : attachmentView(dv);
            width = cv.getWidth(0);
            height = cv.getHeight(0);
            reuse = lingeringPass != null && lingeringColor == colorAttachment
                    && lingeringDepth == depthAttachment && lingeringWidth == width && lingeringHeight == height;
            if (reuse) {
                Prof.sodiumMerges++;
            }
        } finally {
            unlockFrame();
        }
        if (reuse) {
            return;
        }
        closeLingeringPass();
        RenderPass pass = beginCustomPass(tag, colorView, depthView);
        if (pass instanceof BlazePass blazePass) {
            lingeringPass = blazePass;
            lingeringColor = blazePass.colorAttachmentId;
            lingeringDepth = blazePass.depthAttachmentId;
            lingeringWidth = blazePass.width;
            lingeringHeight = blazePass.height;
        }
    }

    /** Ferme la render pass Sodium laissee ouverte (a appeler avant toute autre commande hors render pass). */
    void closeLingeringPass() {
        BlazePass pass = lingeringPass;
        if (pass == null) {
            return;
        }
        lingeringPass = null;
        try {
            pass.close();
        } catch (Throwable ignored) {
        }
    }

    /** Fermeture logique d'une passe : la VkRenderPass reste ouverte pour fusionner la passe suivante. */
    void closePassDeferred(BlazePass pass) {
        if (pass.isEnded()) {
            return;
        }
        if (deferredUploads.isEmpty()) {
            deferredPass = pass;
            return;
        }
        endPassNow(pass);
    }

    /**
     * Termine reellement la VkRenderPass. Les alias (deferredPass / lingeringPass) sont nettoyes AVANT
     * d'executer les uploads differes : leur lambda appelle frame() -> finalizeDeferredPass(), qui ne doit
     * jamais retrouver cette passe (double vkCmdEndRenderPass = crash natif amdvlk).
     */
    private void endPassNow(BlazePass pass) {
        if (deferredPass == pass) {
            deferredPass = null;
        }
        if (lingeringPass == pass) {
            lingeringPass = null;
        }
        if (!pass.markEnded()) {
            Prof.doubleEndSkip++;
            ring("endPassNow ignore : passe deja terminee");
            return;
        }
        try {
            vkCmdEndRenderPass(pass.cmd);
            gpuEndPass();
        } finally {
            endRenderPass();
        }
    }

    /** Termine la render pass Vulkan laissee ouverte (passe incompatible, commande hors passe, fin de frame). */
    void finalizeDeferredPass() {
        if (deferredPass == null) {
            return;
        }
        if (frameLock.isHeldByCurrentThread()) {
            finalizeDeferredPassLocked();
        } else {
            lockFrame();
            try {
                finalizeDeferredPassLocked();
            } finally {
                unlockFrame();
            }
        }
    }

    private void finalizeDeferredPassLocked() {
        BlazePass pass = deferredPass;
        if (pass == null) {
            return;
        }
        deferredPass = null;
        endPassNow(pass);
    }

    private RenderPass beginPass(GpuTextureView colorView, OptionalInt clearColor,
            GpuTextureView depthView, OptionalDouble clearDepth, String tag) {
        countPass();
        closeLingeringPass();
        lockFrame();
        BlazeTextures.BlazeTextureView cv = (BlazeTextures.BlazeTextureView) colorView;
        BlazeTextures.BlazeTexture ct = cv.texture;
        BlazeTextures.BlazeTexture dt = null;
        BlazeTextures.BlazeTextureView dv = null;
        long depthAttachment = 0L;
        if (depthView != null) {
            dv = (BlazeTextures.BlazeTextureView) depthView;
            dt = dv.texture;
            depthAttachment = attachmentView(dv);
        }
        int width = cv.getWidth(0);
        int height = cv.getHeight(0);
        int depthFormat = dt == null ? 0 : dt.vkFormat;
        boolean clearC = clearColor.isPresent();
        boolean clearD = dt != null && clearDepth.isPresent();
        long colorAttachment = attachmentView(cv);
        if (deferredPass != null && !clearC && !clearD && !stagingDirty && deferredUploads.isEmpty()) {
            BlazePass previous = deferredPass;
            long depthImage = dt == null ? 0L : dt.image;
            if (previous.colorImage == ct.image && previous.colorAttachmentId == colorAttachment
                    && previous.depthImage == depthImage && previous.depthAttachmentId == depthAttachment
                    && previous.width == width && previous.height == height
                    && previous.colorFormat == ct.vkFormat && previous.depthFormat == depthFormat) {
                BlazePass merged = new BlazePass(this, previous.cmd, width, height, ct.vkFormat, depthFormat, previous);
                merged.targetLabel = ct.getLabel();
                merged.renderPassHandle = previous.renderPassHandle;
                merged.colorImage = ct.image;
                merged.colorAttachmentId = colorAttachment;
                merged.depthImage = depthImage;
                merged.depthAttachmentId = depthAttachment;
                targetColor = ct;
                targetColorView = cv;
                targetDepth = dt;
                targetDepthView = dv;
                deferredPass = merged;
                return merged;
            }
        }
        finalizeDeferredPassLocked();
        flushStagingBarrier();
        if (Blaze.traceEnabled()) {
            Blaze.trace("render pass " + width + "x" + height + " -> " + ct.getLabel());
        }
        if (passCount++ == 0) {
            LOG.info("Blaze3D Vulkan : premiere render pass " + width + "x" + height);
        }
        targetColor = ct;
        targetColorView = cv;
        targetDepth = dt;
        targetDepthView = dv;
        long renderPass = renderPassFor(ct.vkFormat, depthFormat, clearC, clearD);
        VkCommandBuffer buffer = frame();
        transition(ct.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        if (dt != null) {
            transition(dt.image, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        }
        long fb = framebuffer(renderPass, colorAttachment, depthAttachment, width, height);
        if (GPU_TIME) {
            gpuBeginPass((tag == null || tag.isBlank() ? "" : tag + " / ") + ct.getLabel()
                    + " " + width + "x" + height + (clearC ? " C" : "") + (clearD ? " D" : ""));
        }
        try (MemoryStack stack = stackPush()) {
            VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(renderPass).framebuffer(fb)
                    .renderArea(a -> a.offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height)));
            if (clearC || clearD) {
                int clearCount = dt != null ? 2 : 1;
                VkClearValue.Buffer clearValues = VkClearValue.calloc(clearCount, stack);
                if (clearC) {
                    clearColor(clearValues.get(0).color(), clearColor.getAsInt());
                }
                if (clearD) {
                    clearValues.get(1).depthStencil().depth((float) clearDepth.getAsDouble()).stencil(0);
                }
                begin.pClearValues(clearValues);
            }
            vkCmdBeginRenderPass(buffer, begin, VK_SUBPASS_CONTENTS_INLINE);
        }
        layouts.put(ct.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        if (dt != null) {
            layouts.put(dt.image, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        }
        beginRenderPass(renderPass);
        if (GTRACE && (ct.getLabel().contains("UI items atlas") || (tag != null && tag.toLowerCase().contains("glint")))) {
            LOG.info("Blaze3D gtr: pass tag=" + tag + " target=" + ct.getLabel() + " depth="
                    + (dt == null ? "none" : dt.getLabel()) + " clearC=" + clearC + " clearD=" + clearD);
        }
        if (RING_ENABLED) {
            ring("pass " + width + "x" + height + " fmt " + ct.vkFormat + " depth " + depthFormat + " rp " + renderPass
                    + " fb " + fb + " colorView " + attachmentView(cv) + " depthView " + depthAttachment
                    + " colorImg " + ct.image + " depthImg " + (dt == null ? 0L : dt.image)
                    + " label " + ct.getLabel());
        }
        if (System.getenv("XALVULKAN_BLAZE_DEBUGTRI") != null) {
            BlazeDebugTriangle.draw(buffer, renderPass, width, height);
        }
        BlazePass created = new BlazePass(this, buffer, width, height, ct.vkFormat, depthFormat);
        created.targetLabel = ct.getLabel();
        created.renderPassHandle = renderPass;
        created.colorImage = ct.image;
        created.colorAttachmentId = colorAttachment;
        created.depthImage = dt == null ? 0L : dt.image;
        created.depthAttachmentId = depthAttachment;
        return created;
    }

    @Override
    public void clearColorTexture(GpuTexture texture, int color) {
        if (RING_ENABLED) {
            Blaze.trace("clear color " + texture.getLabel() + " " + Integer.toHexString(color));
        }
        lockFrame();
        try {
            clearColorTextureLocked(texture, color);
        } finally {
            unlockFrame();
        }
    }

    private void clearColorTextureLocked(GpuTexture texture, int color) {
        BlazeTextures.BlazeTexture t = (BlazeTextures.BlazeTexture) texture;
        transition(t.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkClearColorValue value = VkClearColorValue.calloc(stack);
            clearColor(value, color);
            vkCmdClearColorImage(frame(), t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, value,
                    VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0).levelCount(VK_REMAINING_MIP_LEVELS).baseArrayLayer(0).layerCount(1));
        }
        if ((t.usage() & BlazeState.TEXTURE_BINDING) != 0) {
            transition(t.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture color, int colorValue, GpuTexture depth, double depthValue) {
        clearColorTexture(color, colorValue);
        clearDepthTexture(depth, depthValue);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture color, int colorValue, GpuTexture depth, double depthValue,
            int x, int y, int width, int height) {
        if (!(color instanceof BlazeTextures.BlazeTexture ct)
                || (depth != null && !(depth instanceof BlazeTextures.BlazeTexture))) {
            clearColorTexture(color, colorValue);
            clearDepthTexture(depth, depthValue);
            return;
        }
        int texW = ct.getWidth(0);
        int texH = ct.getHeight(0);
        if (x <= 0 && y <= 0 && width >= texW && height >= texH) {
            clearColorTexture(color, colorValue);
            clearDepthTexture(depth, depthValue);
            return;
        }
        BlazeTextures.BlazeTexture dt = (BlazeTextures.BlazeTexture) depth;
        lockFrame();
        try {
            closeLingeringPass();
            finalizeDeferredPassLocked();
            if (currentRenderPass != 0) {
                return;
            }
            Blaze.trace("clear region " + ct.getLabel() + " " + x + "," + y + " " + width + "x" + height);
            int depthFormat = dt == null ? 0 : dt.vkFormat;
            long renderPass = renderPassFor(ct.vkFormat, depthFormat, false, false);
            VkCommandBuffer buffer = frame();
            flushStagingBarrier();
            transition(ct.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            long depthAttachment = 0L;
            if (dt != null) {
                transition(dt.image, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
                depthAttachment = attachmentViewFor(dt);
            }
            long fb = framebuffer(renderPass, attachmentViewFor(ct), depthAttachment, texW, texH);
            // y est en convention GL (0 en bas) ; notre rendu est stocke a l'envers (viewport positif +
            // flip V au present) : la ligne Vulkan vaut donc directement y (pas d'inversion VulkanMod).
            int yVk = Math.max(0, Math.min(texH - height, y));
            if (GTRACE) {
                LOG.info("Blaze3D gtr: clearRegion " + ct.getLabel() + " x=" + x + " y=" + y + " w=" + width
                        + " h=" + height + " tex=" + texW + "x" + texH + " yVk=" + yVk);
            }
            try (MemoryStack stack = stackPush()) {
                VkRect2D.Buffer full = VkRect2D.calloc(1, stack);
                full.get(0).offset(o -> o.x(0).y(0)).extent(e -> e.width(texW).height(texH));
                vkCmdSetScissor(buffer, 0, full);
                VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                        .renderPass(renderPass).framebuffer(fb)
                        .renderArea(a -> a.offset(o -> o.x(0).y(0)).extent(e -> e.width(texW).height(texH)));
                gpuBeginPass("clear-region " + ct.getLabel() + " " + width + "x" + height);
                vkCmdBeginRenderPass(buffer, begin, VK_SUBPASS_CONTENTS_INLINE);
                VkClearAttachment.Buffer clears = VkClearAttachment.calloc(dt != null ? 2 : 1, stack);
                clears.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).colorAttachment(0);
                clearColor(clears.get(0).clearValue().color(), colorValue);
                if (dt != null) {
                    clears.get(1).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).colorAttachment(1)
                            .clearValue().depthStencil().depth((float) depthValue).stencil(0);
                }
                VkClearRect.Buffer rect = VkClearRect.calloc(1, stack);
                rect.get(0).rect(r -> r.offset(o -> o.x(x).y(yVk)).extent(e -> e.width(width).height(height)));
                rect.get(0).baseArrayLayer(0).layerCount(1);
                vkCmdClearAttachments(buffer, clears, rect);
                vkCmdEndRenderPass(buffer);
                gpuEndPass();
            }
            layouts.put(ct.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (dt != null) {
                layouts.put(dt.image, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            }
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan clear region : " + error, error));
        } finally {
            unlockFrame();
        }
    }

    @Override
    public void clearDepthTexture(GpuTexture texture, double depth) {
        if (texture == null) {
            return;
        }
        Blaze.trace("clear depth " + texture.getLabel() + " " + depth);
        lockFrame();
        try {
            clearDepthTextureLocked(texture, depth);
        } finally {
            unlockFrame();
        }
    }

    private void clearDepthTextureLocked(GpuTexture texture, double depth) {
        BlazeTextures.BlazeTexture t = (BlazeTextures.BlazeTexture) texture;
        transition(t.image, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_GENERAL);
        try (MemoryStack stack = stackPush()) {
            VkClearDepthStencilValue value = VkClearDepthStencilValue.calloc(stack)
                    .depth((float) depth).stencil(0);
            vkCmdClearDepthStencilImage(frame(), t.image, VK_IMAGE_LAYOUT_GENERAL, value,
                    VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT)
                            .baseMipLevel(0).levelCount(VK_REMAINING_MIP_LEVELS).baseArrayLayer(0).layerCount(1));
        }
        if ((t.usage() & BlazeState.TEXTURE_BINDING) != 0) {
            transition(t.image, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL);
        }
    }
    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        if (!(slice.buffer() instanceof BlazeResources.BlazeBuffer buffer)) {
            foreign("writeToBuffer");
            return;
        }
        long pT = System.nanoTime();
        try {
            int length = (int) Math.min(data.remaining(), slice.length());
            long dstOffset = slice.offset();
            if (length <= 0) {
                return;
            }
            int usage = buffer.usage();
            boolean geometry = (usage & (BlazeState.BUFFER_VERTEX | BlazeState.BUFFER_INDEX)) != 0;
            if (!STAGE_WRITE) {
                if (geometry && dstOffset == 0L && length <= DIRECT_WRITE_MAX && activeSlot >= 0
                        && writeShadowed(buffer, length, data)) {
                    return;
                }
                if ((usage & BlazeState.BUFFER_INDIRECT) != 0 && currentRenderPass == 0
                        && (dstOffset & 3L) == 0 && (length & 3) == 0 && stageToBuffer(buffer, dstOffset, length, data)) {
                    return;
                }
                writeHost(buffer, dstOffset, length, data, geometry);
                return;
            }
            if (currentRenderPass == 0 && (dstOffset & 3L) == 0 && (length & 3) == 0
                    && stageToBuffer(buffer, dstOffset, length, data)) {
                return;
            }
            writeHost(buffer, dstOffset, length, data, true);
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan writeToBuffer : " + error, error));
        } finally {
            Prof.writeNs += System.nanoTime() - pT;
            Prof.writeN++;
        }
    }

    /**
     * Approche VulkanMod : octets copies dans l'arene de staging (memoire hote) puis vkCmdCopyBuffer
     * enregistre dans le command buffer de la frame -> l'ordre copie/draw est garanti par le GPU, plus
     * d'ombre ni de recopie du buffer complet. Renvoie faux (repli copie CPU + ombre) si l'arene est
     * pleine ; l'appelant ne l'utilise pas si un render pass est ouvert (barriere interdite dedans).
     */
    /** Reserve {@code length} octets dans l'arene de staging de la frame (alignee 16) ; -1 si pleine. */
    private long stagingAlloc(int length) {
        frame();
        FrameSlot slot = slots[activeSlot];
        if (slot.staging == null) {
            slot.staging = new BlazeResources.BlazeBuffer(context,
                    BlazeState.BUFFER_COPY_SRC | BlazeState.BUFFER_COPY_DST, STAGING_BYTES, null);
        }
        long aligned = (slot.stagingCursor + 15L) & ~15L;
        if (aligned + length > slot.staging.size()) {
            return -1L;
        }
        slot.stagingCursor = aligned + length;
        return aligned;
    }

    private boolean stageToBuffer(BlazeResources.BlazeBuffer buffer, long dstOffset, int length, ByteBuffer data) {
        if (length > STAGING_BYTES) {
            return false;
        }
        long aligned = stagingAlloc(length);
        if (aligned < 0L) {
            return false;
        }
        FrameSlot slot = slots[activeSlot];
        ByteBuffer src = data.duplicate();
        src.limit(src.position() + length);
        ByteBuffer dst = slot.staging.view.duplicate();
        dst.position((int) aligned);
        dst.put(src);
        VkCommandBuffer cb = frame();
        try (MemoryStack stack = stackPush()) {
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            region.get(0).srcOffset(aligned).dstOffset(dstOffset).size(length);
            vkCmdCopyBuffer(cb, slot.staging.buffer, buffer.buffer, region);
        }
        stagingDirty = true;
        Prof.stagingN++;
        // La copie GPU ecrit le buffer destination : toute ombre CPU devient caduque.
        buffer.shadowGen[0] = -1L;
        buffer.shadowGen[1] = -1L;
        buffer.shadowGen[2] = -1L;
        buffer.shadowGen[3] = -1L;
        return true;
    }

    /** Une seule barriere pour toutes les copies de staging enregistrees (au lieu d'une par copie). */
    void flushStagingBarrier() {
        if (!stagingDirty || !frameOpen) {
            return;
        }
        stagingDirty = false;
        try (MemoryStack stack = stackPush()) {
            VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
            barrier.get(0).sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_INDEX_READ_BIT
                            | VK_ACCESS_UNIFORM_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT
                            | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            vkCmdPipelineBarrier(frame(), VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                            | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                            | VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    0, barrier, null, null);
        }
    }

    /**
     * Copie CPU source -> staging du slot courant -> vkCmdCopyBuffer vers destination dans la frame
     * courante : l'ordre GPU garantit que les frames precedentes lisent encore leurs anciennes donnees,
     * sans attendre leurs fences (contrairement a un memCopy CPU dans le buffer destination).
     */
    boolean stageBufferCopy(BlazeResources.BlazeBuffer source, long sourceOffset,
            BlazeResources.BlazeBuffer destination, long destinationOffset, int length) {
        lockFrame();
        try {
            closeLingeringPass();
            finalizeDeferredPassLocked();
            if (currentRenderPass != 0) {
                Prof.stageFailPass++;
                return false;
            }
            if (source.view == null || destination.view == null || length <= 0
                    || sourceOffset < 0L || destinationOffset < 0L
                    || sourceOffset + length > source.view.capacity()
                    || destinationOffset + length > destination.view.capacity()) {
                Prof.stageFailBounds++;
                return false;
            }
            long aligned = stagingAlloc(length);
            if (aligned < 0L) {
                Prof.stageFailArena++;
                return false;
            }
            FrameSlot slot = slots[activeSlot];
            ByteBuffer src = source.view.duplicate();
            src.position((int) sourceOffset).limit((int) (sourceOffset + length));
            ByteBuffer dst = slot.staging.view.duplicate();
            dst.position((int) aligned);
            dst.put(src);
            VkCommandBuffer cb = frame();
            try (MemoryStack stack = stackPush()) {
                VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
                region.get(0).srcOffset(aligned).dstOffset(destinationOffset).size(length);
                vkCmdCopyBuffer(cb, slot.staging.buffer, destination.buffer, region);
                VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
                barrier.get(0).sType(VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                        .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_INDEX_READ_BIT
                                | VK_ACCESS_UNIFORM_READ_BIT | VK_ACCESS_SHADER_READ_BIT
                                | VK_ACCESS_INDIRECT_COMMAND_READ_BIT)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .buffer(destination.buffer).offset(destinationOffset).size(length);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                                | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                                | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        0, null, barrier, null);
            }
            Prof.stagingN++;
            Prof.stageCopyOk++;
            destination.shadowGen[0] = -1L;
            destination.shadowGen[1] = -1L;
            destination.shadowGen[2] = -1L;
            destination.shadowGen[3] = -1L;
            return true;
        } finally {
            unlockFrame();
        }
    }

    /** Reserve {@code need} octets (alignes 256) dans l'arene d'ombres du slot ; cree une arene si besoin. */
    private long snapshotArenaAlloc(FrameSlot slot, long need) {
        if (need <= 0L || need > SNAPSHOT_BYTES - 256L) {
            return -1L;
        }
        long aligned = (slot.snapshotCursor + 255L) & ~255L;
        if (slot.uniformSnapshot == null || aligned + need > slot.uniformSnapshot.size()) {
            if (slot.uniformSnapshot != null) {
                slot.graveyard.add(slot.uniformSnapshot);
                snapshotsThisFrame++;
            }
            slot.uniformSnapshot = new BlazeResources.BlazeBuffer(context,
                    BlazeState.BUFFER_UNIFORM | BlazeState.BUFFER_MAP_WRITE | BlazeState.BUFFER_VERTEX | BlazeState.BUFFER_INDEX,
                    SNAPSHOT_BYTES, null);
            slot.snapshotCursor = 0L;
            aligned = 0L;
            slot.snapshotDst = null;
        }
        slot.snapshotCursor = aligned + need;
        return aligned;
    }

    /** Ecriture CPU simple (uniformes, buffers non geometriques) : snapshot paresseux au setUniform. */
    private void writeHost(BlazeResources.BlazeBuffer buffer, long dstOffset, int length, ByteBuffer data,
            boolean wholeShadow) {
        ByteBuffer target = buffer.view.duplicate();
        target.position((int) dstOffset);
        ByteBuffer source = data.duplicate();
        source.limit(source.position() + length);
        target.put(source);
        buffer.cpuGeneration++;
        buffer.cpuWrittenEpoch = cpuWrittenEpoch;
        if (wholeShadow) {
            snapshotBuffer(buffer);
        }
    }

    /**
     * Ecriture directe d'un buffer geometrique (vertex/index, offset 0) : octets copies dans l'arene
     * d'ombres du slot (bind ulterieur sur cette ombre, comme mapBuffer) et dans la memoire du buffer.
     * Aucun vkCmdCopyBuffer : les passes consecutives peuvent rester ouvertes pour fusion.
     */
    private boolean writeShadowed(BlazeResources.BlazeBuffer buffer, int length, ByteBuffer data) {
        int slotIndex = activeSlot;
        if (slotIndex < 0) {
            return false;
        }
        FrameSlot slot = slots[slotIndex];
        if (length <= 65536 && (buffer.usage() & BlazeState.BUFFER_INDEX) != 0
                && (buffer.usage() & BlazeState.BUFFER_VERTEX) == 0
                && buffer.shadowEpoch[slotIndex] == slot.shadowEpoch
                && buffer.shadowGen[slotIndex] == buffer.cpuGeneration && buffer.shadowHandle[slotIndex] != 0L) {
            idxCalls++;
            int oldLen = buffer.shadowLength[slotIndex];
            int cap = buffer.shadowCapacity[slotIndex];
            boolean canExtend = length <= oldLen
                    || buffer.shadowHandle[slotIndex] == slot.uniformSnapshot.buffer;
            if (length <= cap && canExtend) {
                int common = Math.min(oldLen, length);
                if (samePrefix(buffer, common, data)) {
                    if (length > oldLen) {
                        extendShadow(slot, buffer, slotIndex, oldLen, length, data);
                        buffer.shadowLength[slotIndex] = length;
                    }
                    idxReuse++;
                    buffer.cpuWrittenEpoch = cpuWrittenEpoch;
                    return true;
                }
                idxPrefixMiss++;
            } else {
                idxBucketMiss++;
            }
        }
        boolean indexOnly = (buffer.usage() & BlazeState.BUFFER_INDEX) != 0
                && (buffer.usage() & BlazeState.BUFFER_VERTEX) == 0;
        long need = indexOnly ? ((long) length + 1023L) & ~1023L : ((long) length + 255L) & ~255L;
        long aligned = snapshotArenaAlloc(slot, need);
        if (aligned < 0L) {
            return false;
        }
        ByteBuffer dst = slot.snapshotDst;
        if (dst == null) {
            dst = slot.uniformSnapshot.view.duplicate();
            slot.snapshotDst = dst;
        }
        dst.limit(dst.capacity());
        dst.position((int) aligned);
        ByteBuffer shadowSrc = data.duplicate();
        shadowSrc.limit(shadowSrc.position() + length);
        dst.put(shadowSrc);
        ByteBuffer target = buffer.view.duplicate();
        target.position(0);
        ByteBuffer hostSrc = data.duplicate();
        hostSrc.limit(hostSrc.position() + length);
        target.put(hostSrc);
        buffer.cpuGeneration++;
        buffer.cpuWrittenEpoch = cpuWrittenEpoch;
        buffer.shadowEpoch[slotIndex] = slot.shadowEpoch;
        buffer.shadowGen[slotIndex] = buffer.cpuGeneration;
        buffer.shadowHandle[slotIndex] = slot.uniformSnapshot.buffer;
        buffer.shadowOffset[slotIndex] = aligned;
        buffer.shadowLength[slotIndex] = length;
        buffer.shadowCapacity[slotIndex] = indexOnly ? (int) need : 0;
        return true;
    }

    /** Etend une ombre d'index existante (meme bucket 256 o) pour les octets supplementaires. */
    private void extendShadow(FrameSlot slot, BlazeResources.BlazeBuffer buffer, int slotIndex,
            int oldLen, int length, ByteBuffer data) {
        long aligned = buffer.shadowOffset[slotIndex];
        ByteBuffer dst = slot.snapshotDst;
        if (dst == null) {
            dst = slot.uniformSnapshot.view.duplicate();
            slot.snapshotDst = dst;
        }
        dst.limit(dst.capacity());
        dst.position((int) aligned + oldLen);
        ByteBuffer src = data.duplicate();
        src.position(src.position() + oldLen);
        src.limit(src.position() + (length - oldLen));
        dst.put(src);
        ByteBuffer target = buffer.view.duplicate();
        target.position(oldLen);
        ByteBuffer src2 = data.duplicate();
        src2.position(src2.position() + oldLen);
        src2.limit(src2.position() + (length - oldLen));
        target.put(src2);
    }

    private static boolean samePrefix(BlazeResources.BlazeBuffer buffer, int length, ByteBuffer data) {
        if (length <= 0) {
            return true;
        }
        ByteBuffer existing = buffer.copyView();
        if (existing.capacity() < length) {
            return false;
        }
        existing.limit(length);
        existing.position(0);
        ByteBuffer src = data.duplicate();
        if (src.remaining() < length) {
            return false;
        }
        src.limit(src.position() + length);
        return existing.mismatch(src) < 0;
    }

    private static final long SHADOW_MAX_BYTES = 8L * 1024 * 1024;
    private static long shadowPerfCalls;
    private static long shadowPerfBytes;
    private static long idxCalls, idxReuse, idxBucketMiss, idxPrefixMiss;
    private static int shadowPerfAllocs;
    private static int shadowPerfFrames;
    static long perfDraws;
    static long perfSets;
    static long perfUpdateDesc;
    static long perfSnapshots;
    static long perfSubmits;
    static long perfBinds;

    private int cpuWrittenEpoch = 1;

    /** Vrai si ce buffer a recu une ecriture CPU (mapBuffer ou repli) depuis la fin de la frame precedente. */
    boolean cpuWritten(BlazeResources.BlazeBuffer buffer) {
        return buffer.cpuWrittenEpoch == cpuWrittenEpoch;
    }

    /** Vrai si ce buffer a deja ete ecrit par mapping : son contenu peut changer sans writeToBuffer. */
    boolean wasMapped(BlazeResources.BlazeBuffer buffer) {
        return buffer.everMapped;
    }

    /**
     * Copie l'etat du buffer dans l'arene de la frame : le jeu reecrit le meme buffer "immediate" pour chaque
     * entite/item de la frame ; avec le lotissement, les draws deja enregistres doivent garder leurs vertices.
     */
    private void snapshotBuffer(BlazeResources.BlazeBuffer source) {
        long pT = System.nanoTime();
        snapshotBuffer0(source);
        Prof.shadowNs += System.nanoTime() - pT;
        Prof.shadowN++;
        Prof.sumSnaps++;
    }

    private void snapshotBuffer0(BlazeResources.BlazeBuffer source) {
        if (activeSlot < 0 || source.view == null || source.size() <= 0L || source.size() > SHADOW_MAX_BYTES) {
            return;
        }
        int slotIndex = activeSlot;
        FrameSlot slot = slots[slotIndex];
        long need = (source.size() + 255L) & ~255L;
        shadowPerfCalls++;
        perfSnapshots++;
        shadowPerfBytes += need;
        long aligned = (slot.snapshotCursor + 255L) & ~255L;
        if (slot.uniformSnapshot == null || aligned + need > slot.uniformSnapshot.size()) {
            shadowPerfAllocs++;
            if (slot.uniformSnapshot != null) {
                slot.graveyard.add(slot.uniformSnapshot);
                snapshotsThisFrame++;
            }
            slot.uniformSnapshot = new BlazeResources.BlazeBuffer(context,
                    BlazeState.BUFFER_UNIFORM | BlazeState.BUFFER_MAP_WRITE | BlazeState.BUFFER_VERTEX | BlazeState.BUFFER_INDEX,
                    SNAPSHOT_BYTES, null);
            slot.snapshotCursor = 0L;
            aligned = 0L;
            slot.snapshotDst = null;
        }
        int length = (int) source.size();
        ByteBuffer src = source.copyView();
        src.limit(src.capacity());
        src.position(0).limit(length);
        ByteBuffer dst = slot.snapshotDst;
        if (dst == null) {
            dst = slot.uniformSnapshot.view.duplicate();
            slot.snapshotDst = dst;
        }
        dst.limit(dst.capacity());
        dst.position((int) aligned);
        dst.put(src);
        slot.snapshotCursor = aligned + need;
        source.shadowEpoch[slotIndex] = slot.shadowEpoch;
        source.shadowGen[slotIndex] = source.cpuGeneration;
        source.shadowHandle[slotIndex] = slot.uniformSnapshot.buffer;
        source.shadowOffset[slotIndex] = aligned;
        int whole = (int) Math.min(Integer.MAX_VALUE, source.size());
        source.shadowLength[slotIndex] = whole;
        source.shadowCapacity[slotIndex] = whole;
    }

    /** Ombre valide dans le slot courant : meme frame du slot et meme generation d'ecriture CPU. */
    boolean shadowValid(BlazeResources.BlazeBuffer source) {
        int i = activeSlot;
        return i >= 0 && source.shadowEpoch[i] == slots[i].shadowEpoch
                && source.shadowGen[i] == source.cpuGeneration && source.shadowHandle[i] != 0L;
    }

    /** Buffer d'ombre (arene) a lier pour ce buffer, ou le buffer lui-meme. */
    long shadowHandle(BlazeResources.BlazeBuffer source) {
        return shadowValid(source) ? source.shadowHandle[activeSlot] : source.buffer;
    }

    /** Offset dans le buffer d'ombre, 0 sans ombre. */
    long shadowOffset(BlazeResources.BlazeBuffer source) {
        return shadowValid(source) ? source.shadowOffset[activeSlot] : 0L;
    }

    /** Vue CPU de l'arene qui contient l'ombre d'un buffer (diagnostic). */
    java.nio.ByteBuffer vertexShadowView(BlazeResources.BlazeBuffer source) {
        return shadowValid(source) ? slots[activeSlot].uniformSnapshot.view : null;
    }

    /**
     * Snapshot a la demande (buffers ecrits par CPU sans writeToBuffer) : une seule copie par generation
     * d'ecriture et par slot, les binds repetes d'un meme buffer reutilisent l'ombre de la frame.
     */
    void shadowNow(BlazeResources.BlazeBuffer source) {
        if (activeSlot < 0) {
            return;
        }
        FrameSlot slot = slots[activeSlot];
        if (source.shadowEpoch[activeSlot] == slot.shadowEpoch && source.shadowGen[activeSlot] == source.cpuGeneration
                && source.shadowHandle[activeSlot] != 0L) {
            return;
        }
        snapshotBuffer(source);
    }

    /** Buffer cree par un autre backend (GL) : repli propre au lieu d'une exception. */
    private static void foreign(String operation) {
        Blaze.fail(new IllegalStateException("Blaze3D Vulkan " + operation
                + " sur un buffer cree par un autre backend"));
    }

    private static GpuBuffer.MappedView detached(long length) {
        ByteBuffer scratch = ByteBuffer.allocateDirect((int) Math.max(16L, Math.min(length, 1L << 20)));
        return new GpuBuffer.MappedView() {
            @Override
            public ByteBuffer data() {
                return scratch;
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBuffer buffer, boolean read, boolean write) {
        return mapBuffer(buffer.slice(), read, write);
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBufferSlice slice, boolean read, boolean write) {
        if (!(slice.buffer() instanceof BlazeResources.BlazeBuffer buffer)) {
            foreign("mapBuffer");
            return detached(slice.length());
        }
        ByteBuffer view = buffer.view.duplicate();
        view.order(java.nio.ByteOrder.nativeOrder());
        buffer.everMapped = true;
        buffer.cpuWrittenEpoch = cpuWrittenEpoch;
        buffer.cpuGeneration++;
        Prof.mapN++;
        int offset = (int) slice.offset();
        view.position(offset);
        view.limit((int) Math.min(buffer.view.capacity(), offset + slice.length()));
        return new GpuBuffer.MappedView() {
            @Override
            public ByteBuffer data() {
                return view;
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        if (!(source.buffer() instanceof BlazeResources.BlazeBuffer from)
                || !(destination.buffer() instanceof BlazeResources.BlazeBuffer to)) {
            foreign("copyToBuffer");
            return;
        }
        ByteBuffer src = from.view.duplicate();
        src.position((int) source.offset());
        src.limit((int) Math.min(from.view.capacity(), source.offset() + source.length()));
        to.view.duplicate().position((int) destination.offset()).put(src);
        to.cpuGeneration++;
    }

    @Override
    public void writeToTexture(GpuTexture texture, NativeImage image) {
        writeToTexture(texture, image, 0, 0, 0, 0, image.getWidth(), image.getHeight(), 0, 0);
    }

    @Override
    public void writeToTexture(GpuTexture texture, NativeImage image, int mipLevel, int depthOrLayer,
            int x, int y, int width, int height, int sourceX, int sourceY) {
        if (uploadCount++ % 512 == 0) {
            LOG.info("Blaze3D Vulkan : upload #" + uploadCount + " (" + width + "x" + height
                    + ", mip " + mipLevel + ")");
        }
        try {
            if (Blaze.traceEnabled() && writeTrace++ < 8) {
                Blaze.trace("writeToTexture image " + width + "x" + height + " at " + x + "," + y + " src "
                        + sourceX + "," + sourceY + " -> " + texture.getLabel());
            }
            BlazeTextures.BlazeTexture target = (BlazeTextures.BlazeTexture) texture;
            upload(target, mipLevel, depthOrLayer, x, y, width, height,
                    argbPixels(image, sourceX, sourceY, width, height, target.getFormat().pixelSize()));
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan writeToTexture : " + error, error));
        }
    }

    @Override
    public void writeToTexture(GpuTexture texture, ByteBuffer data, NativeImage.Format format, int mipLevel,
            int depthOrLayer, int x, int y, int width, int height) {
        try {
            if (Blaze.traceEnabled() && writeTrace++ < 8) {
                Blaze.trace("writeToTexture buffer fmt=" + format + " " + width + "x" + height + " at "
                        + x + "," + y + " -> " + texture.getLabel());
            }
            BlazeTextures.BlazeTexture target = (BlazeTextures.BlazeTexture) texture;
            upload(target, mipLevel, depthOrLayer, x, y, width, height,
                    convertPixels(data, format, width, height, target.getFormat().pixelSize()));
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan writeToTexture : " + error, error));
        }
    }

    /** Extrait un rectangle d'une NativeImage vers RGBA8 ou RED8 (lecture pixel par pixel, sans copie globale). */
    static ByteBuffer argbPixels(NativeImage image, int sourceX, int sourceY, int width, int height,
            int bpp) {
        ByteBuffer out = ByteBuffer.allocateDirect(width * height * bpp);
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                int argb = image.getPixel(sourceX + col, sourceY + row);
                if (bpp == 4) {
                    out.put((byte) (argb >> 16)).put((byte) (argb >> 8)).put((byte) argb)
                            .put((byte) (argb >>> 24));
                } else {
                    out.put((byte) (argb >> 16));
                }
            }
        }
        out.flip();
        return out;
    }

    /** Convertit des pixels au format NativeImage donne vers RGBA8 ou RED8 (offsets de Format en bits). */
    private static ByteBuffer convertPixels(ByteBuffer data, NativeImage.Format format, int width, int height,
            int bpp) {
        int components = Math.max(1, format.components());
        ByteBuffer src = data.duplicate();
        int base = src.position();
        int redShift = format.hasRed() ? format.redOffset() >> 3 : -1;
        int greenShift = format.hasGreen() ? format.greenOffset() >> 3 : -1;
        int blueShift = format.hasBlue() ? format.blueOffset() >> 3 : -1;
        int lumShift = format.hasLuminance() ? format.luminanceOffset() >> 3 : -1;
        int alphaShift = format.hasAlpha() ? format.alphaOffset() >> 3 : -1;
        if (components == 4 && redShift == 0 && greenShift == 1 && blueShift == 2 && alphaShift == 3) {
            byte[] copy = new byte[width * height * 4];
            src.get(copy);
            if (bpp == 4) {
                return wrapDirect(copy);
            }
            ByteBuffer out = ByteBuffer.allocateDirect(width * height);
            for (int i = 0; i < width * height; i++) {
                out.put(copy[i * 4]);
            }
            out.flip();
            return out;
        }
        ByteBuffer out = ByteBuffer.allocateDirect(width * height * bpp);
        for (int i = 0; i < width * height; i++) {
            int p = base + i * components;
            int lum = lumShift >= 0 ? src.get(p + lumShift) & 0xFF : 0;
            int r = redShift >= 0 ? src.get(p + redShift) & 0xFF : lum;
            if (bpp == 4) {
                int g = greenShift >= 0 ? src.get(p + greenShift) & 0xFF : lum;
                int b = blueShift >= 0 ? src.get(p + blueShift) & 0xFF : lum;
                int a = alphaShift >= 0 ? src.get(p + alphaShift) & 0xFF : 255;
                out.put((byte) r).put((byte) g).put((byte) b).put((byte) a);
            } else {
                out.put((byte) r);
            }
        }
        out.flip();
        return out;
    }

    private static ByteBuffer wrapDirect(byte[] data) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(data.length);
        buffer.put(data).flip();
        return buffer;
    }
    /** Upload d'un bloc de pixels (RGBA8 ou RED8 serre) par buffer de staging. */
    private void upload(BlazeTextures.BlazeTexture texture, int mip, int layer, int x, int y, int width,
            int height, ByteBuffer pixels) {
        if (NO_LOAD) {
            return;
        }
        lockFrame();
        try {
            uploadLocked(texture, mip, layer, x, y, width, height, pixels);
        } finally {
            unlockFrame();
        }
    }

    private void uploadLocked(BlazeTextures.BlazeTexture texture, int mip, int layer, int x, int y, int width,
            int height, ByteBuffer pixels) {
        boolean trace = traceUploads++ < 3;
        Blaze.step("upload " + width + "x" + height + " mip " + mip + " -> " + texture.getLabel());
        int bpp = texture.getFormat().pixelSize();
        if (uploadCount <= 60 || uploadCount % 100 == 0) {
            LOG.info("Blaze3D Vulkan : upload " + width + "x" + height + " mip " + mip + " -> "
                    + texture.getLabel() + " (bpp " + bpp + ")");
        }
        if (Blaze.traceEnabled() && usageTrace++ < 12) {
            Blaze.trace("upload usage " + texture.getLabel() + " usage=" + texture.usage()
                    + " fmt=" + texture.getFormat() + " mips=" + texture.getMipLevels()
                    + " bind=" + ((texture.usage() & BlazeState.TEXTURE_BINDING) != 0));
        }
        int length = width * height * bpp;
        BlazeResources.BlazeBuffer dedicated = null;
        long bufferHandle;
        long bufferOffset;
        long arenaOffset = currentRenderPass == 0 ? stagingAlloc(length) : -1L;
        if (arenaOffset >= 0L) {
            FrameSlot frameSlot = slots[activeSlot];
            ByteBuffer dst = frameSlot.staging.view.duplicate();
            dst.position((int) arenaOffset);
            dst.put(pixels.duplicate());
            bufferHandle = frameSlot.staging.buffer;
            bufferOffset = arenaOffset;
        } else {
            dedicated = new BlazeResources.BlazeBuffer(context, BlazeState.BUFFER_COPY_SRC, length, pixels);
            bufferHandle = dedicated.buffer;
            bufferOffset = 0L;
        }
        final BlazeResources.BlazeBuffer stagingBuffer = dedicated;
        final long copyBuffer = bufferHandle;
        final long copyOffset = bufferOffset;
        Runnable record = () -> {
            VkCommandBuffer buffer = frame();
            FrameSlot frameSlot = slots[activeSlot];
            transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            try (MemoryStack stack = stackPush()) {
                VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                region.get(0).bufferOffset(copyOffset).bufferRowLength(0).bufferImageHeight(0)
                        .imageSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(mip)
                                .baseArrayLayer(layer).layerCount(1))
                        .imageOffset(o -> o.x(x).y(y).z(0))
                        .imageExtent(e -> e.width(width).height(height).depth(1));
                vkCmdCopyBufferToImage(buffer, copyBuffer, texture.image,
                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            }
            if (stagingBuffer != null) {
                frameSlot.graveyard.add(stagingBuffer);
                if ((frameSlot.graveyard.size() >= BATCH_LIMIT || SUBMIT_EACH) && currentRenderPass == 0) {
                    Prof.swUpload++;
                    submitAndWait();
                }
            }
            int target = (texture.usage() & BlazeState.TEXTURE_BINDING) != 0
                    ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
            transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, target);
        };
        if (currentRenderPass != 0) {
            deferredUploads.add(record);
        } else {
            record.run();
        }
    }

    @Override
    public void copyTextureToBuffer(GpuTexture texture, GpuBuffer buffer, long offset, Runnable callback,
            int mipLevel) {
        copyTextureToBuffer(texture, buffer, offset, callback, mipLevel, 0, 0,
                texture.getWidth(mipLevel), texture.getHeight(mipLevel));
    }

    @Override
    public void copyTextureToBuffer(GpuTexture texture, GpuBuffer buffer, long offset, Runnable callback,
            int mipLevel, int x, int y, int width, int height) {
        lockFrame();
        try {
            copyTextureToBufferLocked(texture, buffer, offset, callback, mipLevel, x, y, width, height);
        } finally {
            unlockFrame();
        }
    }

    private void copyTextureToBufferLocked(GpuTexture texture, GpuBuffer buffer, long offset, Runnable callback,
            int mipLevel, int x, int y, int width, int height) {
        if (!(texture instanceof BlazeTextures.BlazeTexture source)
                || !(buffer instanceof BlazeResources.BlazeBuffer target)) {
            foreign("copyTextureToBuffer");
            return;
        }
        transition(source.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).bufferOffset(offset).bufferRowLength(0).bufferImageHeight(0)
                    .imageSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(mipLevel)
                            .baseArrayLayer(0).layerCount(1))
                    .imageOffset(o -> o.x(x).y(y).z(0))
                    .imageExtent(e -> e.width(width).height(height).depth(1));
            vkCmdCopyImageToBuffer(frame(), source.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    target.buffer, region);
        }
        Prof.swCopy++;
        submitAndWait();
        if ((source.usage() & BlazeState.TEXTURE_BINDING) != 0) {
            transition(source.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        if (callback != null) {
            callback.run();
        }
    }

    @Override
    public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel, int x, int y,
            int width, int height, int sourceX, int sourceY) {
        lockFrame();
        try {
            copyTextureToTextureLocked(source, destination, mipLevel, x, y, width, height, sourceX, sourceY);
        } finally {
            unlockFrame();
        }
    }

    private void copyTextureToTextureLocked(GpuTexture source, GpuTexture destination, int mipLevel, int x, int y,
            int width, int height, int sourceX, int sourceY) {
        if (!(source instanceof BlazeTextures.BlazeTexture from)
                || !(destination instanceof BlazeTextures.BlazeTexture to)) {
            foreign("copyTextureToTexture");
            return;
        }
        transition(from.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        transition(to.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.get(0).srcSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(mipLevel)
                    .baseArrayLayer(0).layerCount(1));
            region.get(0).dstSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(mipLevel)
                    .baseArrayLayer(0).layerCount(1));
            region.get(0).srcOffset(o -> o.x(sourceX).y(sourceY).z(0))
                    .dstOffset(o -> o.x(x).y(y).z(0))
                    .extent(e -> e.width(width).height(height).depth(1));
            vkCmdCopyImage(frame(), from.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    to.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        }
        if ((from.usage() & BlazeState.TEXTURE_BINDING) != 0) {
            transition(from.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        if ((to.usage() & BlazeState.TEXTURE_BINDING) != 0) {
            transition(to.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
    }

    private int debugReadbacks;

    /** Readback CPU de quelques pixels au centre d'une texture (diagnostic d'affichage). */
    void debugReadback(BlazeTextures.BlazeTexture texture) {
        if (debugReadbacks++ > 4 && debugReadbacks % 300 != 0) {
            return;
        }
        lockFrame();
        try {
            int width = texture.getWidth(0);
            int height = texture.getHeight(0);
            int x = Math.max(0, width / 2 - 1);
            int y = Math.max(0, height / 2 - 1);
            BlazeResources.BlazeBuffer staging = new BlazeResources.BlazeBuffer(context,
                    BlazeState.BUFFER_COPY_DST, 16L, null);
            VkCommandBuffer buffer = frame();
            transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            try (MemoryStack stack = stackPush()) {
                VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                region.get(0).bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0)
                        .imageSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                                .baseArrayLayer(0).layerCount(1))
                        .imageOffset(o -> o.x(x).y(y).z(0))
                        .imageExtent(e -> e.width(2).height(2).depth(1));
                vkCmdCopyImageToBuffer(buffer, texture.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        staging.buffer, region);
            }
            transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            BlazeResources.check(vkEndCommandBuffer(buffer), "vkEndCommandBuffer (debug)");
            frameOpen = false;
            synchronized (QUEUE_LOCK) {
                try (MemoryStack stack = stackPush()) {
                    VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                            .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(stack.pointers(slots[currentSlot()].commandHandle));
                    BlazeResources.check(vkQueueSubmit(context.graphicsQueue(), submit, VK_NULL_HANDLE),
                            "vkQueueSubmit (debug)");
                }
                vkQueueWaitIdle(context.graphicsQueue());
            }
            java.nio.ByteBuffer data = staging.view.duplicate();
            StringBuilder sb = new StringBuilder("readback " + texture.getLabel() + " " + width + "x" + height + " :");
            for (int i = 0; i < 16; i++) {
                sb.append(' ').append(data.get(i) & 0xFF);
            }
            Blaze.trace(sb.toString());
            staging.close();
        } catch (Throwable error) {
            Blaze.trace("readback echec " + error);
        } finally {
            unlockFrame();
        }
    }

    /** Copie complete d'une texture vers un staging et statistiques (diagnostic). */
    void debugDumpTexture(BlazeTextures.BlazeTexture texture, String tag) {
        if (texture == null) {
            return;
        }
        lockFrame();
        try {
            int width = texture.getWidth(0);
            int height = texture.getHeight(0);
            int bytes = width * height * texture.getFormat().pixelSize();
            BlazeResources.BlazeBuffer staging = new BlazeResources.BlazeBuffer(context,
                    BlazeState.BUFFER_COPY_DST, bytes, null);
            VkCommandBuffer buffer = frame();
            transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            try (MemoryStack stack = stackPush()) {
                VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                region.get(0).bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0)
                        .imageSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0)
                                .baseArrayLayer(0).layerCount(1))
                        .imageOffset(o -> o.x(0).y(0).z(0))
                        .imageExtent(e -> e.width(width).height(height).depth(1));
                vkCmdCopyImageToBuffer(buffer, texture.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        staging.buffer, region);
            }
            transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            BlazeResources.check(vkEndCommandBuffer(buffer), "vkEndCommandBuffer (dump)");
            frameOpen = false;
            synchronized (QUEUE_LOCK) {
                try (MemoryStack stack = stackPush()) {
                    VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                            .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(stack.pointers(slots[currentSlot()].commandHandle));
                    BlazeResources.check(vkQueueSubmit(context.graphicsQueue(), submit, VK_NULL_HANDLE),
                            "vkQueueSubmit (dump)");
                }
                vkQueueWaitIdle(context.graphicsQueue());
            }
            java.nio.ByteBuffer data = staging.view.duplicate();
            data.order(java.nio.ByteOrder.nativeOrder());
            int total = width * height;
            long nonZero = 0;
            long sumR = 0;
            long sumG = 0;
            long sumB = 0;
            long alphaZero = 0;
            long alphaFull = 0;
            int minX = width, minY = height, maxX = -1, maxY = -1;
            java.util.Map<Integer, Integer> colors = new java.util.HashMap<>();
            int cell = 32;
            int cw = (width + cell - 1) / cell;
            int ch = (height + cell - 1) / cell;
            int[] cells = new int[cw * ch];
            for (int y = 0; y < height; y++) {
                int row = y * width * 4;
                for (int x = 0; x < width; x++) {
                    int i = row + x * 4;
                    int r = data.get(i) & 0xFF;
                    int g = data.get(i + 1) & 0xFF;
                    int b = data.get(i + 2) & 0xFF;
                    int a = data.get(i + 3) & 0xFF;
                    if (a == 0) {
                        alphaZero++;
                    } else if (a == 255) {
                        alphaFull++;
                    }
                    if ((r + g + b) > 8) {
                        nonZero++;
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                        colors.merge((r << 16) | (g << 8) | b, 1, Integer::sum);
                        if (x / cell < cw && y / cell < ch) {
                            cells[(y / cell) * cw + (x / cell)]++;
                        }
                    }
                    sumR += r;
                    sumG += g;
                    sumB += b;
                }
            }
            StringBuilder top = new StringBuilder();
            colors.entrySet().stream().sorted((a, b2) -> b2.getValue() - a.getValue()).limit(5)
                    .forEach(e -> top.append(String.format(" #%06x:%d", e.getKey(), e.getValue())));
            String dumpLine = "DUMPTEX " + tag + " " + width + "x" + height + " : nonNoirs " + nonZero
                    + " (" + String.format("%.3f", 100.0 * nonZero / Math.max(1, total)) + "%) bbox "
                    + (maxX >= 0 ? minX + "," + minY + ".." + maxX + "," + maxY : "aucun")
                    + " moyenne " + (sumR / Math.max(1, total)) + "/" + (sumG / Math.max(1, total))
                    + "/" + (sumB / Math.max(1, total)) + " alpha0 " + alphaZero + " alpha255 " + alphaFull
                    + " couleurs" + top;
            StringBuilder cellLine = new StringBuilder("CELLS " + tag + " " + cw + "x" + ch + " :");
            int filledCells = 0;
            for (int cy = 0; cy < ch; cy++) {
                for (int cx = 0; cx < cw; cx++) {
                    int n = cells[cy * cw + cx];
                    if (n > 0) {
                        filledCells++;
                        if (filledCells <= 220) {
                            cellLine.append(' ').append(cx).append(',').append(cy).append(':').append(n);
                        }
                    }
                }
            }
            cellLine.append(" | remplies ").append(filledCells).append('/').append(cw * ch);
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                        dumpLine + System.lineSeparator() + cellLine + System.lineSeparator(),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
            try {
                byte[] raw = new byte[width * height * 4];
                java.nio.ByteBuffer src = data.duplicate();
                src.position(0);
                int copy = Math.min(raw.length, src.remaining());
                src.get(raw, 0, copy);
                java.nio.file.Files.write(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"),
                        (tag.contains("UI items atlas") ? "xal-atlas-" + width : "xal-frame-" + width)
                                + (tag.contains("#") ? "_" + tag.substring(tag.indexOf('#') + 1) : "")
                                + ".raw"), raw);
            } catch (Exception ignored) {
            }
            staging.close();
        } catch (Throwable error) {
            Blaze.trace("dump echec " + error);
        } finally {
            unlockFrame();
        }
    }

    /**
     * Cloture la frame en cours pour le thread de presentation : ferme la passe eventuelle, transitionne
     * la texture de sortie en lecture, termine le CB et marque le slot en vol (le fence sera soumis par
     * le thread de presentation, ou signale par une soumission vide en cas d'echec).
     */
    PresentTicket finishForPresent(BlazeTextures.BlazeTextureView view) {
        closeLingeringPass();
        VkCommandBuffer cmd = frame();
        transition(view.texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        BlazeResources.check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer (blaze present)");
        int index = activeSlot;
        FrameSlot slot = slots[index];
        PresentTicket ticket = new PresentTicket(index, slot.commandHandle, slot.fence);
        markPresentedFrame(index);
        return ticket;
    }

    /** Repli d'urgence (Blaze.fail) : arrete le thread de presentation et attend l'inactivite du GPU. */
    void abortPresenter() {
        BlazePresenter current = presenter;
        if (current != null) {
            current.abortWorker();
        }
    }

    /** Abandonne le presente apres perte du device (thread de presentation arrete, aucune destruction Vulkan). */
    void dropPresenterForDeviceLost() {
        BlazePresenter current = presenter;
        if (current != null) {
            current.abandonForDeviceLost();
        }
        presenter = null;
    }
    @Override
    public void presentTexture(GpuTextureView texture) {
        lockFrame();
        try {
            presentNow(texture);
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan presentTexture : " + error, error));
        } finally {
            unlockFrame();
        }
    }

    private void presentNow(GpuTextureView texture) {
        if (SAMPLES) {
            renderThread = Thread.currentThread();
            startSampler();
        }
        if (System.getenv("XALVULKAN_BLAZE_QUADTRACE") != null && BlazePass.menuSeqOn && presentTrace++ < 3) {
            try {
                String label = texture instanceof BlazeTextures.BlazeTextureView bv
                        ? bv.texture.getLabel() : "?";
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                        "PRESENT " + presentCount + " <- " + label + System.lineSeparator(),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
        }
        long nowNanos = System.nanoTime();
        if (fpsFrames == 0) {
            fpsNanos = nowNanos;
        } else {
            long delta = nowNanos - lastPresentNanos;
            Prof.frameNs += delta;
            if (delta > Prof.frameMaxNs) {
                Prof.frameMaxNs = delta;
            }
            if (lastPresentEndNanos != 0L && nowNanos > lastPresentEndNanos) {
                Prof.frameCpuNs += nowNanos - lastPresentEndNanos;
            }
        }
        lastPresentNanos = nowNanos;
        Prof.frameCount++;
        if (++fpsFrames >= 200) {
            double seconds = (nowNanos - fpsNanos) / 1e9;
            if (seconds > 0.2) {
                LOG.info("Blaze3D Vulkan : " + String.format("%.0f", fpsFrames / seconds)
                        + " FPS (present #" + presentCount + ", " + String.format("%.2f", seconds * 1000.0 / fpsFrames)
                        + " ms/frame, " + passesThisFrame + " passes, " + drawsThisFrame + " draws, "
                        + setsThisFrame + " sets, " + (snapshotsThisFrame + 1) + " snapshots, "
                        + Prof.frameCount + " perfFrames)");
            }
            Prof.report();
            fpsFrames = 0;
            fpsNanos = nowNanos;
        }
        if (presentCount++ == 0) {
            LOG.info("Blaze3D Vulkan : premiere presentation");
        }
        if (FAKE_LOST > 0 && presentCount == FAKE_LOST) {
            throw new BlazeResources.DeviceLostException("perte de device simulee (test, frame " + FAKE_LOST + ")");
        }        if (!(texture instanceof BlazeTextures.BlazeTextureView view)) {
            throw new IllegalArgumentException("vue etrangere au backend Vulkan");
        }
        if (presenter == null) {
            presenter = new BlazePresenter(this, context);
        }
        long pPresent = System.nanoTime();
        presenter.present(view);
        Prof.presentCallNs += System.nanoTime() - pPresent;
        lastPresentEndNanos = System.nanoTime();
        if (RESIZE_TEST && presentCount > 60 && presentCount % 60 == 0) {
            long window = org.xaltar.xalvulkan.XalVulkan.glfwWindowHandle();
            if (window != 0L) {
                int step = (resizeStep++ % (RESIZE_TEST_SIZES.length / 2)) * 2;
                org.lwjgl.glfw.GLFW.glfwSetWindowSize(window, RESIZE_TEST_SIZES[step],
                        RESIZE_TEST_SIZES[step + 1]);
                Blaze.trace("resizetest -> " + RESIZE_TEST_SIZES[step] + "x" + RESIZE_TEST_SIZES[step + 1]);
            }
        }
    }

    /** Test : simule une perte de device a la frame N (-Dxalvulkan.blaze.fakelost=N ou XALVULKAN_BLAZE_FAKELOST). */
    private static final int FAKE_LOST = fakeLost();

    private static int fakeLost() {
        String value = System.getProperty("xalvulkan.blaze.fakelost");
        if (value == null) {
            value = System.getenv("XALVULKAN_BLAZE_FAKELOST");
        }
        try {
            return value == null ? 0 : Integer.parseInt(value.trim());
        } catch (NumberFormatException error) {
            return 0;
        }
    }    private static final boolean RESIZE_TEST = System.getenv("XALVULKAN_BLAZE_RESIZETEST") != null;
    private int fpsFrames;
    private long fpsNanos;
    private long lastPresentNanos;
    private long lastPresentEndNanos;
    private static final int[] RESIZE_TEST_SIZES = {1024, 600, 1400, 800, 870, 519, 640, 400, 1200, 700};
    private int resizeStep;

    @Override
    public GpuFence createFence() {
        return new BlazeResources.BlazeFence(context);
    }

    @Override
    public GpuQuery timerQueryBegin() {
        return new GpuQuery() {
            @Override
            public java.util.OptionalLong getValue() {
                return java.util.OptionalLong.empty();
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public void timerQueryEnd(GpuQuery query) {
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        closeLingeringPass();
        submitAndWait();
        if (presenter != null) {
            presenter.close();
            presenter = null;
        }
        synchronized (QUEUE_LOCK) {
            vkDeviceWaitIdle(vk);
        }
        for (long framebuffer : framebuffers.values()) {
            vkDestroyFramebuffer(vk, framebuffer, null);
        }
        framebuffers.clear();
        for (long attachment : attachmentViews.values()) {
            vkDestroyImageView(vk, attachment, null);
        }
        attachmentViews.clear();
        for (long renderPass : renderPasses.values()) {
            vkDestroyRenderPass(vk, renderPass, null);
        }
        renderPasses.clear();
        if (HANDLE_CHECK) {
            liveFramebuffers.clear();
            liveAttachmentViews.clear();
            liveRenderPasses.clear();
        }
        lastRenderPassKey = -1L;
        lastRenderPassHandle = 0L;
        lastFbHandle = 0L;
        java.util.Arrays.fill(attachmentCacheKeys, 0L);
        java.util.Arrays.fill(attachmentCacheValues, 0L);
        cleanupAllSlotsAfterIdle();
        for (FrameSlot slot : slots) {
            if (slot.fence != 0L) {
                vkDestroyFence(vk, slot.fence, null);
                slot.fence = 0L;
            }
            if (slot.queryPool != 0L) {
                vkDestroyQueryPool(vk, slot.queryPool, null);
                slot.queryPool = 0L;
            }
            if (slot.descriptorPool != 0L) {
                vkDestroyDescriptorPool(vk, slot.descriptorPool, null);
                slot.descriptorPool = 0L;
            }
            if (slot.staging != null) {
                slot.staging.close();
                slot.staging = null;
            }
            if (slot.uniformSnapshot != null) {
                slot.uniformSnapshot.close();
                slot.uniformSnapshot = null;
            }
            try (MemoryStack stack = stackPush()) {
                vkFreeCommandBuffers(vk, context.commandPool(), stack.pointers(slot.commandHandle));
            }
        }
        cleanupAllSlotsAfterIdle();
    }

    /** Appelé par le presenter après vkEndCommandBuffer : la frame n'est plus enregistrée. */
    void endFrame() {
        frameOpen = false;
        activeSlot = -1;
        deferredPass = null;
        cpuWrittenEpoch++;
        stagingDirty = false;
        deferredUploads.clear();
    }

    /** Appelé après attente du fence de présentation : libère les ressources temporaires. */

}
