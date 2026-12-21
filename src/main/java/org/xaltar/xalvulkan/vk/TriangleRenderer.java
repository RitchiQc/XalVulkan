package org.xaltar.xalvulkan.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Pipeline graphique Vulkan minimal (étape V3) : render pass sur les images de
 * la swapchain, shaders GLSL compilés en SPIR-V (shaderc), pipeline et
 * affichage d'un triangle dégradé. Le rendu Minecraft reste encore assuré par
 * OpenGL : cette démonstration remplace l'image de la fenêtre sur demande
 * ({@code -Dxalvulkan.frame=true}).
 */
public final class TriangleRenderer implements AutoCloseable {
    static final String VERTEX_SHADER = """
            #version 450
            layout(location = 0) out vec3 outColor;
            layout(push_constant) uniform Push {
                float time;
            } push;
            void main() {
                vec2 vertices[3] = vec2[](
                    vec2(0.0, 0.7),
                    vec2(-0.7, -0.6),
                    vec2(0.7, -0.6));
                vec3 colors[3] = vec3[](
                    vec3(0.545, 0.361, 0.965),
                    vec3(1.0, 0.55, 0.2),
                    vec3(0.2, 0.85, 0.6));
                float angle = push.time * 0.8;
                float c = cos(angle);
                float s = sin(angle);
                vec2 p = vertices[gl_VertexIndex];
                gl_Position = vec4(p.x * c - p.y * s, p.x * s + p.y * c, 0.0, 1.0);
                outColor = colors[gl_VertexIndex];
            }
            """;

    static final String FRAGMENT_SHADER = """
            #version 450
            layout(location = 0) in vec3 inColor;
            layout(location = 0) out vec4 outColor;
            void main() {
                outColor = vec4(inColor, 1.0);
            }
            """;

    private static final long NO_TIMEOUT = ~0L;

    private final VulkanContext context;
    private final Swapchain swapchain;
    private final long renderPass;
    private final long[] imageViews;
    private final long[] framebuffers;
    private final long pipelineLayout;
    private final long pipeline;
    private boolean closed;

    private TriangleRenderer(
            VulkanContext context,
            Swapchain swapchain,
            long renderPass,
            long[] imageViews,
            long[] framebuffers,
            long pipelineLayout,
            long pipeline) {
        this.context = context;
        this.swapchain = swapchain;
        this.renderPass = renderPass;
        this.imageViews = imageViews;
        this.framebuffers = framebuffers;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
    }

    public static TriangleRenderer create(VulkanContext context, Swapchain swapchain) {
        VkDevice device = context.device();
        long renderPass = VK_NULL_HANDLE;
        long[] imageViews = new long[swapchain.images().length];
        long[] framebuffers = new long[imageViews.length];
        long pipelineLayout = VK_NULL_HANDLE;
        long pipeline = VK_NULL_HANDLE;
        try (MemoryStack stack = stackPush()) {
            renderPass = createRenderPass(device, swapchain.format(), stack);
            for (int index = 0; index < imageViews.length; index++) {
                imageViews[index] = createImageView(device, swapchain.images()[index], swapchain.format(), stack);
                framebuffers[index] = createFramebuffer(
                        device, renderPass, imageViews[index], swapchain.width(), swapchain.height(), stack);
            }
            pipelineLayout = createPipelineLayout(device, stack);
            pipeline = createPipeline(device, renderPass, pipelineLayout, stack);
            return new TriangleRenderer(context, swapchain, renderPass, imageViews, framebuffers,
                    pipelineLayout, pipeline);
        } catch (Throwable error) {
            if (pipeline != VK_NULL_HANDLE) {
                vkDestroyPipeline(device, pipeline, null);
            }
            if (pipelineLayout != VK_NULL_HANDLE) {
                vkDestroyPipelineLayout(device, pipelineLayout, null);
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
        check(vkCreateRenderPass(device, info, null, out), "vkCreateRenderPass");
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
        check(vkCreateImageView(device, info, null, out), "vkCreateImageView");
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
        check(vkCreateFramebuffer(device, info, null, out), "vkCreateFramebuffer");
        return out.get(0);
    }

    private static long createPipelineLayout(VkDevice device, MemoryStack stack) {
        VkPushConstantRange.Buffer pushConstant = VkPushConstantRange.calloc(1, stack);
        pushConstant.get(0)
                .stageFlags(VK_SHADER_STAGE_VERTEX_BIT)
                .offset(0)
                .size(4);
        VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pPushConstantRanges(pushConstant);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreatePipelineLayout(device, info, null, out), "vkCreatePipelineLayout");
        return out.get(0);
    }

    private static long createShaderModule(VkDevice device, byte[] spirv, MemoryStack stack) {
        ByteBuffer code = MemoryUtil.memAlloc(spirv.length);
        try {
            code.put(spirv).flip();
            VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(code);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateShaderModule(device, info, null, out), "vkCreateShaderModule");
            return out.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }

    private static long createPipeline(VkDevice device, long renderPass, long layout, MemoryStack stack) {
        byte[] vertexSpirv = ShaderCompiler.compile(
                "xalvulkan.vert", Shaderc.shaderc_glsl_vertex_shader, VERTEX_SHADER);
        byte[] fragmentSpirv = ShaderCompiler.compile(
                "xalvulkan.frag", Shaderc.shaderc_glsl_fragment_shader, FRAGMENT_SHADER);
        long vertexModule = createShaderModule(device, vertexSpirv, stack);
        long fragmentModule = createShaderModule(device, fragmentSpirv, stack);
        try {
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK_SHADER_STAGE_VERTEX_BIT)
                    .module(vertexModule)
                    .pName(stack.UTF8("main"));
            stages.get(1)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK_SHADER_STAGE_FRAGMENT_BIT)
                    .module(fragmentModule)
                    .pName(stack.UTF8("main"));
            VkPipelineVertexInputStateCreateInfo vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO);
            VkPipelineInputAssemblyStateCreateInfo inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                    .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST)
                    .primitiveRestartEnable(false);
            VkPipelineViewportStateCreateInfo viewportState = VkPipelineViewportStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                    .viewportCount(1)
                    .scissorCount(1);
            VkPipelineRasterizationStateCreateInfo rasterization = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                    .polygonMode(VK_POLYGON_MODE_FILL)
                    .cullMode(VK_CULL_MODE_NONE)
                    .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE)
                    .lineWidth(1.0f);
            VkPipelineMultisampleStateCreateInfo multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
            VkPipelineColorBlendAttachmentState.Buffer blendAttachment =
                    VkPipelineColorBlendAttachmentState.calloc(1, stack);
            blendAttachment.get(0)
                    .blendEnable(false)
                    .colorWriteMask(VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT
                            | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT);
            VkPipelineColorBlendStateCreateInfo colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
                    .pAttachments(blendAttachment);
            VkPipelineDynamicStateCreateInfo dynamicState = VkPipelineDynamicStateCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            pipelineInfo.get(0)
                    .sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAssembly)
                    .pViewportState(viewportState)
                    .pRasterizationState(rasterization)
                    .pMultisampleState(multisample)
                    .pColorBlendState(colorBlend)
                    .pDynamicState(dynamicState)
                    .layout(layout)
                    .renderPass(renderPass)
                    .subpass(0)
                    .basePipelineHandle(VK_NULL_HANDLE)
                    .basePipelineIndex(-1);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, pipelineInfo, null, out),
                    "vkCreateGraphicsPipelines");
            return out.get(0);
        } finally {
            vkDestroyShaderModule(device, vertexModule, null);
            vkDestroyShaderModule(device, fragmentModule, null);
        }
    }

    /** Rend un triangle dégradé (rotation lente selon {@code time}) dans l'image acquise puis la présente. */
    public String renderAndPresent(float time) {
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
            vkCmdPushConstants(commandBuffer, pipelineLayout, VK_SHADER_STAGE_VERTEX_BIT, 0, stack.floats(time));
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
            return "triangle rendu dans l'image " + index + " puis présenté";
        }
    }

    public String describe() {
        return "1 pipeline, " + framebuffers.length + " framebuffers "
                + swapchain.width() + "x" + swapchain.height() + ", format " + swapchain.format();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        VkDevice device = context.device();
        vkDeviceWaitIdle(device);
        vkDestroyPipeline(device, pipeline, null);
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        for (long framebuffer : framebuffers) {
            vkDestroyFramebuffer(device, framebuffer, null);
        }
        for (long imageView : imageViews) {
            vkDestroyImageView(device, imageView, null);
        }
        vkDestroyRenderPass(device, renderPass, null);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " a échoué (VkResult " + result + ")");
        }
    }
}
