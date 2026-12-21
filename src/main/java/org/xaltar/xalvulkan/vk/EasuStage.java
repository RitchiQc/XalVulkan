package org.xaltar.xalvulkan.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Passe compute d'upscale « EASU-like » (étape V4.4) : un shader compute
 * (lanciers 16×16) échantillonne la cible réduite avec un filtre Lanczos2
 * anisotrope orienté par le gradient local (contours), et écrit une image de
 * sortie pleine résolution. C'est l'infrastructure compute nécessaire pour
 * brancher plus tard le vrai EASU/RCAS de FidelityFX.
 */
public final class EasuStage implements AutoCloseable {
    static final String COMPUTE_SHADER = """
            #version 450
            layout(local_size_x = 16, local_size_y = 16) in;
            layout(set = 0, binding = 0) uniform sampler2D sourceTex;
            layout(set = 0, binding = 1, rgba8) uniform writeonly image2D destImage;
            layout(push_constant) uniform Params {
                vec2 sourceSize;
                vec2 targetSize;
                float sharpness;
            } params;
            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }
            vec3 fetch(ivec2 p) {
                ivec2 size = ivec2(params.sourceSize);
                return texelFetch(sourceTex, clamp(p, ivec2(0), size - 1), 0).rgb;
            }
            float lanczos2(float x) {
                x = abs(x);
                if (x >= 2.0) {
                    return 0.0;
                }
                if (x < 1e-5) {
                    return 1.0;
                }
                float px = 3.14159265 * x;
                return (sin(px) / px) * (sin(px * 0.5) / (px * 0.5));
            }
            void main() {
                ivec2 outPos = ivec2(gl_GlobalInvocationID.xy);
                ivec2 outSize = ivec2(params.targetSize);
                if (outPos.x >= outSize.x || outPos.y >= outSize.y) {
                    return;
                }
                vec2 src = (vec2(outPos) + 0.5) * params.sourceSize / params.targetSize;
                ivec2 p = ivec2(floor(src - 0.5));
                vec2 f = src - 0.5 - vec2(p);
                vec3 c00 = fetch(p);
                vec3 c10 = fetch(p + ivec2(1, 0));
                vec3 c01 = fetch(p + ivec2(0, 1));
                float gx = luma(c10) - luma(c00);
                float gy = luma(c01) - luma(c00);
                vec2 gradient = vec2(gx, gy);
                float strength = length(gradient);
                vec2 tangent = strength > 0.001
                        ? vec2(-gradient.y, gradient.x) / strength
                        : vec2(1.0, 0.0);
                vec2 normal = vec2(-tangent.y, tangent.x);
                float anisotropy = clamp(strength * 4.0, 0.0, 1.0);
                float stretch = mix(1.0, 1.6, anisotropy);
                float squeeze = mix(1.0, 0.6, anisotropy);
                vec3 acc = vec3(0.0);
                float weight = 0.0;
                for (int y = -1; y <= 2; y++) {
                    for (int x = -1; x <= 2; x++) {
                        vec2 d = vec2(float(x), float(y)) - f;
                        vec2 aligned = vec2(dot(d, tangent) * stretch, dot(d, normal) * squeeze);
                        float w = lanczos2(length(aligned));
                        if (w > 0.0) {
                            acc += fetch(p + ivec2(x, y)) * w;
                            weight += w;
                        }
                    }
                }
                vec3 color = weight > 0.0 ? acc / weight : c00;
                imageStore(destImage, outPos, vec4(clamp(color, 0.0, 1.0), 1.0));
            }
            """;

    private final VulkanContext context;
    private final int sourceWidth;
    private final int sourceHeight;
    private final int targetWidth;
    private final int targetHeight;
    private final long image;
    private final long memory;
    private final long view;
    private final long computeLayout;
    private final long pipelineLayout;
    private final long pipeline;
    private final long descriptorSet;
    private final long outputDescriptorSet;
    private boolean closed;

    private EasuStage(
            VulkanContext context,
            int sourceWidth,
            int sourceHeight,
            int targetWidth,
            int targetHeight,
            long image,
            long memory,
            long view,
            long computeLayout,
            long pipelineLayout,
            long pipeline,
            long descriptorSet,
            long outputDescriptorSet) {
        this.context = context;
        this.sourceWidth = sourceWidth;
        this.sourceHeight = sourceHeight;
        this.targetWidth = targetWidth;
        this.targetHeight = targetHeight;
        this.image = image;
        this.memory = memory;
        this.view = view;
        this.computeLayout = computeLayout;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
        this.descriptorSet = descriptorSet;
        this.outputDescriptorSet = outputDescriptorSet;
    }

    /** Descripteur du compositeur pointant sur l'image EASU (pour la passe graphique finale). */
    public long outputDescriptorSet() {
        return outputDescriptorSet;
    }

    public static EasuStage create(
            VulkanContext context,
            long sampler,
            long sourceView,
            int sourceWidth,
            int sourceHeight,
            int targetWidth,
            int targetHeight,
            long descriptorPool,
            long outputSetLayout) {
        VkDevice device = context.device();
        long image = VK_NULL_HANDLE;
        long memory = VK_NULL_HANDLE;
        long view = VK_NULL_HANDLE;
        long computeLayout = VK_NULL_HANDLE;
        long pipelineLayout = VK_NULL_HANDLE;
        long pipeline = VK_NULL_HANDLE;
        long descriptorSet = VK_NULL_HANDLE;
        long outputDescriptorSet = VK_NULL_HANDLE;
        try (MemoryStack stack = stackPush()) {
            image = createImage(device, targetWidth, targetHeight, stack);
            memory = allocateImageMemory(context, image, stack);
            view = createImageView(device, image, stack);
            computeLayout = createComputeSetLayout(device, stack);
            descriptorSet = allocateDescriptorSet(device, descriptorPool, computeLayout, stack);
            writeComputeDescriptor(device, descriptorSet, sourceView, sampler, view, stack);
            pipelineLayout = createComputePipelineLayout(device, computeLayout, stack);
            pipeline = createComputePipeline(device, pipelineLayout, stack);
            outputDescriptorSet = allocateDescriptorSet(device, descriptorPool, outputSetLayout, stack);
            writeOutputDescriptor(device, outputDescriptorSet, view, sampler, stack);
            return new EasuStage(context, sourceWidth, sourceHeight, targetWidth, targetHeight,
                    image, memory, view, computeLayout, pipelineLayout, pipeline,
                    descriptorSet, outputDescriptorSet);
        } catch (Throwable error) {
            if (pipeline != VK_NULL_HANDLE) {
                vkDestroyPipeline(device, pipeline, null);
            }
            if (pipelineLayout != VK_NULL_HANDLE) {
                vkDestroyPipelineLayout(device, pipelineLayout, null);
            }
            if (computeLayout != VK_NULL_HANDLE) {
                vkDestroyDescriptorSetLayout(device, computeLayout, null);
            }
            if (view != VK_NULL_HANDLE) {
                vkDestroyImageView(device, view, null);
            }
            if (image != VK_NULL_HANDLE) {
                vkDestroyImage(device, image, null);
            }
            if (memory != VK_NULL_HANDLE) {
                vkFreeMemory(device, memory, null);
            }
            throw error;
        }
    }

    /**
     * Enregistre la passe compute dans le command buffer : barrière d'accès,
     * transition de l'image vers GENERAL, dispatch des groupes 16×16, puis
     * transition vers SHADER_READ_ONLY pour la passe graphique finale.
     */
    public void record(MemoryStack stack, VkCommandBuffer commandBuffer, float sharpness) {
        VkMemoryBarrier.Buffer memoryBarrier = VkMemoryBarrier.calloc(1, stack);
        memoryBarrier.get(0)
                .sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, memoryBarrier, null, null);

        VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0)
                .levelCount(1)
                .baseArrayLayer(0)
                .layerCount(1);
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
        barrier.get(0)
                .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .srcAccessMask(0)
                .dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(range);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, null, barrier);

        vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0,
                stack.longs(descriptorSet), null);
        vkCmdPushConstants(commandBuffer, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                stack.floats((float) sourceWidth, (float) sourceHeight,
                        (float) targetWidth, (float) targetHeight, sharpness));
        vkCmdDispatch(commandBuffer, (targetWidth + 15) / 16, (targetHeight + 15) / 16, 1);

        barrier.get(0)
                .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
                .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                0, null, null, barrier);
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
        vkDestroyDescriptorSetLayout(device, computeLayout, null);
        vkDestroyImageView(device, view, null);
        vkDestroyImage(device, image, null);
        vkFreeMemory(device, memory, null);
    }

    private static long createImage(VkDevice device, int width, int height, MemoryStack stack) {
        VkImageCreateInfo info = VkImageCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .extent(extent -> extent.width(width).height(height).depth(1))
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateImage(device, info, null, out), "vkCreateImage (EASU)");
        return out.get(0);
    }

    private static long allocateImageMemory(VulkanContext context, long image, MemoryStack stack) {
        VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
        vkGetImageMemoryRequirements(context.device(), image, requirements);
        int typeIndex = memoryTypeIndex(context.physical(), requirements.memoryTypeBits(),
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, stack);
        VkMemoryAllocateInfo info = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(requirements.size())
                .memoryTypeIndex(typeIndex);
        LongBuffer out = stack.mallocLong(1);
        check(vkAllocateMemory(context.device(), info, null, out), "vkAllocateMemory (EASU)");
        check(vkBindImageMemory(context.device(), image, out.get(0), 0), "vkBindImageMemory (EASU)");
        return out.get(0);
    }

    private static int memoryTypeIndex(
            VkPhysicalDevice physical, int typeBits, int requiredFlags, MemoryStack stack) {
        VkPhysicalDeviceMemoryProperties properties = VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(physical, properties);
        for (int index = 0; index < properties.memoryTypeCount(); index++) {
            if ((typeBits & (1 << index)) != 0
                    && (properties.memoryTypes(index).propertyFlags() & requiredFlags) == requiredFlags) {
                return index;
            }
        }
        throw new IllegalStateException("aucun type de mémoire Vulkan (EASU)");
    }

    private static long createImageView(VkDevice device, long image, MemoryStack stack) {
        VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .subresourceRange(range -> range
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0)
                        .levelCount(1)
                        .baseArrayLayer(0)
                        .layerCount(1));
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateImageView(device, info, null, out), "vkCreateImageView (EASU)");
        return out.get(0);
    }

    private static long createComputeSetLayout(VkDevice device, MemoryStack stack) {
        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
        bindings.get(0)
                .binding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
        bindings.get(1)
                .binding(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
        VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(bindings);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateDescriptorSetLayout(device, info, null, out), "vkCreateDescriptorSetLayout (EASU)");
        return out.get(0);
    }

    private static long allocateDescriptorSet(VkDevice device, long pool, long layout, MemoryStack stack) {
        VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(pool)
                .pSetLayouts(stack.longs(layout));
        LongBuffer out = stack.mallocLong(1);
        check(vkAllocateDescriptorSets(device, info, out), "vkAllocateDescriptorSets (EASU)");
        return out.get(0);
    }

    private static void writeComputeDescriptor(
            VkDevice device, long set, long sourceView, long sampler, long destView, MemoryStack stack) {
        VkDescriptorImageInfo.Buffer sourceInfo = VkDescriptorImageInfo.calloc(1, stack);
        sourceInfo.get(0)
                .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                .imageView(sourceView)
                .sampler(sampler);
        VkDescriptorImageInfo.Buffer destInfo = VkDescriptorImageInfo.calloc(1, stack);
        destInfo.get(0)
                .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .imageView(destView)
                .sampler(VK_NULL_HANDLE);
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
        writes.get(0)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(set)
                .dstBinding(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .pImageInfo(sourceInfo);
        writes.get(1)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(set)
                .dstBinding(1)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(destInfo);
        vkUpdateDescriptorSets(device, writes, null);
    }

    private static void writeOutputDescriptor(
            VkDevice device, long set, long imageView, long sampler, MemoryStack stack) {
        VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, stack);
        imageInfo.get(0)
                .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                .imageView(imageView)
                .sampler(sampler);
        VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
        write.get(0)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(set)
                .dstBinding(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .pImageInfo(imageInfo);
        vkUpdateDescriptorSets(device, write, null);
    }

    private static long createComputePipelineLayout(VkDevice device, long setLayout, MemoryStack stack) {
        VkPushConstantRange.Buffer pushConstant = VkPushConstantRange.calloc(1, stack);
        pushConstant.get(0)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                .offset(0)
                .size(20);
        VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pSetLayouts(stack.longs(setLayout))
                .pPushConstantRanges(pushConstant);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreatePipelineLayout(device, info, null, out), "vkCreatePipelineLayout (EASU)");
        return out.get(0);
    }

    private static long createComputePipeline(VkDevice device, long layout, MemoryStack stack) {
        byte[] spirv = ShaderCompiler.compile(
                "xalvulkan-easu.comp", Shaderc.shaderc_glsl_compute_shader, COMPUTE_SHADER);
        long module = TriangleRenderer.createShaderModule(device, spirv, stack);
        try {
            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
            info.get(0)
                    .sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                    .layout(layout)
                    .basePipelineHandle(VK_NULL_HANDLE)
                    .basePipelineIndex(-1);
            info.get(0).stage()
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module)
                    .pName(stack.UTF8("main"));
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, out),
                    "vkCreateComputePipelines");
            return out.get(0);
        } finally {
            vkDestroyShaderModule(device, module, null);
        }
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " a échoué (VkResult " + result + ")");
        }
    }
}
