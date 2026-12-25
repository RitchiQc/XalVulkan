package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.resources.Identifier;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Cache des pipelines Vulkan construits depuis les {@link RenderPipeline} de Blaze3D. */
final class BlazePipelines {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private static int traced;
    private static final boolean NO_DEPTH = System.getenv("XALVULKAN_BLAZE_NODEPTH") != null;
    private static final boolean NO_CULL = System.getenv("XALVULKAN_BLAZE_NOCULL") != null;

    private BlazePipelines() {
    }

    /** Pipeline Vulkan + layout de set 0 + table nom → binding (samplers puis uniformes). */
    record Pipeline(RenderPipeline source, long handle, long layout, long setLayout,
                    Map<String, Integer> bindings, int samplers, int uniformCount,
                    List<UniformType> uniforms, List<Integer> descriptorTypes, int colorFormat,
                    int depthFormat) {
        int binding(String name) {
            Integer value = bindings.get(name);
            return value == null ? -1 : value;
        }

        boolean isSampler(int binding) {
            return binding >= 0 && binding < descriptorTypes.size()
                    && descriptorTypes.get(binding) == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        }

        boolean isTexel(int binding) {
            return binding >= 0 && binding < descriptorTypes.size()
                    && descriptorTypes.get(binding) == VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
        }

        int texelBinding(String name) {
            Integer value = bindings.get(name);
            return value != null && isTexel(value) ? value : -1;
        }
    }

    private static final Map<Long, Pipeline> CACHE = new HashMap<>();
    private static final Map<Long, Object[]> NAMES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Long, String> LOCATIONS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Nom de binding par index (table reutilisee : evite une allocation par draw). */
    static Object[] bindingNames(Pipeline pipeline) {
        return NAMES.computeIfAbsent(pipeline.handle(), handle -> {
            Object[] names = new Object[pipeline.descriptorTypes().size()];
            for (Map.Entry<String, Integer> entry : pipeline.bindings().entrySet()) {
                int binding = entry.getValue();
                if (binding >= 0 && binding < names.length) {
                    names[binding] = entry.getKey();
                }
            }
            return names;
        });
    }

    /** Localisation textuelle du RenderPipeline (cachee : getLocation().toString() allouait a chaque draw). */
    static String location(Pipeline pipeline) {
        return LOCATIONS.computeIfAbsent(pipeline.handle(),
                handle -> String.valueOf(pipeline.source().getLocation()));
    }

    static Pipeline pipeline(VulkanContext context, long renderPass, int colorFormat,
            int depthFormat, RenderPipeline source) {
        long key = ((long) System.identityHashCode(source) << 32)
                ^ (renderPass * 31L + colorFormat * 7L + depthFormat);
        Pipeline cached = CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        long compileStart = System.nanoTime();
        List<String> samplerNames = source.getSamplers();
        Map<String, Integer> bindings = new HashMap<>();
        List<UniformType> uniformTypes = new ArrayList<>();
        List<Integer> descriptorTypes = new ArrayList<>();
        int index = 0;
        for (String sampler : samplerNames) {
            bindings.put(sampler, index++);
            descriptorTypes.add(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
        }
        for (RenderPipeline.UniformDescription uniform : source.getUniforms()) {
            bindings.put(uniform.name(), index++);
            uniformTypes.add(uniform.type());
            descriptorTypes.add(uniform.type() == UniformType.TEXEL_BUFFER
                    ? VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC);
        }
        String vertexSource = BlazeShaders.source(source.getVertexShader(), true);
        String fragmentSource = BlazeShaders.source(source.getFragmentShader(), false);
        for (String block : BlazeShaders.uniformBlocks(vertexSource + "\n" + fragmentSource)) {
            if (!bindings.containsKey(block)) {
                bindings.put(block, index++);
                uniformTypes.add(UniformType.UNIFORM_BUFFER);
                descriptorTypes.add(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC);
            }
        }
        for (String[] sampler : BlazeShaders.uniformSamplers(vertexSource + "\n" + fragmentSource)) {
            if (!bindings.containsKey(sampler[1])) {
                bindings.put(sampler[1], index++);
                boolean texel = sampler[0].endsWith("Buffer");
                uniformTypes.add(texel ? UniformType.TEXEL_BUFFER : UniformType.UNIFORM_BUFFER);
                descriptorTypes.add(texel ? VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER
                        : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
            }
        }
        long setLayout;
        long pipelineLayout;
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer layoutBindings =
                    VkDescriptorSetLayoutBinding.calloc(descriptorTypes.size(), stack);
            for (int slot = 0; slot < descriptorTypes.size(); slot++) {
                layoutBindings.get(slot).binding(slot).descriptorType(descriptorTypes.get(slot))
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            }
            VkDescriptorSetLayoutCreateInfo setInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pBindings(layoutBindings);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateDescriptorSetLayout(device, setInfo, null, out),
                    "vkCreateDescriptorSetLayout (blaze)");
            setLayout = out.get(0);
            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(setLayout));
            BlazeResources.check(vkCreatePipelineLayout(device, layoutInfo, null, out),
                    "vkCreatePipelineLayout (blaze)");
            pipelineLayout = out.get(0);
        }
        String label = source.getLocation().toString();
        boolean trace = traced++ < 8;
        if (trace) {
            LOG.info("Blaze3D Vulkan : pipeline " + label + " (samplers " + samplerNames.size()
                    + ", uniforms " + uniformTypes.size() + ")");
        }
        String defines = source.getShaderDefines() == null ? ""
                : source.getShaderDefines().asSourceDirectives();
        Blaze.trace("pipeline " + label + " defines : " + defines.replace("\n", " | "));
        byte[] vertex = BlazeShaders.compile(label + ":v", true, vertexSource, bindings,
                vertexLocations(source), defines);
        if (trace) {
            LOG.info("Blaze3D Vulkan : pipeline vertex SPIR-V ok (" + vertex.length + " octets)");
        }
        byte[] fragment = BlazeShaders.compile(label + ":f", false, fragmentSource, bindings,
                BlazeShaders.patchedOutputLocations(vertexSource, bindings, vertexLocations(source), defines),
                defines);
        if (trace) {
            LOG.info("Blaze3D Vulkan : pipeline fragment SPIR-V ok (" + fragment.length + " octets)");
        }
        if (System.getenv("XALVULKAN_BLAZE_DEBUGVERTGUITEXT3") != null && label.endsWith("/gui_text")) {
            vertex = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbgvt4:v", true,
                    "#version 450\nlayout(std140, set = 0, binding = 2) uniform DynamicTransforms { mat4 ModelViewMat; vec4 ColorModulator; vec3 ModelOffset; mat4 TextureMat; };\nlayout(std140, set = 0, binding = 3) uniform Projection { mat4 ProjMat; };\nlayout(location = 0) in vec3 Position;\nlayout(location = 1) in vec4 Color;\nlayout(location = 2) in vec2 UV0;\nlayout(location = 3) in ivec2 UV2;\nlayout(location = 0) out float sphericalVertexDistance;\nlayout(location = 1) out float cylindricalVertexDistance;\nlayout(location = 2) out vec4 vertexColor;\nlayout(location = 3) out vec2 texCoord0;\nvoid main() { gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0); sphericalVertexDistance = length(Position); cylindricalVertexDistance = max(length(Position.xz), abs(Position.y)); vertexColor = Color; texCoord0 = UV0; }\n");
            fragment = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbgvt4:f", false,
                    "#version 450\nlayout(location = 2) in vec4 vertexColor;\nlayout(location = 3) in vec2 texCoord0;\nlayout(location = 0) out vec4 color;\nvoid main() { color = vec4(1.0, 0.0, 1.0, 1.0); }\n");
        }
        if (System.getenv("XALVULKAN_BLAZE_DEBUGVERTGUITEXT2") != null && label.endsWith("/gui_text")) {
            vertex = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbgvt3:v", true,
                    "#version 450\nlayout(std140, set = 0, binding = 2) uniform DynamicTransforms { mat4 ModelViewMat; vec4 ColorModulator; vec3 ModelOffset; mat4 TextureMat; };\nlayout(std140, set = 0, binding = 3) uniform Projection { mat4 ProjMat; };\nlayout(location = 0) in vec3 Position;\nvoid main() { gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0); }\n");
            fragment = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbgvt3:f", false,
                    "#version 450\nlayout(location = 0) out vec4 color;\nvoid main() { color = vec4(0.0, 1.0, 1.0, 1.0); }\n");
        }
        if (System.getenv("XALVULKAN_BLAZE_DEBUGVERTGUITEXT") != null && label.endsWith("/gui_text")) {
            vertex = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbgvt2:v", true,
                    "#version 450\nvoid main() { vec2 p = vec2(gl_VertexIndex == 1 ? 3.0 : -1.0, gl_VertexIndex == 2 ? 3.0 : -1.0); gl_Position = vec4(p, 0.0, 1.0); }\n");
            fragment = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbgvt2:f", false,
                    "#version 450\nlayout(location = 0) out vec4 color;\nvoid main() { color = vec4(0.0, 1.0, 1.0, 1.0); }\n");
        }
        if (System.getenv("XALVULKAN_BLAZE_DEBUGTEXGUI") != null && label.endsWith("/gui_textured")) {
            fragment = org.xaltar.xalvulkan.nativevk.GlslToSpirv.compile("dbggx:f", false,
                    "#version 450\nlayout(set = 0, binding = 0) uniform sampler2D Sampler0;\nlayout(location = 0) in vec2 texCoord0;\nlayout(location = 0) out vec4 color;\nvoid main() { color = vec4(texture(Sampler0, texCoord0).rgb, 1.0); }\n");
        }
        long handle = build(context, renderPass, pipelineLayout, source, vertex, fragment);
        Blaze.trace("pipeline ok " + label);
        if (trace) {
            LOG.info("Blaze3D Vulkan : pipeline VkPipeline cree");
        }
        Pipeline pipeline = new Pipeline(source, handle, pipelineLayout, setLayout,
                Map.copyOf(bindings), samplerNames.size(), uniformTypes.size(),
                List.copyOf(uniformTypes), List.copyOf(descriptorTypes), colorFormat, depthFormat);
        CACHE.put(key, pipeline);
        LOG.info("Blaze3D Vulkan : pipeline " + label + " compile en "
                + (System.nanoTime() - compileStart) / 1_000_000 + " ms");
        return pipeline;
    }

    private static Map<String, Integer> vertexLocations(RenderPipeline source) {
        Map<String, Integer> locations = new HashMap<>();
        VertexFormat format = source.getVertexFormat();
        List<String> names = format.getElementAttributeNames();
        List<BlazeState.VertexInput> inputs = BlazeState.vertexInputs(format);
        for (BlazeState.VertexInput input : inputs) {
            int slot = input.location();
            if (slot >= 0 && slot < names.size()) {
                locations.put(names.get(slot), slot);
            }
        }
        return locations;
    }

    static void clear() {
        CACHE.clear();
        NAMES.clear();
        LOCATIONS.clear();
        traced = 0;
    }

    private static long build(VulkanContext context, long renderPass, long pipelineLayout,
            RenderPipeline source, byte[] vertexSpirv, byte[] fragmentSpirv) {
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            long vertexModule = module(device, stack, vertexSpirv, out);
            long fragmentModule = module(device, stack, fragmentSpirv, out);
            try {
                java.nio.ByteBuffer mainName = stack.UTF8("main");
                VkPipelineShaderStageCreateInfo.Buffer stages =
                        VkPipelineShaderStageCreateInfo.calloc(2, stack);
                stages.get(0).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertexModule).pName(mainName);
                stages.get(1).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragmentModule).pName(mainName);
                VertexFormat format = source.getVertexFormat();
                List<BlazeState.VertexInput> inputs = BlazeState.vertexInputs(format);
                VkVertexInputBindingDescription.Buffer binding =
                        VkVertexInputBindingDescription.calloc(1, stack);
                binding.get(0).binding(0).stride(format.getVertexSize()).inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
                VkVertexInputAttributeDescription.Buffer attrs =
                        VkVertexInputAttributeDescription.calloc(Math.max(1, inputs.size()), stack);
                for (int i = 0; i < inputs.size(); i++) {
                    BlazeState.VertexInput in = inputs.get(i);
                    attrs.get(i).location(in.location()).binding(0).format(in.vkFormat()).offset(in.offset());
                }
                var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
                        .pVertexBindingDescriptions(inputs.isEmpty() ? null : binding)
                        .pVertexAttributeDescriptions(inputs.isEmpty() ? null : attrs);
                var assembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                        .topology(BlazeState.primitiveTopology(source.getVertexFormatMode().name()));
                var viewport = VkPipelineViewportStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                        .viewportCount(1).scissorCount(1);
                var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                        .polygonMode(BlazeState.polygonMode(source.getPolygonMode().name(),
                                BlazeFeatures.wireframe))
                        .cullMode(NO_CULL || String.valueOf(source.getLocation()).contains("animate_sprite")
                                ? VK_CULL_MODE_NONE : BlazeState.cullMode(source.isCull()))
                        .frontFace(VK_FRONT_FACE_CLOCKWISE).lineWidth(1.0f);
                float biasScale = source.getDepthBiasScaleFactor();
                float biasConstant = source.getDepthBiasConstant();
                if (biasScale != 0.0f || biasConstant != 0.0f) {
                    raster.depthBiasEnable(true)
                            .depthBiasSlopeFactor(biasScale)
                            .depthBiasConstantFactor(biasConstant);
                }
                var multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                        .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
                boolean depthTest = !NO_DEPTH && source.wantsDepthTexture()
                        && source.getDepthTestFunction()
                        != com.mojang.blaze3d.platform.DepthTestFunction.NO_DEPTH_TEST;
                var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                        .depthTestEnable(depthTest)
                        .depthWriteEnable(depthTest && source.isWriteDepth())
                        .depthCompareOp(BlazeState.compareOp(source.getDepthTestFunction().name()));
                var blend = source.getBlendFunction().orElse(null);
                var attachment = VkPipelineColorBlendAttachmentState.calloc(1, stack);
                attachment.get(0).colorWriteMask(0xF);
                if (blend != null && System.getenv("XALVULKAN_BLAZE_NOBLEND") == null) {
                    attachment.get(0).blendEnable(true)
                            .srcColorBlendFactor(BlazeState.blendFactor(blend.sourceColor().name()))
                            .dstColorBlendFactor(BlazeState.blendFactor(blend.destColor().name()))
                            .colorBlendOp(VK_BLEND_OP_ADD)
                            .srcAlphaBlendFactor(BlazeState.blendFactor(blend.sourceAlpha().name()))
                            .dstAlphaBlendFactor(BlazeState.blendFactor(blend.destAlpha().name()))
                            .alphaBlendOp(VK_BLEND_OP_ADD);
                }
                var colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
                        .pAttachments(attachment);
                var dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                        .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
                if (System.getenv("XALVULKAN_BLAZE_DUMPSTATE") != null) {
                    Blaze.trace("etats " + source.getLocation() + " cull " + raster.cullMode() + " front " + raster.frontFace()
                            + " depthTest " + depth.depthTestEnable() + " depthWrite " + depth.depthWriteEnable()
                            + " compare " + depth.depthCompareOp() + " blend " + attachment.get(0).blendEnable()
                            + " bias " + raster.depthBiasEnable() + " " + raster.depthBiasSlopeFactor()
                            + "/" + raster.depthBiasConstantFactor()
                            + " srcC " + attachment.get(0).srcColorBlendFactor() + " dstC " + attachment.get(0).dstColorBlendFactor()
                            + " topo " + assembly.topology() + " stride " + binding.get(0).stride()
                            + " attrs " + inputs.size() + " cwMask " + attachment.get(0).colorWriteMask());
                    for (int i = 0; i < inputs.size(); i++) {
                        Blaze.trace("  attr " + attrs.get(i).location() + " fmt " + attrs.get(i).format()
                                + " off " + attrs.get(i).offset());
                    }
                }
                var info = VkGraphicsPipelineCreateInfo.calloc(1, stack);
                info.get(0).sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                        .pStages(stages).pVertexInputState(vertexInput).pInputAssemblyState(assembly)
                        .pViewportState(viewport).pRasterizationState(raster)
                        .pMultisampleState(multisample).pDepthStencilState(depth)
                        .pColorBlendState(colorBlend).pDynamicState(dynamic)
                        .layout(pipelineLayout).renderPass(renderPass).subpass(0);
                BlazeResources.check(vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, info, null, out),
                        "vkCreateGraphicsPipelines (blaze)");
                return out.get(0);
            } finally {
                vkDestroyShaderModule(device, vertexModule, null);
                vkDestroyShaderModule(device, fragmentModule, null);
            }
        }
    }

    static long module(VkDevice device, MemoryStack stack, byte[] spirv, LongBuffer out) {
        ByteBuffer code = stack.calloc(spirv.length).put(spirv);
        code.flip();
        VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO).pCode(code);
        BlazeResources.check(vkCreateShaderModule(device, info, null, out), "vkCreateShaderModule (blaze)");
        return out.get(0);
    }
}
