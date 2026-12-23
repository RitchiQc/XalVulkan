package org.xaltar.xalvulkan.nativevk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkViewport;
import org.xaltar.xalvulkan.vk.Swapchain;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.vkAcquireNextImageKHR;
import static org.lwjgl.vulkan.KHRSwapchain.vkQueuePresentKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Rendu Vulkan natif d'un quad texturé (Phase 1, jalon 2) : texture 64×64 générée puis
 * uploadée via staging (`NativeResources.Image` + `vkCmdCopyBufferToImage`), sampler et
 * set de descripteurs `COMBINED_IMAGE_SAMPLER` (`NativeDescriptors`), pipeline natif
 * (`NativePipelines` + `VertexLayout` position+UV), présentation swapchain. Remplace le
 * triangle comme démo {@code -Dxalvulkan.native=true -Dxalvulkan.frame=true}.
 */
public final class NativeTexturedQuadPresenter implements AutoCloseable {
    private static final long NO_TIMEOUT = ~0L;
    public static final int TEXTURE_SIZE = 64;
    /** Le damier est périodique sur 16 px : 16 phases suffisent pour un défilement continu. */
    public static final int PATTERN_PHASES = 16;
    /** Vitesse de défilement du damier de démonstration (pixels de texture par seconde). */
    public static final int PATTERN_PIXELS_PER_SECOND = 32;
    private static final byte[][] PHASE_CACHE = new byte[PATTERN_PHASES][];
    private static final int VERTEX_STRIDE = 16;

    private static final String VERTEX_SHADER = """
            #version 450
            layout(location = 0) in vec2 inPos;
            layout(location = 1) in vec2 inUv;
            layout(location = 0) out vec2 outUv;
            void main() {
                gl_Position = vec4(inPos, 0.0, 1.0);
                outUv = inUv;
            }
            """;
    private static final String FRAGMENT_SHADER = """
            #version 450
            layout(set = 0, binding = 0) uniform sampler2D tex;
            layout(location = 0) in vec2 inUv;
            layout(location = 0) out vec4 outColor;
            void main() {
                outColor = texture(tex, inUv);
            }
            """;

    /**
     * Deux triangles plein écran : x, y, u, v. En Vulkan, NDC y = -1 est le **haut** de l'image
     * (origine en haut à gauche) : v = 1 en haut correspond donc à une source stockée de
     * <b>bas en haut</b>, comme les lignes rendues par {@code glReadPixels}.
     */
    private static final float[] VERTICES_BOTTOM_UP = {
            -1.0f, -1.0f, 0.0f, 1.0f,
            1.0f, -1.0f, 1.0f, 1.0f,
            -1.0f, 1.0f, 0.0f, 0.0f,
            -1.0f, 1.0f, 0.0f, 0.0f,
            1.0f, -1.0f, 1.0f, 1.0f,
            1.0f, 1.0f, 1.0f, 0.0f
    };

    /** Variante pour une source stockée de haut en bas (motif généré, v = 0 en haut). */
    private static final float[] VERTICES_TOP_DOWN = {
            -1.0f, -1.0f, 0.0f, 0.0f,
            1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            1.0f, -1.0f, 1.0f, 0.0f,
            1.0f, 1.0f, 1.0f, 1.0f
    };

    private final VulkanContext context;
    private final Swapchain swapchain;
    private final long renderPass;
    private final long[] imageViews;
    private final long[] framebuffers;
    private final long setLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;
    private final NativeResources.Buffer vertexBuffer;
    private final NativeResources.Image texture;
    private final NativeResources.Buffer staging;
    private final long sampler;
    private final long[] presentDone;
    private final int textureWidth;
    private final int textureHeight;
    private final String source;
    private volatile long presentNanos;
    private volatile long acquireNanos;
    private volatile long frameNanos;
    private volatile ByteBuffer stagingMapping;
    private boolean fenceWaited;
    private boolean closed;

    private NativeTexturedQuadPresenter(
            VulkanContext context,
            Swapchain swapchain,
            long renderPass,
            long[] imageViews,
            long[] framebuffers,
            long setLayout,
            long descriptorPool,
            long descriptorSet,
            long pipelineLayout,
            long pipeline,
            NativeResources.Buffer vertexBuffer,
            NativeResources.Image texture,
            NativeResources.Buffer staging,
            long sampler,
            long[] presentDone,
            int textureWidth,
            int textureHeight,
            String source) {
        this.context = context;
        this.swapchain = swapchain;
        this.renderPass = renderPass;
        this.imageViews = imageViews;
        this.framebuffers = framebuffers;
        this.setLayout = setLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
        this.vertexBuffer = vertexBuffer;
        this.texture = texture;
        this.staging = staging;
        this.sampler = sampler;
        this.presentDone = presentDone;
        this.textureWidth = textureWidth;
        this.textureHeight = textureHeight;
        this.source = source;
    }

    /** Démo : damier violet Xaltar 64×64 ré-uploadé à chaque frame (motif stocké de haut en bas). */
    public static NativeTexturedQuadPresenter create(VulkanContext context, Swapchain swapchain) {
        return create(context, swapchain, TEXTURE_SIZE, TEXTURE_SIZE, false, "damier");
    }

    /**
     * Blit dynamique natif : texture à la taille de la swapchain, alimentée par la frame du
     * jeu lue en OpenGL ({@code glReadPixels} : lignes de bas en haut → UV haut = v 1).
     */
    public static NativeTexturedQuadPresenter createGameFrame(VulkanContext context, Swapchain swapchain) {
        return create(context, swapchain, swapchain.width(), swapchain.height(), true, "frame du jeu");
    }

    private static NativeTexturedQuadPresenter create(
            VulkanContext context, Swapchain swapchain,
            int textureWidth, int textureHeight, boolean bottomUpSource, String source) {
        VkDevice device = context.device();
        long renderPass = VK_NULL_HANDLE;
        long[] imageViews = new long[swapchain.images().length];
        long[] framebuffers = new long[imageViews.length];
        long setLayout = VK_NULL_HANDLE;
        long descriptorPool = VK_NULL_HANDLE;
        long descriptorSet = VK_NULL_HANDLE;
        long pipelineLayout = VK_NULL_HANDLE;
        long pipeline = VK_NULL_HANDLE;
        NativeResources.Buffer vertexBuffer = null;
        NativeResources.Image texture = null;
        NativeResources.Buffer staging = null;
        long sampler = VK_NULL_HANDLE;
        long[] presentDone = new long[0];
        try (MemoryStack stack = stackPush()) {
            renderPass = createRenderPass(device, swapchain.format(), stack);
            for (int index = 0; index < imageViews.length; index++) {
                imageViews[index] = createImageView(device, swapchain.images()[index], swapchain.format(), stack);
                framebuffers[index] = createFramebuffer(
                        device, renderPass, imageViews[index], swapchain.width(), swapchain.height(), stack);
            }
            texture = NativeResources.createImage(context, textureWidth, textureHeight,
                    VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
            presentDone = createPresentSemaphores(device, imageViews.length, stack);
            long textureBytes = (long) textureWidth * textureHeight * 4L;
            staging = NativeResources.createBuffer(context, textureBytes,
                    VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (textureWidth == TEXTURE_SIZE && textureHeight == TEXTURE_SIZE) {
                staging.write(device, patternPixels(TEXTURE_SIZE));
            }
            sampler = NativeResources.createLinearSampler(device);
            uploadTexture(context, texture, staging, textureWidth, textureHeight);
            List<NativeDescriptors.Binding> bindings = List.of(new NativeDescriptors.Binding(
                    0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_SHADER_STAGE_FRAGMENT_BIT));
            setLayout = NativeDescriptors.createSetLayout(device, bindings);
            descriptorPool = NativeDescriptors.createPool(device, bindings, 1);
            long[] sets = NativeDescriptors.allocateSets(device, descriptorPool, setLayout, 1);
            descriptorSet = sets[0];
            NativeDescriptors.writeImageSampler(device, descriptorSet, 0, texture.view(), sampler);
            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(setLayout));
            LongBuffer out = stack.mallocLong(1);
            check(vkCreatePipelineLayout(device, layoutInfo, null, out), "vkCreatePipelineLayout (natif)");
            pipelineLayout = out.get(0);
            vertexBuffer = NativeResources.createBuffer(context, VERTEX_STRIDE * 6L,
                    VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            vertexBuffer.write(device, vertexBytes(bottomUpSource));
            VertexLayout layout = new VertexLayout(VERTEX_STRIDE, List.of(
                    new VertexLayout.Attribute(0, VertexLayout.Format.FLOAT2, 0),
                    new VertexLayout.Attribute(1, VertexLayout.Format.FLOAT2, 8)));
            PipelineKey key = PipelineKey.standard("nativevk.quad", swapchain.format(), VK_FORMAT_UNDEFINED)
                    .withVertexLayout(2);
            byte[] vertex = GlslToSpirv.compile("nativevk.quad.vert", true, VERTEX_SHADER);
            byte[] fragment = GlslToSpirv.compile("nativevk.quad.frag", false, FRAGMENT_SHADER);
            pipeline = NativePipelines.create(context, renderPass, pipelineLayout, key, layout, vertex, fragment);
            return new NativeTexturedQuadPresenter(context, swapchain, renderPass, imageViews, framebuffers,
                    setLayout, descriptorPool, descriptorSet, pipelineLayout, pipeline,
                    vertexBuffer, texture, staging, sampler, presentDone,
                    textureWidth, textureHeight, source);
        } catch (Throwable error) {
            for (long semaphore : presentDone) {
                if (semaphore != VK_NULL_HANDLE) {
                    vkDestroySemaphore(device, semaphore, null);
                }
            }
            if (pipeline != VK_NULL_HANDLE) {
                vkDestroyPipeline(device, pipeline, null);
            }
            if (pipelineLayout != VK_NULL_HANDLE) {
                vkDestroyPipelineLayout(device, pipelineLayout, null);
            }
            if (descriptorPool != VK_NULL_HANDLE) {
                vkDestroyDescriptorPool(device, descriptorPool, null);
            }
            if (setLayout != VK_NULL_HANDLE) {
                vkDestroyDescriptorSetLayout(device, setLayout, null);
            }
            if (sampler != VK_NULL_HANDLE) {
                vkDestroySampler(device, sampler, null);
            }
            if (staging != null) {
                staging.close(device);
            }
            if (texture != null) {
                texture.close(device);
            }
            if (vertexBuffer != null) {
                vertexBuffer.close(device);
            }
            for (long framebuffer : framebuffers) {
                if (framebuffer != VK_NULL_HANDLE) {
                    vkDestroyFramebuffer(device, framebuffer, null);
                }
            }
            for (long imageView : imageViews) {
                if (imageView != VK_NULL_HANDLE) {
                    vkDestroyImageView(device, imageView, null);
                }
            }
            if (renderPass != VK_NULL_HANDLE) {
                vkDestroyRenderPass(device, renderPass, null);
            }
            throw error;
        }
    }

    /** Sommets du quad pour une source stockée de haut en bas (motif généré). */
    static byte[] vertexBytes() {
        return vertexBytes(false);
    }

    /**
     * Sommets du quad ; {@code bottomUpSource} = true pour une source dont la première ligne
     * est le bas de l'image ({@code glReadPixels} : frame du jeu), false pour une source
     * stockée de haut en bas (motif généré).
     */
    static byte[] vertexBytes(boolean bottomUpSource) {
        float[] vertices = bottomUpSource ? VERTICES_BOTTOM_UP : VERTICES_TOP_DOWN;
        ByteBuffer buffer = ByteBuffer.allocate(vertices.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : vertices) {
            buffer.putFloat(value);
        }
        return buffer.array();
    }

    /** Damier 8 px : violet Xaltar (139,92,246) et sombre (24,26,34), alpha 255. */
    public static byte[] patternPixels(int size) {
        return patternPixels(size, 0);
    }

    /** Damier 8 px décalé horizontalement de {@code shift} pixels (défilement). */
    public static byte[] patternPixels(int size, int shift) {
        byte[] pixels = new byte[size * size * 4];
        int index = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int shifted = (((x + shift) % size) + size) % size;
                boolean light = ((shifted / 8) + (y / 8)) % 2 == 0;
                pixels[index++] = (byte) (light ? 139 : 24);
                pixels[index++] = (byte) (light ? 92 : 26);
                pixels[index++] = (byte) (light ? 246 : 34);
                pixels[index++] = (byte) 255;
            }
        }
        return pixels;
    }

    /**
     * Phase (0..15) du damier après {@code nanos} écoulées : cadencée sur le **temps**, pas sur
     * le nombre de frames (à 1000 FPS présentés en immédiat, une phase par frame s'aliase et
     * le damier paraît figé).
     */
    public static int patternPhase(long nanos) {
        long elapsed = Math.max(0L, nanos);
        long pixels = (elapsed * PATTERN_PIXELS_PER_SECOND) / 1_000_000_000L;
        return (int) Math.floorMod(pixels, (long) PATTERN_PHASES);
    }

    /** Motif défilant pour une phase donnée : cache de 16 phases, zéro allocation par frame. */
    public static byte[] patternForPhase(int phase) {
        int index = Math.floorMod(phase, PATTERN_PHASES);
        byte[] cached = PHASE_CACHE[index];
        if (cached == null) {
            cached = patternPixels(TEXTURE_SIZE, index);
            PHASE_CACHE[index] = cached;
        }
        return cached;
    }

    /** Remplace le contenu de la texture (staging → image, attente GPU) : textures dynamiques. */
    public void updateTexture(byte[] rgba) {
        int expected = textureWidth * textureHeight * 4;
        if (rgba == null || rgba.length != expected) {
            throw new IllegalArgumentException("texture attendue : " + expected + " octets");
        }
        ByteBuffer mapping = stagingMapping;
        if (mapping != null) {
            mapping.clear();
            mapping.put(rgba);
        } else {
            staging.write(context.device(), rgba);
        }
        uploadTexture(context, texture, staging, textureWidth, textureHeight);
    }

    /** Copie le staging dans l'image (UNDEFINED → TRANSFER_DST → SHADER_READ_ONLY) puis attend la fin. */
    private static void uploadTexture(VulkanContext context, NativeResources.Image texture,
            NativeResources.Buffer staging, int width, int height) {
        VkCommandBuffer commandBuffer = context.commandBuffer();
        try (MemoryStack stack = stackPush()) {
            check(vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer");
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer");
            VkImageMemoryBarrier.Buffer barrier = textureBarrier(stack, texture.handle(),
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    0, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, barrier);
            vkCmdCopyBufferToImage(commandBuffer, staging.handle(), texture.handle(),
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegion(stack, width, height));
            barrier.get(0)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    0, null, null, barrier);
            check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(stack.pointers(commandBuffer));
            check(vkQueueSubmit(context.graphicsQueue(), submit, VK_NULL_HANDLE), "vkQueueSubmit (upload)");
            check(vkQueueWaitIdle(context.graphicsQueue()), "vkQueueWaitIdle (upload)");
        }
    }

    /** Barrière de layout d'image pour la texture du quad. */
    private static VkImageMemoryBarrier.Buffer textureBarrier(MemoryStack stack, long image,
            int oldLayout, int newLayout, int srcAccess, int dstAccess) {
        VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
        barrier.get(0)
                .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(range);
        return barrier;
    }

    /** Région de copie staging → texture (width×height RGBA, lignes compactes). */
    private static VkBufferImageCopy.Buffer copyRegion(MemoryStack stack, int width, int height) {
        VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
        region.get(0)
                .bufferOffset(0)
                .bufferRowLength(0)
                .bufferImageHeight(0)
                .imageSubresource(sub -> sub
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(0)
                        .baseArrayLayer(0)
                        .layerCount(1))
                .imageOffset(offset -> offset.x(0).y(0).z(0))
                .imageExtent(extent -> extent.width(width).height(height).depth(1));
        return region;
    }

    private static long createRenderPass(VkDevice device, int format, MemoryStack stack) {
        VkAttachmentDescription.Buffer attachment = VkAttachmentDescription.calloc(1, stack);
        attachment.get(0)
                .format(format)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .finalLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        VkAttachmentReference.Buffer reference = VkAttachmentReference.calloc(1, stack);
        reference.get(0).attachment(0).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
        subpass.get(0)
                .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                .colorAttachmentCount(1)
                .pColorAttachments(reference);
        VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO)
                .pAttachments(attachment)
                .pSubpasses(subpass);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateRenderPass(device, info, null, out), "vkCreateRenderPass (natif)");
        return out.get(0);
    }

    private static long createImageView(VkDevice device, long image, int format, MemoryStack stack) {
        VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format)
                .subresourceRange(range -> range
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0)
                        .levelCount(1)
                        .baseArrayLayer(0)
                        .layerCount(1));
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateImageView(device, info, null, out), "vkCreateImageView (natif)");
        return out.get(0);
    }

    private static long createFramebuffer(
            VkDevice device, long renderPass, long imageView, int width, int height, MemoryStack stack) {
        VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO)
                .renderPass(renderPass)
                .attachmentCount(1)
                .pAttachments(stack.longs(imageView))
                .width(width)
                .height(height)
                .layers(1);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateFramebuffer(device, info, null, out), "vkCreateFramebuffer (natif)");
        return out.get(0);
    }

    /** Rend le quad texturé dans l'image de swapchain acquise puis la présente. */
    public void renderAndPresent() {
        present(null, null, false);
    }

    /**
     * Présente en réutilisant le contenu déjà écrit dans le staging mappé
     * ({@link #stagingView()}) : zéro copie CPU supplémentaire (lecture GL → mémoire Vulkan).
     */
    public void renderAndPresentStaged() {
        present(null, null, true);
    }

    /**
     * Vue directe sur le staging mappé en permanence (mémoire hôte cohérente) : la lecture
     * OpenGL écrit dedans et {@link #renderAndPresentStaged()} l'envoie au GPU — une seule
     * copie de la frame au lieu de deux.
     */
    public ByteBuffer stagingView() {
        ByteBuffer mapping = stagingMapping;
        if (mapping == null) {
            long size = (long) textureWidth * textureHeight * 4L;
            try (MemoryStack stack = stackPush()) {
                PointerBuffer pointer = stack.mallocPointer(1);
                check(vkMapMemory(context.device(), staging.memory(), 0, size, 0, pointer),
                        "vkMapMemory (staging natif)");
                mapping = MemoryUtil.memByteBuffer(pointer.get(0), (int) size);
                stagingMapping = mapping;
            }
        }
        return mapping;
    }

    /**
     * Rend le quad texturé et présente ; si {@code rgba} est fourni, la texture est remplacée
     * dans la même soumission (staging → copie → barrières → draw) : textures dynamiques par frame.
     */
    public void renderAndPresent(byte[] rgba) {
        int expected = textureWidth * textureHeight * 4;
        if (rgba != null && rgba.length != expected) {
            throw new IllegalArgumentException("texture attendue : " + expected + " octets");
        }
        present(rgba, null, false);
    }

    /** Variante buffer direct (frame du jeu lue par {@code glReadPixels}) : aucune copie Java. */
    public void renderAndPresent(ByteBuffer rgba) {
        int expected = textureWidth * textureHeight * 4;
        if (rgba != null && rgba.remaining() != expected) {
            throw new IllegalArgumentException("texture attendue : " + expected + " octets");
        }
        present(null, rgba, false);
    }

    /**
     * Attend la fin de la soumission précédente avant de réécrire le staging mappé : la
     * lecture OpenGL peut ainsi écrire dans la mémoire Vulkan sans course avec le
     * {@code vkCmdCopyBufferToImage} de la frame précédente. Appelée automatiquement par
     * {@code present} si l'appelant ne l'a pas déjà fait.
     */
    public void awaitPreviousSubmit() {
        if (fenceWaited) {
            return;
        }
        VkDevice device = context.device();
        check(vkWaitForFences(device, swapchain.fence(), true, NO_TIMEOUT), "vkWaitForFences");
        check(vkResetFences(device, swapchain.fence()), "vkResetFences");
        fenceWaited = true;
    }

    private void present(byte[] bytes, ByteBuffer direct, boolean staged) {
        long frameBegin = System.nanoTime();
        VkDevice device = context.device();
        VkQueue queue = context.graphicsQueue();
        VkCommandBuffer commandBuffer = context.commandBuffer();
        boolean upload = bytes != null || direct != null || staged;
        try (MemoryStack stack = stackPush()) {
            // Attente de la soumission précédente (pas de la présentation) : libère le command
            // buffer, le staging et les sémaphores avant de réécrire la texture.
            awaitPreviousSubmit();
            if (bytes != null) {
                if (stagingMapping != null) {
                    stagingMapping.clear();
                    stagingMapping.put(bytes);
                } else {
                    staging.write(device, bytes);
                }
            } else if (direct != null) {
                if (stagingMapping != null) {
                    stagingMapping.clear();
                    stagingMapping.put(direct);
                } else {
                    staging.write(device, direct);
                }
            }
            IntBuffer imageIndex = stack.mallocInt(1);
            long acquireStart = System.nanoTime();
            int acquire = vkAcquireNextImageKHR(device, swapchain.handle(), NO_TIMEOUT,
                    swapchain.imageAvailable(), VK_NULL_HANDLE, imageIndex);
            acquireNanos = System.nanoTime() - acquireStart;
            if (acquire != VK_SUCCESS && acquire != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkAcquireNextImageKHR a échoué (VkResult " + acquire + ")");
            }
            int index = imageIndex.get(0);
            check(vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer");
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer");
            if (upload) {
                VkImageMemoryBarrier.Buffer barrier = textureBarrier(stack, texture.handle(),
                        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
                vkCmdPipelineBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0, null, null, barrier);
                vkCmdCopyBufferToImage(commandBuffer, staging.handle(), texture.handle(),
                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegion(stack, textureWidth, textureHeight));
                barrier.get(0)
                        .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                        .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                        .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                vkCmdPipelineBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                        0, null, null, barrier);
            }
            VkClearValue.Buffer clear = VkClearValue.calloc(1, stack);
            clear.get(0).color().float32(0, 0.05f).float32(1, 0.06f).float32(2, 0.10f).float32(3, 1.0f);
            VkRenderPassBeginInfo renderPassInfo = VkRenderPassBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(renderPass)
                    .framebuffer(framebuffers[index])
                    .renderArea(area -> area
                            .offset(offset -> offset.x(0).y(0))
                            .extent(extent -> extent.width(swapchain.width()).height(swapchain.height())))
                    .pClearValues(clear);
            vkCmdBeginRenderPass(commandBuffer, renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);
            vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
            vkCmdBindVertexBuffers(commandBuffer, 0, stack.longs(vertexBuffer.handle()), stack.longs(0L));
            vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                    stack.longs(descriptorSet), null);
            VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
            viewport.get(0)
                    .x(0.0f)
                    .y(0.0f)
                    .width(swapchain.width())
                    .height(swapchain.height())
                    .minDepth(0.0f)
                    .maxDepth(1.0f);
            vkCmdSetViewport(commandBuffer, 0, viewport);
            VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
            scissor.get(0)
                    .offset(offset -> offset.x(0).y(0))
                    .extent(extent -> extent.width(swapchain.width()).height(swapchain.height()));
            vkCmdSetScissor(commandBuffer, 0, scissor);
            vkCmdDraw(commandBuffer, 6, 1, 0, 0);
            vkCmdEndRenderPass(commandBuffer);
            check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");

            LongBuffer waitSemaphore = stack.longs(swapchain.imageAvailable());
            IntBuffer waitStages = stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
            PointerBuffer commandBuffers = stack.pointers(commandBuffer);
            // Un sémaphore « rendu fini » par image de swapchain : la présentation de l'image N
            // attend son propre sémaphore sans bloquer les frames suivantes.
            LongBuffer signalSemaphore = stack.longs(presentDone[index]);
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(waitSemaphore)
                    .pWaitDstStageMask(waitStages)
                    .pCommandBuffers(commandBuffers)
                    .pSignalSemaphores(signalSemaphore);
            check(vkQueueSubmit(queue, submit, swapchain.fence()), "vkQueueSubmit");
            fenceWaited = false;

            VkPresentInfoKHR present = VkPresentInfoKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .pWaitSemaphores(signalSemaphore)
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(swapchain.handle()))
                    .pImageIndices(stack.ints(index));
            long presentStart = System.nanoTime();
            int presented = vkQueuePresentKHR(queue, present);
            presentNanos = System.nanoTime() - presentStart;
            if (presented != VK_SUCCESS && presented != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkQueuePresentKHR a échoué (VkResult " + presented + ")");
            }
            frameNanos = System.nanoTime() - frameBegin;
        }
    }

    /** Sémaphores « rendu fini » : un par image de swapchain (réutilisés sans attente de file). */
    private static long[] createPresentSemaphores(VkDevice device, int count, MemoryStack stack) {
        VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
        long[] semaphores = new long[count];
        LongBuffer out = stack.mallocLong(1);
        for (int index = 0; index < count; index++) {
            check(vkCreateSemaphore(device, info, null, out), "vkCreateSemaphore (présentation)");
            semaphores[index] = out.get(0);
        }
        return semaphores;
    }

    /** Durée du dernier {@code vkQueuePresentKHR} : révèle un plafond d'affichage (≈ 16,7 ms). */
    public long presentNanos() {
        return presentNanos;
    }

    /** Durée du dernier {@code vkAcquireNextImageKHR} : attente de libération d'une image. */
    public long acquireNanos() {
        return acquireNanos;
    }

    /** Durée totale du dernier {@code renderAndPresent} (attente GPU + enregistrement + présent). */
    public long frameNanos() {
        return frameNanos;
    }

    public String describe() {
        return "quad texturé " + textureWidth + "x" + textureHeight + " (" + source
                + "), sampler + 1 set COMBINED_IMAGE_SAMPLER, 1 pipeline, "
                + framebuffers.length + " framebuffers " + swapchain.width() + "x" + swapchain.height()
                + ", format " + swapchain.format() + ", " + presentDone.length
                + " sémaphores de présentation (1 par image, sans attente de file)";
    }

    public int textureWidth() {
        return textureWidth;
    }

    public int textureHeight() {
        return textureHeight;
    }

    /** Libellé de la source de la texture ({@code damier} ou {@code frame du jeu}). */
    public String source() {
        return source;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        VkDevice device = context.device();
        context.waitIdle();
        vkDestroyPipeline(device, pipeline, null);
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        vkDestroyDescriptorPool(device, descriptorPool, null);
        vkDestroyDescriptorSetLayout(device, setLayout, null);
        vkDestroySampler(device, sampler, null);
        for (long semaphore : presentDone) {
            vkDestroySemaphore(device, semaphore, null);
        }
        if (stagingMapping != null) {
            stagingMapping = null;
            vkUnmapMemory(device, staging.memory());
        }
        staging.close(device);
        texture.close(device);
        vertexBuffer.close(device);
        for (long framebuffer : framebuffers) {
            vkDestroyFramebuffer(device, framebuffer, null);
        }
        for (long imageView : imageViews) {
            vkDestroyImageView(device, imageView, null);
        }
        vkDestroyRenderPass(device, renderPass, null);
    }

    private static void check(int result, String call) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(call + " a échoué (VkResult " + result + ")");
        }
    }
}
