package org.xaltar.xalvulkan.nativevk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkClearValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkViewport;
import org.xaltar.xalvulkan.vk.Swapchain;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.vkAcquireNextImageKHR;
import static org.lwjgl.vulkan.KHRSwapchain.vkQueuePresentKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Premier rendu Vulkan natif présenté (Phase 1, jalon 0) : triangle plein écran dégradé
 * tiré d'un buffer de sommets ({@link VertexLayout} + {@link NativeResources} +
 * {@link NativePipelines}), rendu dans l'image de swapchain puis présenté. Remplace le
 * démo {@code TriangleRenderer} quand {@code -Dxalvulkan.native=true} est actif
 * ({@code -Dxalvulkan.frame=true}) : valide la chaîne native de bout en bout.
 */
public final class NativeTrianglePresenter implements AutoCloseable {
    private static final long NO_TIMEOUT = ~0L;
    private static final int VERTEX_STRIDE = 20;

    private static final String VERTEX_SHADER = """
            #version 450
            layout(location = 0) in vec2 inPos;
            layout(location = 1) in vec3 inColor;
            layout(location = 0) out vec3 outColor;
            void main() {
                gl_Position = vec4(inPos, 0.0, 1.0);
                outColor = inColor;
            }
            """;
    private static final String FRAGMENT_SHADER = """
            #version 450
            layout(location = 0) in vec3 inColor;
            layout(location = 0) out vec4 outColor;
            void main() {
                outColor = vec4(inColor, 1.0);
            }
            """;

    /** Triangle plein écran : violet Xaltar → orange → vert. */
    private static final float[] VERTICES = {
            -1.0f, -1.0f, 0.545f, 0.361f, 0.965f,
            3.0f, -1.0f, 1.0f, 0.55f, 0.2f,
            -1.0f, 3.0f, 0.2f, 0.85f, 0.6f
    };

    private final VulkanContext context;
    private final Swapchain swapchain;
    private final long renderPass;
    private final long[] imageViews;
    private final long[] framebuffers;
    private final long pipelineLayout;
    private final long pipeline;
    private final NativeResources.Buffer vertexBuffer;
    private boolean closed;

    private NativeTrianglePresenter(
            VulkanContext context,
            Swapchain swapchain,
            long renderPass,
            long[] imageViews,
            long[] framebuffers,
            long pipelineLayout,
            long pipeline,
            NativeResources.Buffer vertexBuffer) {
        this.context = context;
        this.swapchain = swapchain;
        this.renderPass = renderPass;
        this.imageViews = imageViews;
        this.framebuffers = framebuffers;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
        this.vertexBuffer = vertexBuffer;
    }

    public static NativeTrianglePresenter create(VulkanContext context, Swapchain swapchain) {
        VkDevice device = context.device();
        long renderPass = VK_NULL_HANDLE;
        long[] imageViews = new long[swapchain.images().length];
        long[] framebuffers = new long[imageViews.length];
        long pipelineLayout = VK_NULL_HANDLE;
        long pipeline = VK_NULL_HANDLE;
        NativeResources.Buffer vertexBuffer = null;
        try (MemoryStack stack = stackPush()) {
            renderPass = createRenderPass(device, swapchain.format(), stack);
            for (int index = 0; index < imageViews.length; index++) {
                imageViews[index] = createImageView(device, swapchain.images()[index], swapchain.format(), stack);
                framebuffers[index] = createFramebuffer(
                        device, renderPass, imageViews[index], swapchain.width(), swapchain.height(), stack);
            }
            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreatePipelineLayout(device, layoutInfo, null, out), "vkCreatePipelineLayout (natif)");
            pipelineLayout = out.get(0);
            vertexBuffer = NativeResources.createBuffer(context, VERTEX_STRIDE * 3L,
                    VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            vertexBuffer.write(device, vertexBytes());
            VertexLayout layout = new VertexLayout(VERTEX_STRIDE, java.util.List.of(
                    new VertexLayout.Attribute(0, VertexLayout.Format.FLOAT2, 0),
                    new VertexLayout.Attribute(1, VertexLayout.Format.FLOAT3, 8)));
            PipelineKey key = PipelineKey.standard("nativevk.triangle", swapchain.format(), VK_FORMAT_UNDEFINED)
                    .withVertexLayout(1);
            byte[] vertex = GlslToSpirv.compile("nativevk.triangle.vert", true, VERTEX_SHADER);
            byte[] fragment = GlslToSpirv.compile("nativevk.triangle.frag", false, FRAGMENT_SHADER);
            pipeline = NativePipelines.create(context, renderPass, pipelineLayout, key, layout, vertex, fragment);
            return new NativeTrianglePresenter(context, swapchain, renderPass, imageViews, framebuffers,
                    pipelineLayout, pipeline, vertexBuffer);
        } catch (Throwable error) {
            if (pipeline != VK_NULL_HANDLE) {
                vkDestroyPipeline(device, pipeline, null);
            }
            if (pipelineLayout != VK_NULL_HANDLE) {
                vkDestroyPipelineLayout(device, pipelineLayout, null);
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

    /** Valeurs des sommets en little-endian (pos vec2 + couleur vec3). */
    static byte[] vertexBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(VERTICES.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : VERTICES) {
            buffer.putFloat(value);
        }
        return buffer.array();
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

    /** Rend le triangle natif dans l'image de swapchain acquise puis la présente. */
    public void renderAndPresent() {
        VkDevice device = context.device();
        VkQueue queue = context.graphicsQueue();
        VkCommandBuffer commandBuffer = context.commandBuffer();
        try (MemoryStack stack = stackPush()) {
            IntBuffer imageIndex = stack.mallocInt(1);
            int acquire = vkAcquireNextImageKHR(device, swapchain.handle(), NO_TIMEOUT,
                    swapchain.imageAvailable(), VK_NULL_HANDLE, imageIndex);
            if (acquire != VK_SUCCESS && acquire != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkAcquireNextImageKHR a échoué (VkResult " + acquire + ")");
            }
            int index = imageIndex.get(0);
            check(vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer");
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer");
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
            vkCmdDraw(commandBuffer, 3, 1, 0, 0);
            vkCmdEndRenderPass(commandBuffer);
            check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");

            LongBuffer waitSemaphore = stack.longs(swapchain.imageAvailable());
            IntBuffer waitStages = stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
            PointerBuffer commandBuffers = stack.pointers(commandBuffer);
            LongBuffer signalSemaphore = stack.longs(swapchain.renderFinished());
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(waitSemaphore)
                    .pWaitDstStageMask(waitStages)
                    .pCommandBuffers(commandBuffers)
                    .pSignalSemaphores(signalSemaphore);
            check(vkQueueSubmit(queue, submit, swapchain.fence()), "vkQueueSubmit");
            check(vkWaitForFences(device, swapchain.fence(), true, NO_TIMEOUT), "vkWaitForFences");
            check(vkResetFences(device, swapchain.fence()), "vkResetFences");

            VkPresentInfoKHR present = VkPresentInfoKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .pWaitSemaphores(signalSemaphore)
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(swapchain.handle()))
                    .pImageIndices(stack.ints(index));
            int presented = vkQueuePresentKHR(queue, present);
            if (presented != VK_SUCCESS && presented != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkQueuePresentKHR a échoué (VkResult " + presented + ")");
            }
            check(vkQueueWaitIdle(queue), "vkQueueWaitIdle");
        }
    }

    public String describe() {
        return "natif (nativevk) : 1 pipeline, " + framebuffers.length + " framebuffers "
                + swapchain.width() + "x" + swapchain.height() + ", format " + swapchain.format()
                + ", buffer sommets " + VERTEX_STRIDE + " o x 3 (VertexLayout)";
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


