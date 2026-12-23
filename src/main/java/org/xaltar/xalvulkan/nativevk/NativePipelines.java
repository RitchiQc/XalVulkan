package org.xaltar.xalvulkan.nativevk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkVertexInputAttributeDescription;
import org.lwjgl.vulkan.VkVertexInputBindingDescription;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Pipelines Vulkan natifs (début de Phase 1) : compilation d'un pipeline graphique à
 * partir d'une {@link PipelineKey} et de sources GLSL traduites par {@link GlslToSpirv}.
 * Le rendu du jeu reste en OpenGL ; ce module valide la chaîne (clé d'état, SPIR-V,
 * pipeline) derrière {@code -Dxalvulkan.native=true}.
 */
public final class NativePipelines {
    private static final String SMOKE_VERTEX = """
            #version 330 core
            void main() {
                vec2 pos = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
                gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
    private static final String SMOKE_FRAGMENT = """
            #version 330 core
            layout(location = 0) out vec4 color;
            void main() {
                color = vec4(0.545, 0.361, 0.965, 1.0);
            }
            """;

    private NativePipelines() {
    }

    /** Crée un pipeline graphique à partir de la clé d'état et des deux modules SPIR-V. */
    public static long create(
            VulkanContext context,
            long renderPass,
            long pipelineLayout,
            PipelineKey key,
            byte[] vertexSpirv,
            byte[] fragmentSpirv) {
        return create(context, renderPass, pipelineLayout, key, VertexLayout.empty(),
                vertexSpirv, fragmentSpirv);
    }

    /** Variante avec un flux de sommets (binding 0) décrit par {@link VertexLayout}. */
    public static long create(
            VulkanContext context,
            long renderPass,
            long pipelineLayout,
            PipelineKey key,
            VertexLayout layout,
            byte[] vertexSpirv,
            byte[] fragmentSpirv) {
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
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
                if (!layout.isEmpty()) {
                    VkVertexInputBindingDescription.Buffer bindings =
                            VkVertexInputBindingDescription.calloc(1, stack);
                    bindings.get(0)
                            .binding(0)
                            .stride(layout.stride())
                            .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
                    VkVertexInputAttributeDescription.Buffer attributes =
                            VkVertexInputAttributeDescription.calloc(layout.attributes().size(), stack);
                    for (int index = 0; index < layout.attributes().size(); index++) {
                        VertexLayout.Attribute attribute = layout.attributes().get(index);
                        attributes.get(index)
                                .location(attribute.location())
                                .binding(0)
                                .format(attributeFormat(attribute.format()))
                                .offset(attribute.offset());
                    }
                    vertexInput
                            .pVertexBindingDescriptions(bindings)
                            .pVertexAttributeDescriptions(attributes);
                }
                VkPipelineInputAssemblyStateCreateInfo inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                        .topology(topology(key.topology()))
                        .primitiveRestartEnable(false);
                VkPipelineViewportStateCreateInfo viewportState = VkPipelineViewportStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                        .viewportCount(1)
                        .scissorCount(1);
                VkPipelineRasterizationStateCreateInfo rasterization = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                        .polygonMode(VK_POLYGON_MODE_FILL)
                        .cullMode(cull(key.cull()))
                        .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE)
                        .lineWidth(1.0f);
                VkPipelineMultisampleStateCreateInfo multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                        .rasterizationSamples(samples(key.samples()));
                VkPipelineDepthStencilStateCreateInfo depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                        .depthTestEnable(key.depthTest())
                        .depthWriteEnable(key.depthWrite())
                        .depthCompareOp(VK_COMPARE_OP_LESS_OR_EQUAL)
                        .minDepthBounds(0.0f)
                        .maxDepthBounds(1.0f);
                VkPipelineColorBlendAttachmentState.Buffer blendAttachment =
                        VkPipelineColorBlendAttachmentState.calloc(1, stack);
                blendAttachment.get(0)
                        .blendEnable(key.blend() == PipelineKey.Blend.ALPHA)
                        .srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA)
                        .dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                        .colorBlendOp(VK_BLEND_OP_ADD)
                        .srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE)
                        .dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                        .alphaBlendOp(VK_BLEND_OP_ADD)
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
                        .pDepthStencilState(depthStencil)
                        .pColorBlendState(colorBlend)
                        .pDynamicState(dynamicState)
                        .layout(pipelineLayout)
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
    }

    /**
     * Test de fumée : ressources natives (buffer, image + vue, sampler) + render pass +
     * layout + pipeline minimal, compilés puis détruits. Valide GLSL → SPIR-V → PSO et
     * les allocations GPU du backend natif sans toucher au rendu du jeu.
     */
    public static String smokeTest(VulkanContext context) {
        VkDevice device = context.device();
        NativeResources.Buffer buffer = NativeResources.createBuffer(context, 64L,
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        NativeResources.Image image = null;
        long sampler = VK_NULL_HANDLE;
        try {
            buffer.write(device, new byte[64]);
            image = NativeResources.createImage(context, 64, 64, VK_FORMAT_R8G8B8A8_UNORM,
                    VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
            sampler = NativeResources.createLinearSampler(device);
            try (MemoryStack stack = stackPush()) {
                VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(1, stack);
                attachments.get(0)
                        .format(VK_FORMAT_B8G8R8A8_UNORM)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                        .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                VkAttachmentReference.Buffer reference = VkAttachmentReference.calloc(1, stack);
                reference.get(0)
                        .attachment(0)
                        .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
                subpass.get(0)
                        .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                        .colorAttachmentCount(1)
                        .pColorAttachments(reference);
                VkRenderPassCreateInfo renderPassInfo = VkRenderPassCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO)
                        .pAttachments(attachments)
                        .pSubpasses(subpass);
                LongBuffer out = stack.mallocLong(1);
                check(vkCreateRenderPass(device, renderPassInfo, null, out), "vkCreateRenderPass");
                long renderPass = out.get(0);
                long layout = 0L;
                long pipeline = 0L;
                try {
                    VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                            .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO);
                    check(vkCreatePipelineLayout(device, layoutInfo, null, out), "vkCreatePipelineLayout");
                    layout = out.get(0);
                    byte[] vertex = GlslToSpirv.compile("native.smoke.vert", true, SMOKE_VERTEX);
                    byte[] fragment = GlslToSpirv.compile("native.smoke.frag", false, SMOKE_FRAGMENT);
                    PipelineKey key = PipelineKey.standard(
                            "native.smoke", VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_UNDEFINED);
                    pipeline = create(context, renderPass, layout, key, vertex, fragment);
                    return "pipeline natif compilé (SPIR-V " + vertex.length + "+" + fragment.length
                            + " octets, clé " + key.cacheKey()
                            + ") + ressources natives (buffer 64 o, image 64x64 + vue, sampler)";
                } finally {
                    if (pipeline != 0L) {
                        vkDestroyPipeline(device, pipeline, null);
                    }
                    if (layout != 0L) {
                        vkDestroyPipelineLayout(device, layout, null);
                    }
                    vkDestroyRenderPass(device, renderPass, null);
                }
            }
        } finally {
            if (sampler != VK_NULL_HANDLE) {
                vkDestroySampler(device, sampler, null);
            }
            if (image != null) {
                image.close(device);
            }
            buffer.close(device);
        }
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

    private static int attributeFormat(VertexLayout.Format format) {
        return switch (format) {
            case FLOAT2 -> VK_FORMAT_R32G32_SFLOAT;
            case FLOAT3 -> VK_FORMAT_R32G32B32_SFLOAT;
            case FLOAT4 -> VK_FORMAT_R32G32B32A32_SFLOAT;
            case UBYTE4_NORMALIZED -> VK_FORMAT_R8G8B8A8_UNORM;
        };
    }

    private static int topology(PipelineKey.Topology topology) {
        return switch (topology) {
            case TRIANGLES -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
            case LINES -> VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
            case POINTS -> VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
        };
    }

    private static int cull(PipelineKey.Cull cull) {
        return switch (cull) {
            case NONE -> VK_CULL_MODE_NONE;
            case BACK -> VK_CULL_MODE_BACK_BIT;
            case FRONT -> VK_CULL_MODE_FRONT_BIT;
        };
    }

    private static int samples(int count) {
        return switch (count) {
            case 1 -> VK_SAMPLE_COUNT_1_BIT;
            case 2 -> VK_SAMPLE_COUNT_2_BIT;
            case 4 -> VK_SAMPLE_COUNT_4_BIT;
            case 8 -> VK_SAMPLE_COUNT_8_BIT;
            default -> VK_SAMPLE_COUNT_1_BIT;
        };
    }

    private static void check(int result, String call) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(call + " a échoué (VkResult " + result + ")");
        }
    }
}

