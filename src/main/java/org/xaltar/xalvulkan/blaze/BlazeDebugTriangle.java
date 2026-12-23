package org.xaltar.xalvulkan.blaze;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.nativevk.GlslToSpirv;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Triangle plein ecran vert de diagnostic : verifie qu'une render pass/framebuffer accepte un draw simple. */
final class BlazeDebugTriangle {
    private static final Map<Long, Long> PIPELINES = new HashMap<>();

    private BlazeDebugTriangle() {
    }

    static void draw(VkCommandBuffer buffer, long renderPass, int width, int height) {
        try {
            VulkanContext context = Blaze.context();
            if (context == null) {
                return;
            }
            VkDevice vk = context.device();
            Long pipeline = PIPELINES.get(renderPass);
            if (pipeline == null) {
                pipeline = build(vk, renderPass);
                PIPELINES.put(renderPass, pipeline);
            }
            vkCmdBindPipeline(buffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
            try (MemoryStack stack = stackPush()) {
                VkViewport.Buffer vp = VkViewport.calloc(1, stack);
                vp.get(0).x(0f).y(0f).width(width).height(height).minDepth(0f).maxDepth(1f);
                vkCmdSetViewport(buffer, 0, vp);
                VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
                sc.get(0).offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height));
                vkCmdSetScissor(buffer, 0, sc);
            }
            vkCmdDraw(buffer, 3, 1, 0, 0);
            Blaze.trace("debug triangle " + width + "x" + height);
        } catch (Throwable error) {
            Blaze.trace("debug triangle echec " + error);
        }
    }

    private static long build(VkDevice vk, long renderPass) {
        try (MemoryStack stack = stackPush()) {
            byte[] vert = GlslToSpirv.compile("dbg:v", true,
                    "#version 450\nlayout(location=0) out vec2 uv;\nvoid main(){vec2 p=vec2(gl_VertexIndex==1?3.0:-1.0, gl_VertexIndex==2?3.0:-1.0); uv=p; gl_Position=vec4(p,0.0,1.0);}\n");
            byte[] frag = GlslToSpirv.compile("dbg:f", false,
                    "#version 450\nlayout(location=0) in vec2 uv;\nlayout(location=0) out vec4 color;\nvoid main(){color=vec4(0.0,1.0,0.0,1.0);}\n");
            LongBuffer out = stack.mallocLong(1);
            long vm = BlazePipelines.module(vk, stack, vert, out);
            long fm = BlazePipelines.module(vk, stack, frag, out);
            try {
                BlazeResources.check(vkCreatePipelineLayout(vk, VkPipelineLayoutCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO), null, out),
                        "vkCreatePipelineLayout (debug)");
                long pl = out.get(0);
                java.nio.ByteBuffer mainName = stack.UTF8("main");
                VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
                stages.get(0).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_VERTEX_BIT).module(vm).pName(mainName);
                stages.get(1).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fm).pName(mainName);
                VkPipelineVertexInputStateCreateInfo vi = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO);
                VkPipelineInputAssemblyStateCreateInfo ia = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                        .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
                VkPipelineViewportStateCreateInfo vp = VkPipelineViewportStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO).viewportCount(1).scissorCount(1);
                VkPipelineRasterizationStateCreateInfo rs = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                        .polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE)
                        .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1.0f);
                VkPipelineMultisampleStateCreateInfo ms = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                        .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
                VkPipelineDepthStencilStateCreateInfo ds = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO);
                VkPipelineColorBlendAttachmentState.Buffer att = VkPipelineColorBlendAttachmentState.calloc(1, stack);
                att.get(0).blendEnable(false).colorWriteMask(0xF);
                VkPipelineColorBlendStateCreateInfo cb = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO).pAttachments(att);
                VkPipelineDynamicStateCreateInfo dyn = VkPipelineDynamicStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                        .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
                VkGraphicsPipelineCreateInfo.Buffer info = VkGraphicsPipelineCreateInfo.calloc(1, stack);
                info.get(0).sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO).pStages(stages)
                        .pVertexInputState(vi).pInputAssemblyState(ia).pViewportState(vp)
                        .pRasterizationState(rs).pMultisampleState(ms).pDepthStencilState(ds)
                        .pColorBlendState(cb).pDynamicState(dyn).layout(pl).renderPass(renderPass).subpass(0);
                BlazeResources.check(vkCreateGraphicsPipelines(vk, VK_NULL_HANDLE, info, null, out),
                        "vkCreateGraphicsPipelines (debug)");
                return out.get(0);
            } finally {
                vkDestroyShaderModule(vk, vm, null);
                vkDestroyShaderModule(vk, fm, null);
            }
        }
    }
}
