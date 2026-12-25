package org.xaltar.xalvulkan.blaze;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.XalVulkan;
import org.xaltar.xalvulkan.nativevk.GlslToSpirv;
import org.xaltar.xalvulkan.vk.Swapchain;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.lwjgl.glfw.GLFW.glfwGetFramebufferSize;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

/** Presentation Vulkan du backend Blaze3D : blit plein ecran (shader) de la texture de frame du jeu vers une image de la swapchain de XalVulkan. */
final class BlazePresenter implements AutoCloseable {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private static final boolean NO_PRESENT = System.getenv("XALVULKAN_BLAZE_NOPRESENT") != null;
    private static final boolean DEBUG_READBACK = System.getenv("XALVULKAN_BLAZE_DEBUG_RB") != null;
    /** Thread de presentation dedie (acquire/submit/present hors thread de rendu), -Dxalvulkan.blaze.presentThread=false pour l'ancien chemin. */
    private static final boolean ASYNC = VkBlazeEncoder.PRESENT_THREAD;
    private static final String VERTEX = "#version 450\n"
            + "layout(location = 0) out vec2 vUv;\n"
            + "void main() {\n"
            + "    vec2 p = vec2(gl_VertexIndex == 1 ? 3.0 : -1.0, gl_VertexIndex == 2 ? 3.0 : -1.0);\n"
            + "    vUv = vec2(p.x * 0.5 + 0.5, %s);\n"
            + "    gl_Position = vec4(p, 0.0, 1.0);\n"
            + "}\n";
    private static final String FRAGMENT = "#version 450\n"
            + "layout(set = 0, binding = 0) uniform sampler2D Source;\n"
            + "layout(location = 0) in vec2 vUv;\n"
            + "layout(location = 0) out vec4 FragColor;\n"
            + "void main() { FragColor = texture(Source, vUv); }\n";

    private final VkBlazeEncoder enc;
    private final VulkanContext context;
    private final VkDevice vk;
    private long setLayout;
    private long pipelineLayout;
    private long pipeline;
    private long descriptorPool;
    private long descriptorSet;
    private long sampler;
    private long renderPass;
    private int pipelineFormat = -1;
    private long cachedSwapchain;
    private boolean swapchainOutOfDate;
    private final Map<Long, Long> imageViews = new HashMap<>();
    private final Map<Long, Long> renderFinishedByImage = new HashMap<>();
    private long[] imageAvailableBySlot;
    private long presentedView;
    /** Echec de la presentation asynchrone : bascule definitive en presentation synchrone (pas de repli GL). */
    private volatile boolean asyncFailed;
    private final Map<Long, Long> framebuffers = new HashMap<>();
    private boolean atlasDumped;
    private int presented;
    private int atlasDumps;
    private int presentCount;
    private int followUpFrame;
    private int sizeCheckSkip;
    private final VkViewport.Buffer viewport = VkViewport.calloc(1);
    private final VkRect2D.Buffer scissor = VkRect2D.calloc(1);
    private final VkRenderPassBeginInfo beginInfo = VkRenderPassBeginInfo.calloc()
            .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO);
    private final Object workerLock = new Object();
    private final ArrayDeque<Job> jobs = new ArrayDeque<>();
    private Thread worker;
    private volatile boolean workerStop;
    private volatile boolean workerAborted;
    private volatile boolean workerOutOfDate;
    private volatile Throwable workerError;
    private long workerPool;
    private VkCommandBuffer[] workerCommands;
    private long[] workerHandles;

    /** Tache de presentation asynchrone : CB de scene deja clos + fence du slot, ou barriere de vidage. */
    private static final class Job {
        final int slot;
        final long commandBuffer;
        final long fence;
        final long view;
        final CountDownLatch barrier;

        Job(int slot, long commandBuffer, long fence, long view) {
            this.slot = slot;
            this.commandBuffer = commandBuffer;
            this.fence = fence;
            this.view = view;
            this.barrier = null;
        }

        Job(CountDownLatch barrier) {
            this.slot = -1;
            this.commandBuffer = 0L;
            this.fence = 0L;
            this.view = 0L;
            this.barrier = barrier;
        }
    }

    BlazePresenter(VkBlazeEncoder enc, VulkanContext context) {
        this.enc = enc;
        this.context = context;
        this.vk = context.device();
        createLayouts();
    }

    private void createLayouts() {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer binding = VkDescriptorSetLayoutBinding.calloc(1, stack);
            binding.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateDescriptorSetLayout(vk, VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO).pBindings(binding), null, out),
                    "vkCreateDescriptorSetLayout (blaze present)");
            setLayout = out.get(0);
            BlazeResources.check(vkCreatePipelineLayout(vk, VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO).pSetLayouts(stack.longs(setLayout)),
                    null, out), "vkCreatePipelineLayout (blaze present)");
            pipelineLayout = out.get(0);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(1, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(4);
            BlazeResources.check(vkCreateDescriptorPool(vk, VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO).maxSets(4).pPoolSizes(sizes), null, out),
                    "vkCreateDescriptorPool (blaze present)");
            descriptorPool = out.get(0);
            BlazeResources.check(vkAllocateDescriptorSets(vk, VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO).descriptorPool(descriptorPool)
                    .pSetLayouts(stack.longs(setLayout)), out), "vkAllocateDescriptorSets (blaze present)");
            descriptorSet = out.get(0);
            VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .maxLod(VK_LOD_CLAMP_NONE);
            BlazeResources.check(vkCreateSampler(vk, samplerInfo, null, out), "vkCreateSampler (blaze present)");
            sampler = out.get(0);
        }
    }
    void present(BlazeTextures.BlazeTextureView view) {
        if (ASYNC && !asyncFailed) {
            presentAsync(view);
            return;
        }
        presentSync(view);
    }

    /** Presentation sur le thread de rendu (chemin historique, -Dxalvulkan.blaze.presentThread=false). */
    private void presentSync(BlazeTextures.BlazeTextureView view) {
        enc.closeLingeringPass();
        Swapchain swapchain = ensureSwapchain();
        if (swapchain == null) {
            if (Blaze.traceEnabled()) {
                enc.ring("presentAsync : swapchain absente (XalVulkan " + XalVulkan.vulkanSwapchain() + ")");
            }
            enc.ring("presentAsync : swapchain absente");
            return;
        }
        VkCommandBuffer cmd = enc.frame();
        int slot = enc.currentSlot();
        long acquireSemaphore = imageAvailableFor(slot);
        int index;
        long pAcquire = System.nanoTime();
        try (MemoryStack stack = stackPush()) {
            IntBuffer out = stack.mallocInt(1);
            int result = vkAcquireNextImageKHR(vk, swapchain.handle(), ~0L, acquireSemaphore,
                    VK_NULL_HANDLE, out);
            if (result == VK_ERROR_OUT_OF_DATE_KHR) {
                rebuildForCurrentSize();
                return;
            }
            if (result == VK_SUBOPTIMAL_KHR) {
                swapchainOutOfDate = true;
            } else if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkAcquireNextImageKHR a echoue (VkResult " + result + ")");
            }
            index = out.get(0);
        }
        VkBlazeEncoder.Prof.acquireNs += System.nanoTime() - pAcquire;
        enc.ring("present sync slot " + slot + " image " + index);
        long image = swapchain.images()[index];
        int format = swapchain.format();
        int width = swapchain.width();
        int height = swapchain.height();
        ensurePipeline(format);
        if (presentedView != view.view) {
            presentedView = view.view;
            updateDescriptor(view.view);
        }
        if (DEBUG_READBACK) {
            presented++;
            enc.debugReadback(view.texture);
            if (!atlasDumped && presented > 1200 && BlazeTextures.UI_ATLAS != null) {
                atlasDumped = true;
                enc.debugDumpTexture(BlazeTextures.UI_ATLAS, "atlas gui");
                enc.debugDumpTexture(BlazeTextures.BLOCKS_ATLAS, "atlas blocks");
                java.util.List<BlazeTextures.BlazeTexture> recent;
                synchronized (BlazeTextures.RECENT) {
                    recent = new java.util.ArrayList<>(BlazeTextures.RECENT);
                }
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("minecraft:textures/gui/menu_background.png"), "menu_background.png");
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("Light Texture"), "lightmap");
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("minecraft:textures/gui/title/minecraft.png"), "title/minecraft.png");
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("minecraft:textures/gui/title/edition.png"), "title/edition.png");
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("minecraft:default/0"), "tex minecraft:default/0");
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("minecraft:include/default/0"), "tex include/default/0");
                enc.debugDumpTexture(BlazeTextures.BY_LABEL.get("minecraft:hud/heart/full"), "tex hud/heart/full");
                int shown = 0;
                for (BlazeTextures.BlazeTexture t : recent) {
                    String l = t.getLabel();
                    if (l == null || (!l.contains("default") && !l.contains("widget")
                            && !l.contains("hud") && !l.contains("font"))) {
                        continue;
                    }
                    if (shown++ >= 3) {
                        break;
                    }
                    enc.debugDumpTexture(t, "tex " + l);
                }
            }
        }
        presentCount++;
        boolean dumpNow = BlazePass.wantAtlasDump;
        BlazePass.wantAtlasDump = false;
        if (dumpNow) {
            followUpFrame = presentCount + 30;
        } else if (followUpFrame > 0 && presentCount >= followUpFrame) {
            followUpFrame = 0;
            dumpNow = true;
        }
        if (dumpNow && atlasDumps < 8) {
            atlasDumps++;
            enc.debugDumpTexture(BlazePass.atlasTexture, "UI items atlas #" + atlasDumps);
            enc.debugDumpTexture(view.texture, "Main frame #" + atlasDumps);
        }
        enc.transition(view.texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        long fb = framebuffer(image, format, width, height);
        enc.gpuBeginPass("present " + width + "x" + height);
        beginInfo.renderPass(renderPass).framebuffer(fb);
        beginInfo.renderArea(a -> a.offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height)));
        vkCmdBeginRenderPass(cmd, beginInfo, VK_SUBPASS_CONTENTS_INLINE);
        viewport.get(0).x(0f).y(0f).width(width).height(height).minDepth(0f).maxDepth(1f);
        vkCmdSetViewport(cmd, 0, viewport);
        scissor.get(0).offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height));
        vkCmdSetScissor(cmd, 0, scissor);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        try (MemoryStack stack = stackPush()) {
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                    stack.longs(descriptorSet), null);
        }
        vkCmdDraw(cmd, 3, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        enc.gpuEndPass();
        BlazeResources.check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer (blaze present)");
        long submitFence = enc.slotFence(slot);
        synchronized (VkBlazeEncoder.QUEUE_LOCK) {
            try (MemoryStack stack = stackPush()) {
                LongBuffer wait = stack.longs(acquireSemaphore);
                IntBuffer stages = stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
                PointerBuffer buffers = stack.pointers(enc.slotCommandHandle(slot));
                LongBuffer signal = stack.longs(renderFinishedFor(image));
                VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                        .pWaitSemaphores(wait).pWaitDstStageMask(stages)
                        .pCommandBuffers(buffers).pSignalSemaphores(signal);
                Blaze.trace("present soumission");
                long pSubmit = System.nanoTime();
                int presentSubmit = vkQueueSubmit(context.graphicsQueue(), submit, submitFence);
                VkBlazeEncoder.Prof.submitNs += System.nanoTime() - pSubmit;
                VkBlazeEncoder.Prof.submitCount++;
                if (presentSubmit != VK_SUCCESS) {
                    enc.dumpRing("present vkQueueSubmit resultat " + presentSubmit);
                    BlazeResources.check(presentSubmit, "vkQueueSubmit (blaze present)");
                }
                enc.markPresentedFrame(slot);
                enc.markSlotSubmitted(slot);
                VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR).pWaitSemaphores(signal).swapchainCount(1)
                        .pSwapchains(stack.longs(swapchain.handle())).pImageIndices(stack.ints(index));
                long pKhr = System.nanoTime();
                int result = vkQueuePresentKHR(context.graphicsQueue(), presentInfo);
                VkBlazeEncoder.Prof.khrNs += System.nanoTime() - pKhr;
                if (result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_SUBOPTIMAL_KHR) {
                    swapchainOutOfDate = true;
                } else if (result != VK_SUCCESS) {
                    throw new IllegalStateException("vkQueuePresentKHR a echoue (VkResult " + result + ")");
                }
            }
        }
        long pRel = System.nanoTime();
        VkBlazeEncoder.Prof.releaseNs += System.nanoTime() - pRel;
        if (swapchainOutOfDate) {
            swapchainOutOfDate = false;
            rebuildForCurrentSize();
        }
        Blaze.trace("present ok");
        Blaze.markPresented();
    }

    /**
     * Presentation asynchrone : le thread de rendu cloture la frame (transition de la texture de sortie
     * incluse) puis passe la main au thread "xalvulkan-present" qui acquiert l'image, enregistre le blit
     * de presentation, soumet et presente — hors du thread de rendu.
     */
    private void presentAsync(BlazeTextures.BlazeTextureView view) {
        Throwable error = workerError;
        if (error != null) {
            workerError = null;
            if (BlazeResources.isDeviceLost(error)) {
                enc.ring("presentation asynchrone : device perdu : " + error);
                Blaze.fail(new IllegalStateException("Blaze3D Vulkan presentation asynchrone : " + error, error));
                return;
            }
            recoverAsync(error);
            presentSync(view);
            return;
        }
        Swapchain swapchain = ensureSwapchain();
        if (swapchain == null) {
            if (Blaze.traceEnabled()) {
                enc.ring("presentAsync : swapchain absente (XalVulkan " + XalVulkan.vulkanSwapchain() + ")");
            }
            enc.ring("presentAsync : swapchain absente");
            return;
        }
        if (workerOutOfDate) {
            workerOutOfDate = false;
            rebuildForCurrentSize();
            if (XalVulkan.vulkanSwapchain() == null) {
                return;
            }
        }
        VkBlazeEncoder.PresentTicket ticket = enc.finishForPresent(view);
        startWorker();
        synchronized (workerLock) {
            jobs.addLast(new Job(ticket.slot(), ticket.commandBuffer(), ticket.fence(), view.view));
            workerLock.notifyAll();
        }
        Blaze.markPresented();
    }

    private void startWorker() {
        if (worker != null) {
            return;
        }
        Thread thread = new Thread(this::workerLoop, "xalvulkan-present");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
    }

    /** Attend que tous les jobs deja en file soient traites par le thread de presentation. */
    void quiesceWorker() {
        Thread thread = worker;
        if (thread == null || !thread.isAlive() || Thread.currentThread() == thread) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        synchronized (workerLock) {
            if (workerStop) {
                return;
            }
            jobs.addLast(new Job(latch));
            workerLock.notifyAll();
        }
        try {
            latch.await(2L, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Arrete le thread de presentation (abort = jette les jobs en file, utilise au repli OpenGL). */
    private void stopWorker(boolean abort) {
        Thread thread = worker;
        if (thread == null) {
            return;
        }
        synchronized (workerLock) {
            workerStop = true;
            if (abort) {
                workerAborted = true;
                for (Job pending : jobs) {
                    if (pending.barrier != null) {
                        pending.barrier.countDown();
                    }
                }
                jobs.clear();
            }
            workerLock.notifyAll();
        }
        if (Thread.currentThread() != thread) {
            try {
                thread.join(2000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        worker = null;
        workerStop = false;
    }

    /** Abandonne ce presente apres perte du device : arrete le thread de presentation, aucune destruction Vulkan. */
    void abandonForDeviceLost() {
        try {
            stopWorker(true);
        } catch (Throwable ignored) {
        }
    }
   /** Repli d'urgence (Blaze.fail) : coupe la presentation Vulkan et attend l'inactivite du GPU. */
    void abortWorker() {
        stopWorker(true);
        try {
            synchronized (VkBlazeEncoder.QUEUE_LOCK) {
                vkDeviceWaitIdle(vk);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Echec de la presentation asynchrone (soumission ou present) : on arrete le thread de presentation,
     * on remet les slots en vol a plat et on passe definitivement en presentation synchrone.
     * Pas de Blaze.fail : les textures Vulkan du jeu restent valides, aucun repli OpenGL n'est declenche.
     */
    private void recoverAsync(Throwable error) {
        asyncFailed = true;
        LOG.warn("[XalVulkan] Blaze3D Vulkan : presentation asynchrone en echec, bascule en synchrone : "
                + error);
        enc.dumpRing("presentation asynchrone en echec " + error);
        try {
            stopWorker(true);
        } catch (Throwable ignored) {
        }
        workerAborted = false;
        workerStop = false;
        workerOutOfDate = false;
        workerError = null;
        try {
            synchronized (VkBlazeEncoder.QUEUE_LOCK) {
                vkDeviceWaitIdle(vk);
            }
        } catch (Throwable ignored) {
        }
        try {
            enc.resetSlotsAfterFailure();
        } catch (Throwable ignored) {
        }
        try {
            destroySwapchainCachesUnsafe();
        } catch (Throwable ignored) {
        }
        cachedSwapchain = 0L;
        swapchainOutOfDate = false;
        presentedView = 0L;
    }

    private void workerLoop() {
        while (true) {
            Job job;
            synchronized (workerLock) {
                while (jobs.isEmpty() && !workerStop) {
                    try {
                        workerLock.wait();
                    } catch (InterruptedException ignored) {
                    }
                }
                if (jobs.isEmpty()) {
                    if (workerStop) {
                        return;
                    }
                    continue;
                }
                job = jobs.removeFirst();
            }
            if (job.barrier != null) {
                job.barrier.countDown();
                continue;
            }
            if (workerAborted) {
                continue;
            }
            runJob(job);
        }
    }

    private void runJob(Job job) {
        long started = System.nanoTime();
        boolean submitted = false;
        try {
            Swapchain swapchain = XalVulkan.vulkanSwapchain();
            if (swapchain == null) {
                submitFenceOnly(job);
                return;
            }
            if (cachedSwapchain != swapchain.handle()) {
                destroySwapchainCachesUnsafe();
                cachedSwapchain = swapchain.handle();
            }
            long acquireSemaphore = imageAvailableFor(job.slot);
            int index;
            try (MemoryStack stack = stackPush()) {
                IntBuffer out = stack.mallocInt(1);
                long startedAcquire = System.nanoTime();
                int result;
                int acquireTimeouts = 0;
                while (true) {
                    result = vkAcquireNextImageKHR(vk, swapchain.handle(), 500_000_000L, acquireSemaphore,
                            VK_NULL_HANDLE, out);
                    if (result != VK_TIMEOUT) {
                        break;
                    }
                    if (++acquireTimeouts == 20) {
                        LOG.warn("Blaze3D Vulkan : acquire TIMEOUT x20 (swapchain " + swapchain.handle()
                                + " " + swapchain.width() + "x" + swapchain.height() + " slot " + job.slot
                                + " semaphore " + acquireSemaphore + ") : " + swapchain.describe());
                        enc.dumpRing("acquire TIMEOUT x20");
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(50_000L);
                }
                VkBlazeEncoder.profAcquire(System.nanoTime() - startedAcquire);
                if (result == VK_ERROR_OUT_OF_DATE_KHR) {
                    workerOutOfDate = true;
                    submitFenceOnly(job);
                    return;
                }
                if (result == VK_SUBOPTIMAL_KHR) {
                    workerOutOfDate = true;
                } else if (result != VK_SUCCESS) {
                    throw BlazeResources.error(result, "vkAcquireNextImageKHR");
                }
                index = out.get(0);
                enc.ring("present acquire slot " + job.slot + " -> " + result + " image " + index);
            }
            long image = swapchain.images()[index];
            int format = swapchain.format();
            int width = swapchain.width();
            int height = swapchain.height();
            ensurePipeline(format);
            if (presentedView != job.view) {
                presentedView = job.view;
                updateDescriptor(job.view);
            }
            long framebuffer = framebuffer(image, format, width, height);
            VkCommandBuffer blit = workerCommand(job.slot);
            recordBlit(blit, framebuffer, width, height);
            long presentSemaphore = renderFinishedFor(image);
            long startedSubmit = System.nanoTime();
            synchronized (VkBlazeEncoder.QUEUE_LOCK) {
                int submitResult;
                try (MemoryStack stack = stackPush()) {
                    VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                            .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                            .pWaitSemaphores(stack.longs(acquireSemaphore))
                            .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT))
                            .pCommandBuffers(stack.pointers(job.commandBuffer, workerHandles[job.slot]))
                            .pSignalSemaphores(stack.longs(presentSemaphore));
                    submitResult = vkQueueSubmit(context.graphicsQueue(), submit, job.fence);
                }
                VkBlazeEncoder.profSubmit(System.nanoTime() - startedSubmit);
                if (submitResult != VK_SUCCESS) {
                    enc.ring("present submit slot " + job.slot + " -> " + submitResult);
                    throw BlazeResources.error(submitResult, "vkQueueSubmit (blaze present)");
                }
                enc.ring("present submit ok slot " + job.slot + " image " + index);
                submitted = true;
                enc.markSlotSubmitted(job.slot);
                long startedPresent = System.nanoTime();
                int presentResult;
                try (MemoryStack stack = stackPush()) {
                    VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack)
                            .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                            .pWaitSemaphores(stack.longs(presentSemaphore))
                            .swapchainCount(1).pSwapchains(stack.longs(swapchain.handle()))
                            .pImageIndices(stack.ints(index));
                    presentResult = vkQueuePresentKHR(context.graphicsQueue(), presentInfo);
                }
                VkBlazeEncoder.profPresentKhr(System.nanoTime() - startedPresent);
                if (presentResult == VK_ERROR_OUT_OF_DATE_KHR || presentResult == VK_SUBOPTIMAL_KHR) {
                    workerOutOfDate = true;
                } else if (presentResult != VK_SUCCESS) {
                    enc.ring("present khr image " + index + " -> " + presentResult);
                    throw BlazeResources.error(presentResult, "vkQueuePresentKHR");
                }
            }
        } catch (Throwable error) {
            workerError = error;
            if (!submitted) {
                try {
                    submitFenceOnly(job);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            VkBlazeEncoder.profPresentThread(System.nanoTime() - started);
        }
    }

    /** Soumet une liste vide avec le fence du slot : le thread de rendu ne reste pas bloque sur un job abandonne. */
    private void submitFenceOnly(Job job) {
        synchronized (VkBlazeEncoder.QUEUE_LOCK) {
            try (MemoryStack stack = stackPush()) {
                VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);
                int result = vkQueueSubmit(context.graphicsQueue(), submit, job.fence);
                if (result != VK_SUCCESS) {
                    throw BlazeResources.error(result, "vkQueueSubmit (fence seule)");
                }
                enc.markSlotSubmitted(job.slot);
            }
        }
    }

    private VkCommandBuffer workerCommand(int slot) {
        if (workerCommands == null) {
            try (MemoryStack stack = stackPush()) {
                LongBuffer out = stack.mallocLong(1);
                VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                        .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                        .queueFamilyIndex(context.graphicsFamily());
                BlazeResources.check(vkCreateCommandPool(vk, poolInfo, null, out),
                        "vkCreateCommandPool (blaze present)");
                workerPool = out.get(0);
                int count = VkBlazeEncoder.SLOTS;
                VkCommandBufferAllocateInfo allocate = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(workerPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(count);
                PointerBuffer pointers = stack.mallocPointer(count);
                BlazeResources.check(vkAllocateCommandBuffers(vk, allocate, pointers),
                        "vkAllocateCommandBuffers (blaze present)");
                VkCommandBuffer[] commands = new VkCommandBuffer[count];
                long[] handles = new long[count];
                for (int i = 0; i < count; i++) {
                    handles[i] = pointers.get(i);
                    commands[i] = new VkCommandBuffer(handles[i], vk);
                }
                workerCommands = commands;
                workerHandles = handles;
            }
        }
        return workerCommands[slot];
    }

    private void recordBlit(VkCommandBuffer blit, long framebuffer, int width, int height) {
        BlazeResources.check(vkResetCommandBuffer(blit, 0), "vkResetCommandBuffer (blaze present)");
        try (MemoryStack stack = stackPush()) {
            BlazeResources.check(vkBeginCommandBuffer(blit, VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer (blaze present)");
        }
        beginInfo.renderPass(renderPass).framebuffer(framebuffer);
        beginInfo.renderArea(a -> a.offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height)));
        vkCmdBeginRenderPass(blit, beginInfo, VK_SUBPASS_CONTENTS_INLINE);
        viewport.get(0).x(0f).y(0f).width(width).height(height).minDepth(0f).maxDepth(1f);
        vkCmdSetViewport(blit, 0, viewport);
        scissor.get(0).offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height));
        vkCmdSetScissor(blit, 0, scissor);
        vkCmdBindPipeline(blit, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        try (MemoryStack stack = stackPush()) {
            vkCmdBindDescriptorSets(blit, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                    stack.longs(descriptorSet), null);
        }
        vkCmdDraw(blit, 3, 1, 0, 0);
        vkCmdEndRenderPass(blit);
        BlazeResources.check(vkEndCommandBuffer(blit), "vkEndCommandBuffer (blaze present)");
    }

    private Swapchain ensureSwapchain() {
        Swapchain current = XalVulkan.vulkanSwapchain();
        long window = XalVulkan.glfwWindowHandle();
        if (current == null || window == 0L) {
            return null;
        }
        if (cachedSwapchain == current.handle() && sizeCheckSkip > 0) {
            sizeCheckSkip--;
            return current;
        }
        sizeCheckSkip = 15;
        try (MemoryStack stack = stackPush()) {
            IntBuffer w = stack.mallocInt(1);
            IntBuffer h = stack.mallocInt(1);
            glfwGetFramebufferSize(window, w, h);
            int width = w.get(0);
            int height = h.get(0);
            if (width > 0 && height > 0 && (width != current.width() || height != current.height())) {
                rebuildForCurrentSize();
                current = XalVulkan.vulkanSwapchain();
            }
        }
        if (current == null) {
            return null;
        }
        if (cachedSwapchain != current.handle()) {
            cachedSwapchain = current.handle();
            destroySwapchainCaches();
        }
        return current;
    }

    /** Detruit nos caches lies a la swapchain puis la reconstruit a la taille courante (jamais en 0x0). */
    private Swapchain rebuildForCurrentSize() {
        long window = XalVulkan.glfwWindowHandle();
        if (window == 0L) {
            return XalVulkan.vulkanSwapchain();
        }
        int width;
        int height;
        try (MemoryStack stack = stackPush()) {
            IntBuffer w = stack.mallocInt(1);
            IntBuffer h = stack.mallocInt(1);
            glfwGetFramebufferSize(window, w, h);
            width = w.get(0);
            height = h.get(0);
        }
        if (width <= 0 || height <= 0) {
            return XalVulkan.vulkanSwapchain();
        }
        destroySwapchainCaches();
        cachedSwapchain = 0L;
        XalVulkan.rebuildSwapchain(width, height);
        return XalVulkan.vulkanSwapchain();
    }

    /** Detruit nos vues/framebuffers/semaphores lies a la swapchain (apres vidage du thread de presentation et attente du GPU). */
    private void destroySwapchainCaches() {
        quiesceWorker();
        destroySwapchainCachesUnsafe();
    }

    /** Detruit les caches lies a la swapchain sans vider le thread de presentation (appelant deja quiescent). */
    private void destroySwapchainCachesUnsafe() {
        synchronized (VkBlazeEncoder.QUEUE_LOCK) {
            BlazeResources.check(vkDeviceWaitIdle(vk), "vkDeviceWaitIdle (resize)");
        }
        for (long semaphore : renderFinishedByImage.values()) {
            vkDestroySemaphore(vk, semaphore, null);
        }
        renderFinishedByImage.clear();
        destroyImageAvailableSemaphores();
        for (long framebuffer : framebuffers.values()) {
            vkDestroyFramebuffer(vk, framebuffer, null);
        }
        framebuffers.clear();
        for (long imageView : imageViews.values()) {
            vkDestroyImageView(vk, imageView, null);
        }
        imageViews.clear();
    }

    /** Appele par XalVulkan avant de detruire la swapchain (chemin externe) : libere nos ressources liees. */
    void destroySwapchainCachesNow() {
        quiesceWorker();
        destroySwapchainCachesUnsafe();
        cachedSwapchain = 0L;
    }
    private void ensurePipeline(int format) {
        if (pipeline != 0L && pipelineFormat == format) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            synchronized (VkBlazeEncoder.QUEUE_LOCK) {
                vkDeviceWaitIdle(vk);
            }
            for (long framebuffer : framebuffers.values()) {
                vkDestroyFramebuffer(vk, framebuffer, null);
            }
            framebuffers.clear();
            if (pipeline != 0L) {
                vkDestroyPipeline(vk, pipeline, null);
                pipeline = 0L;
            }
            if (renderPass != 0L) {
                vkDestroyRenderPass(vk, renderPass, null);
                renderPass = 0L;
            }
            LongBuffer out = stack.mallocLong(1);
            VkAttachmentDescription.Buffer att = VkAttachmentDescription.calloc(1, stack);
            att.get(0).format(format).samples(VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                    .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED).finalLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
            VkAttachmentReference.Buffer ref = VkAttachmentReference.calloc(1, stack);
            ref.get(0).attachment(0).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
            subpass.get(0).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(1).pColorAttachments(ref);
            VkSubpassDependency.Buffer dep = VkSubpassDependency.calloc(2, stack);
            dep.get(0).srcSubpass(VK_SUBPASS_EXTERNAL).dstSubpass(0)
                    .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                    .srcAccessMask(0).dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            dep.get(1).srcSubpass(0).dstSubpass(VK_SUBPASS_EXTERNAL)
                    .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT)
                    .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT).dstAccessMask(0);
            BlazeResources.check(vkCreateRenderPass(vk, VkRenderPassCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO).pAttachments(att)
                    .pSubpasses(subpass).pDependencies(dep), null, out),
                    "vkCreateRenderPass (blaze present)");
            renderPass = out.get(0);
            byte[] vert = GlslToSpirv.compile("blaze-present:v", true, String.format(VERTEX,
                    BlazeFeatures.presentFlipV ? "0.5 - p.y * 0.5" : "p.y * 0.5 + 0.5"));
            byte[] frag = GlslToSpirv.compile("blaze-present:f", false, FRAGMENT);
            long vertModule = BlazePipelines.module(vk, stack, vert, out);
            long fragModule = BlazePipelines.module(vk, stack, frag, out);
            try {
                java.nio.ByteBuffer mainName = stack.UTF8("main");
                VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
                stages.get(0).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertModule).pName(mainName);
                stages.get(1).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragModule).pName(mainName);
                VkPipelineVertexInputStateCreateInfo vertexInput =
                        VkPipelineVertexInputStateCreateInfo.calloc(stack)
                                .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO);
                VkPipelineInputAssemblyStateCreateInfo assembly =
                        VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                                .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                                .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
                VkPipelineViewportStateCreateInfo viewport = VkPipelineViewportStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                        .viewportCount(1).scissorCount(1);
                VkPipelineRasterizationStateCreateInfo raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                        .polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE)
                        .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1.0f);
                VkPipelineMultisampleStateCreateInfo multisample =
                        VkPipelineMultisampleStateCreateInfo.calloc(stack)
                                .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                                .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
                VkPipelineColorBlendAttachmentState.Buffer attachment =
                        VkPipelineColorBlendAttachmentState.calloc(1, stack);
                attachment.get(0).blendEnable(false).colorWriteMask(0xF);
                VkPipelineColorBlendStateCreateInfo colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
                        .pAttachments(attachment);
                VkPipelineDynamicStateCreateInfo dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                        .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
                VkGraphicsPipelineCreateInfo.Buffer info = VkGraphicsPipelineCreateInfo.calloc(1, stack);
                info.get(0).sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO).pStages(stages)
                        .pVertexInputState(vertexInput).pInputAssemblyState(assembly)
                        .pViewportState(viewport).pRasterizationState(raster)
                        .pMultisampleState(multisample).pColorBlendState(colorBlend)
                        .pDynamicState(dynamic).layout(pipelineLayout).renderPass(renderPass).subpass(0);
                BlazeResources.check(vkCreateGraphicsPipelines(vk, VK_NULL_HANDLE, info, null, out),
                        "vkCreateGraphicsPipelines (blaze present)");
                pipeline = out.get(0);
                pipelineFormat = format;
            } finally {
                vkDestroyShaderModule(vk, vertModule, null);
                vkDestroyShaderModule(vk, fragModule, null);
            }
        }
    }

    private long framebuffer(long image, int format, int width, int height) {
        Long existing = framebuffers.get(image);
        if (existing != null) {
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            Long imageView = imageViews.get(image);
            if (imageView == null) {
                BlazeResources.check(vkCreateImageView(vk, VkImageViewCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO).image(image)
                        .viewType(VK_IMAGE_VIEW_TYPE_2D).format(format)
                        .subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0)
                                .levelCount(1).baseArrayLayer(0).layerCount(1)), null, out),
                        "vkCreateImageView (blaze present)");
                imageView = out.get(0);
                imageViews.put(image, imageView);
            }
            BlazeResources.check(vkCreateFramebuffer(vk, VkFramebufferCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO).renderPass(renderPass)
                    .pAttachments(stack.longs(imageView)).width(width).height(height).layers(1), null, out),
                    "vkCreateFramebuffer (blaze present)");
            framebuffers.put(image, out.get(0));
            return out.get(0);
        }
    }

    /** Semaphore "rendu fini" propre a chaque image de swapchain (evite la reuse trop tot). */
    private long renderFinishedFor(long image) {
        Long existing = renderFinishedByImage.get(image);
        if (existing != null) {
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateSemaphore(vk, info, null, out), "vkCreateSemaphore (blaze present)");
            renderFinishedByImage.put(image, out.get(0));
            return out.get(0);
        }
    }

    private void destroyImageAvailableSemaphores() {
        if (imageAvailableBySlot == null) {
            return;
        }
        for (int i = 0; i < imageAvailableBySlot.length; i++) {
            if (imageAvailableBySlot[i] != 0L) {
                vkDestroySemaphore(vk, imageAvailableBySlot[i], null);
                imageAvailableBySlot[i] = 0L;
            }
        }
    }

    /** Semaphore "image disponible" par slot d encodage (une par frame en vol). */
    private long imageAvailableFor(int slot) {
        if (imageAvailableBySlot == null) {
            imageAvailableBySlot = new long[VkBlazeEncoder.SLOTS];
        }
        if (imageAvailableBySlot[slot] == 0L) {
            try (MemoryStack stack = stackPush()) {
                VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
                LongBuffer out = stack.mallocLong(1);
                BlazeResources.check(vkCreateSemaphore(vk, info, null, out), "vkCreateSemaphore (blaze present)");
                imageAvailableBySlot[slot] = out.get(0);
            }
        }
        return imageAvailableBySlot[slot];
    }

    private void updateDescriptor(long textureView) {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorImageInfo.Buffer image = VkDescriptorImageInfo.calloc(1, stack);
            image.get(0).sampler(sampler).imageView(textureView)
                    .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(descriptorSet).dstBinding(0)
                    .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(image);
            vkUpdateDescriptorSets(vk, write, null);
        }
    }

    @Override
    public void close() {
        stopWorker(false);
        synchronized (VkBlazeEncoder.QUEUE_LOCK) {
            vkDeviceWaitIdle(vk);
        }
        if (workerPool != 0L) {
            vkDestroyCommandPool(vk, workerPool, null);
            workerPool = 0L;
            workerCommands = null;
            workerHandles = null;
        }
        for (long framebuffer : framebuffers.values()) {
            vkDestroyFramebuffer(vk, framebuffer, null);
        }
        framebuffers.clear();
        for (long imageView : imageViews.values()) {
            vkDestroyImageView(vk, imageView, null);
        }
        imageViews.clear();
        for (long semaphore : renderFinishedByImage.values()) {
            vkDestroySemaphore(vk, semaphore, null);
        }
        renderFinishedByImage.clear();
        destroyImageAvailableSemaphores();
        if (pipeline != 0L) {
            vkDestroyPipeline(vk, pipeline, null);
        }
        if (renderPass != 0L) {
            vkDestroyRenderPass(vk, renderPass, null);
        }
        if (pipelineLayout != 0L) {
            vkDestroyPipelineLayout(vk, pipelineLayout, null);
        }
        if (setLayout != 0L) {
            vkDestroyDescriptorSetLayout(vk, setLayout, null);
        }
        if (sampler != 0L) {
            vkDestroySampler(vk, sampler, null);
        }
        if (descriptorPool != 0L) {
            vkDestroyDescriptorPool(vk, descriptorPool, null);
        }
        beginInfo.free();
        viewport.free();
        scissor.free();
    }
}
