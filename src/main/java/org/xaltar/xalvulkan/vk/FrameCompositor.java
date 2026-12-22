package org.xaltar.xalvulkan.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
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
 * Compositeur OpenGL → Vulkan (étape V3.2) : la frame rendue par Minecraft en
 * OpenGL est lue avec {@code glReadPixels}, téléversée dans une texture Vulkan
 * puis affichée par un quad plein écran dans la swapchain. C'est la brique de
 * base d'une couche de composition (upscaling, filtres…) qui viendra ensuite.
 */
public final class FrameCompositor implements AutoCloseable {
    static final String VERTEX_SHADER = """
            #version 450
            layout(location = 0) out vec2 outUv;
            void main() {
                vec2 positions[3] = vec2[](
                    vec2(-1.0, -1.0),
                    vec2(3.0, -1.0),
                    vec2(-1.0, 3.0));
                vec2 uvs[3] = vec2[](
                    vec2(0.0, 1.0),
                    vec2(2.0, 1.0),
                    vec2(0.0, -1.0));
                gl_Position = vec4(positions[gl_VertexIndex], 0.0, 1.0);
                outUv = uvs[gl_VertexIndex];
            }
            """;

    /**
     * Variante sans inversion verticale, pour la passe d'affichage quand la
     * source est déjà une cible Vulkan à l'endroit (upscaling V4 : la passe de
     * réduction lit l'image OpenGL avec {@link #VERTEX_SHADER}, la passe
     * d'agrandissement lit la cible réduite avec ce shader).
     */
    static final String VERTEX_SHADER_DIRECT = """
            #version 450
            layout(location = 0) out vec2 outUv;
            void main() {
                vec2 positions[3] = vec2[](
                    vec2(-1.0, -1.0),
                    vec2(3.0, -1.0),
                    vec2(-1.0, 3.0));
                vec2 uvs[3] = vec2[](
                    vec2(0.0, 0.0),
                    vec2(2.0, 0.0),
                    vec2(0.0, 2.0));
                gl_Position = vec4(positions[gl_VertexIndex], 0.0, 1.0);
                outUv = uvs[gl_VertexIndex];
            }
            """;

    static final String FRAGMENT_SHADER = """
            #version 450
            layout(location = 0) in vec2 inUv;
            layout(location = 0) out vec4 outColor;
            layout(set = 0, binding = 0) uniform sampler2D frameTexture;
            void main() {
                outColor = texture(frameTexture, inUv);
            }
            """;

    /**
     * Upscaler spatial (V4.1) : échantillonnage bilinéaire + netteté adaptative
     * de type RCAS (contraste local, résultat borné entre le min et le max des
     * 5 taps pour éviter les halos). Les tailles source et cible arrivent par
     * push constant.
     */
    static final String UPSCALE_FRAGMENT_SHADER = """
            #version 450
            layout(location = 0) in vec2 inUv;
            layout(location = 0) out vec4 outColor;
            layout(set = 0, binding = 0) uniform sampler2D frameTexture;
            layout(push_constant) uniform Params {
                vec2 sourceSize;
                vec2 targetSize;
                float sharpness;
            } params;
            vec4 cubicWeights(float t) {
                float t2 = t * t;
                float t3 = t2 * t;
                return vec4(
                    -0.5 * t3 + t2 - 0.5 * t,
                    1.5 * t3 - 2.5 * t2 + 1.0,
                    -1.5 * t3 + 2.0 * t2 + 0.5 * t,
                    0.5 * t3 - 0.5 * t2);
            }
            vec3 bicubicSample(vec2 uv) {
                vec2 texel = 1.0 / params.sourceSize;
                vec2 pos = uv * params.sourceSize - 0.5;
                vec2 base = floor(pos);
                vec2 f = pos - base;
                vec4 wx = cubicWeights(f.x);
                vec4 wy = cubicWeights(f.y);
                vec3 sum = vec3(0.0);
                for (int y = 0; y < 4; y++) {
                    for (int x = 0; x < 4; x++) {
                        vec2 tap = (base + vec2(float(x - 1), float(y - 1)) + 0.5) * texel;
                        sum += texture(frameTexture, tap).rgb * wx[x] * wy[y];
                    }
                }
                return sum;
            }
            void main() {
                vec2 texel = 1.0 / params.sourceSize;
                vec3 center = bicubicSample(inUv);
                vec3 up = texture(frameTexture, inUv + vec2(0.0, -texel.y)).rgb;
                vec3 down = texture(frameTexture, inUv + vec2(0.0, texel.y)).rgb;
                vec3 left = texture(frameTexture, inUv + vec2(-texel.x, 0.0)).rgb;
                vec3 right = texture(frameTexture, inUv + vec2(texel.x, 0.0)).rgb;
                vec3 low = min(center, min(min(up, down), min(left, right)));
                vec3 high = max(center, max(max(up, down), max(left, right)));
                vec3 blur = (up + down + left + right) * 0.25;
                float contrast = length(center - blur);
                float amount = clamp(contrast * 4.0, 0.0, 1.0) * params.sharpness;
                vec3 sharp = clamp(center + (center - blur) * amount, low, high);
                outColor = vec4(clamp(sharp, 0.0, 1.0), 1.0);
            }
            """;

    /**
     * Netteté adaptative seule (type RCAS), appliquée après la passe compute
     * EASU : la source est déjà en pleine résolution (1:1), seuls 5 taps suffisent.
     */
    static final String RCAS_FRAGMENT_SHADER = """
            #version 450
            layout(location = 0) in vec2 inUv;
            layout(location = 0) out vec4 outColor;
            layout(set = 0, binding = 0) uniform sampler2D frameTexture;
            layout(push_constant) uniform Params {
                vec2 sourceSize;
                vec2 targetSize;
                float sharpness;
            } params;
            void main() {
                vec2 texel = 1.0 / params.sourceSize;
                vec3 center = texture(frameTexture, inUv).rgb;
                vec3 up = texture(frameTexture, inUv + vec2(0.0, -texel.y)).rgb;
                vec3 down = texture(frameTexture, inUv + vec2(0.0, texel.y)).rgb;
                vec3 left = texture(frameTexture, inUv + vec2(-texel.x, 0.0)).rgb;
                vec3 right = texture(frameTexture, inUv + vec2(texel.x, 0.0)).rgb;
                vec3 low = min(center, min(min(up, down), min(left, right)));
                vec3 high = max(center, max(max(up, down), max(left, right)));
                vec3 blur = (up + down + left + right) * 0.25;
                float contrast = length(center - blur);
                float amount = clamp(contrast * 4.0, 0.0, 1.0) * params.sharpness;
                vec3 sharp = clamp(center + (center - blur) * amount, low, high);
                outColor = vec4(clamp(sharp, 0.0, 1.0), 1.0);
            }
            """;

    private static final long NO_TIMEOUT = ~0L;
    /** Attente bornee de l'image de swapchain : un pilote qui n'accorde plus l'image ne fige pas le jeu. */
    private static final long ACQUIRE_TIMEOUT_NS = 2_000_000_000L;
    private static final int BYTES_PER_PIXEL = 4;

    private final VulkanContext context;
    private final Swapchain swapchain;
    private final int width;
    private final int height;
    private final long renderPass;
    private final long[] swapchainViews;
    private final long[] framebuffers;
    private final long image;
    private final long imageMemory;
    private final long imageView;
    private final long sampler;
    private final long stagingBuffer;
    private final long stagingMemory;
    private final ByteBuffer stagingView;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private final long pipelineLayout;
    private final long pipeline;
    private final float sharpen;
    private final Scaled scaled;
    private final Readback readback;
    private final Sync sync;
    private boolean closed;

    private FrameCompositor(
            VulkanContext context,
            Swapchain swapchain,
            long renderPass,
            long[] swapchainViews,
            long[] framebuffers,
            long image,
            long imageMemory,
            long imageView,
            long sampler,
            long stagingBuffer,
            long stagingMemory,
            ByteBuffer stagingView,
            long descriptorSetLayout,
            long descriptorPool,
            long descriptorSet,
            long pipelineLayout,
            long pipeline,
            float sharpen,
            Scaled scaled) {
        this.context = context;
        this.swapchain = swapchain;
        this.width = swapchain.width();
        this.height = swapchain.height();
        this.renderPass = renderPass;
        this.swapchainViews = swapchainViews;
        this.framebuffers = framebuffers;
        this.image = image;
        this.imageMemory = imageMemory;
        this.imageView = imageView;
        this.sampler = sampler;
        this.stagingBuffer = stagingBuffer;
        this.stagingMemory = stagingMemory;
        this.stagingView = stagingView;
        this.descriptorSetLayout = descriptorSetLayout;
        this.descriptorPool = descriptorPool;
        this.descriptorSet = descriptorSet;
        this.pipelineLayout = pipelineLayout;
        this.pipeline = pipeline;
        this.sharpen = sharpen;
        this.scaled = scaled;
        this.readback = Readback.create(this.width, this.height);
        this.sync = createSync(context.device(), swapchain.images().length);
    }

    private record Staging(long buffer, long memory, ByteBuffer view) {
    }

    /**
     * Synchronisation propre au compositeur : une fence pour la composition GPU en
     * cours et un sémaphore « rendu fini » par image de swapchain. La présentation
     * est asynchrone : on n'attend jamais le vertical blanking.
     */
    private record Sync(long fence, long acquire, long[] present) {
    }

    private static Sync createSync(VkDevice device, int images) {
        try (MemoryStack stack = stackPush()) {
            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                    .flags(VK_FENCE_CREATE_SIGNALED_BIT);
            LongBuffer fence = stack.mallocLong(1);
            check(vkCreateFence(device, fenceInfo, null, fence), "vkCreateFence");
            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            LongBuffer semaphore = stack.mallocLong(1);
            check(vkCreateSemaphore(device, semaphoreInfo, null, semaphore), "vkCreateSemaphore");
            long acquire = semaphore.get(0);
            long[] present = new long[Math.max(1, images)];
            for (int index = 0; index < present.length; index++) {
                check(vkCreateSemaphore(device, semaphoreInfo, null, semaphore), "vkCreateSemaphore");
                present[index] = semaphore.get(0);
            }
            return new Sync(fence.get(0), acquire, present);
        }
    }

    /** Cible de rendu interne réduite et pipeline de downscale (upscaling V4). */
    private record Scaled(
            float factor,
            int width,
            int height,
            long image,
            long memory,
            long view,
            long framebuffer,
            long renderPass,
            long pipeline,
            long descriptorSet,
            EasuStage easu) {
    }

    public static FrameCompositor create(VulkanContext context, Swapchain swapchain) {
        return create(context, swapchain, 1.0f, 0.5f);
    }

    public static FrameCompositor create(VulkanContext context, Swapchain swapchain, float scale) {
        return create(context, swapchain, scale, 0.5f);
    }

    public static FrameCompositor create(VulkanContext context, Swapchain swapchain, float scale, float sharpen) {
        VkDevice device = context.device();
        int width = swapchain.width();
        int height = swapchain.height();
        long renderPass = VK_NULL_HANDLE;
        long[] swapchainViews = new long[swapchain.images().length];
        long[] framebuffers = new long[swapchain.images().length];
        long image = VK_NULL_HANDLE;
        long imageMemory = VK_NULL_HANDLE;
        long imageView = VK_NULL_HANDLE;
        long sampler = VK_NULL_HANDLE;
        Staging staging = null;
        long descriptorSetLayout = VK_NULL_HANDLE;
        long descriptorPool = VK_NULL_HANDLE;
        long descriptorSet = VK_NULL_HANDLE;
        long pipelineLayout = VK_NULL_HANDLE;
        long pipeline = VK_NULL_HANDLE;
        Scaled scaled = null;
        try (MemoryStack stack = stackPush()) {
            renderPass = createRenderPass(device, swapchain.format(), stack);
            for (int index = 0; index < framebuffers.length; index++) {
                swapchainViews[index] = createImageView(device, swapchain.images()[index], swapchain.format(), stack);
                framebuffers[index] = createFramebuffer(device, renderPass, swapchainViews[index], width, height, stack);
            }
            image = createImage(device, width, height, stack);
            imageMemory = allocateImageMemory(context, image, stack);
            imageView = createImageView(device, image, VK_FORMAT_R8G8B8A8_UNORM, stack);
            sampler = createSampler(device, stack);
            staging = createStaging(context, width * height * BYTES_PER_PIXEL, stack);
            descriptorSetLayout = createDescriptorSetLayout(device, stack);
            descriptorPool = createDescriptorPool(device, stack);
            descriptorSet = allocateDescriptorSet(device, descriptorPool, descriptorSetLayout, stack);
            writeDescriptorSet(device, descriptorSet, imageView, sampler, stack);
            pipelineLayout = createPipelineLayout(device, descriptorSetLayout, stack);
            // Avec upscale, la passe d'affichage lit une cible déjà à l'endroit : UV directs + RCAS.
            boolean upscale = scale < 0.99f;
            pipeline = createPipeline(device, renderPass, pipelineLayout,
                    upscale ? VERTEX_SHADER_DIRECT : VERTEX_SHADER,
                    upscale ? RCAS_FRAGMENT_SHADER : FRAGMENT_SHADER,
                    stack);
            if (scale < 0.99f) {
                scaled = createScaled(device, context, descriptorPool, descriptorSetLayout, pipelineLayout,
                        sampler, width, height, scale, stack);
            }
            return new FrameCompositor(context, swapchain, renderPass, swapchainViews, framebuffers,
                    image, imageMemory, imageView, sampler,
                    staging.buffer(), staging.memory(), staging.view(),
                    descriptorSetLayout, descriptorPool, descriptorSet, pipelineLayout, pipeline, sharpen, scaled);
        } catch (Throwable error) {
            if (scaled != null) {
                destroyScaled(device, scaled);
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
            if (descriptorSetLayout != VK_NULL_HANDLE) {
                vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null);
            }
            if (staging != null) {
                vkDestroyBuffer(device, staging.buffer(), null);
                vkFreeMemory(device, staging.memory(), null);
            }
            if (sampler != VK_NULL_HANDLE) {
                vkDestroySampler(device, sampler, null);
            }
            if (imageView != VK_NULL_HANDLE) {
                vkDestroyImageView(device, imageView, null);
            }
            if (image != VK_NULL_HANDLE) {
                vkDestroyImage(device, image, null);
            }
            if (imageMemory != VK_NULL_HANDLE) {
                vkFreeMemory(device, imageMemory, null);
            }
            for (long framebuffer : framebuffers) {
                if (framebuffer != VK_NULL_HANDLE) {
                    vkDestroyFramebuffer(device, framebuffer, null);
                }
            }
            for (long view : swapchainViews) {
                if (view != VK_NULL_HANDLE) {
                    vkDestroyImageView(device, view, null);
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
                .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateImage(device, info, null, out), "vkCreateImage");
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
        check(vkAllocateMemory(context.device(), info, null, out), "vkAllocateMemory");
        check(vkBindImageMemory(context.device(), image, out.get(0), 0), "vkBindImageMemory");
        return out.get(0);
    }

    private static long createSampler(VkDevice device, MemoryStack stack) {
        VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                .magFilter(VK_FILTER_LINEAR)
                .minFilter(VK_FILTER_LINEAR)
                .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateSampler(device, info, null, out), "vkCreateSampler");
        return out.get(0);
    }

    private static Staging createStaging(VulkanContext context, int bytes, MemoryStack stack) {
        VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(bytes)
                .usage(VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        LongBuffer buffer = stack.mallocLong(1);
        check(vkCreateBuffer(context.device(), bufferInfo, null, buffer), "vkCreateBuffer");
        VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
        vkGetBufferMemoryRequirements(context.device(), buffer.get(0), requirements);
        int typeIndex = memoryTypeIndex(context.physical(), requirements.memoryTypeBits(),
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, stack);
        VkMemoryAllocateInfo allocate = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(requirements.size())
                .memoryTypeIndex(typeIndex);
        LongBuffer memory = stack.mallocLong(1);
        check(vkAllocateMemory(context.device(), allocate, null, memory), "vkAllocateMemory");
        check(vkBindBufferMemory(context.device(), buffer.get(0), memory.get(0), 0), "vkBindBufferMemory");
        PointerBuffer pointer = stack.mallocPointer(1);
        check(vkMapMemory(context.device(), memory.get(0), 0, bytes, 0, pointer), "vkMapMemory");
        ByteBuffer view = MemoryUtil.memByteBuffer(pointer.get(0), bytes);
        return new Staging(buffer.get(0), memory.get(0), view);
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
        throw new IllegalStateException("aucun type de mémoire Vulkan pour les drapeaux " + requiredFlags);
    }

    private static long createDescriptorSetLayout(VkDevice device, MemoryStack stack) {
        VkDescriptorSetLayoutBinding.Buffer binding = VkDescriptorSetLayoutBinding.calloc(1, stack);
        binding.get(0)
                .binding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
        VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(binding);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateDescriptorSetLayout(device, info, null, out), "vkCreateDescriptorSetLayout");
        return out.get(0);
    }

    private static long createDescriptorPool(VkDevice device, MemoryStack stack) {
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
        sizes.get(0)
                .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(4);
        sizes.get(1)
                .type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1);
        VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .maxSets(4)
                .pPoolSizes(sizes);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateDescriptorPool(device, info, null, out), "vkCreateDescriptorPool");
        return out.get(0);
    }

    private static long allocateDescriptorSet(VkDevice device, long pool, long layout, MemoryStack stack) {
        VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(pool)
                .pSetLayouts(stack.longs(layout));
        LongBuffer out = stack.mallocLong(1);
        check(vkAllocateDescriptorSets(device, info, out), "vkAllocateDescriptorSets");
        return out.get(0);
    }

    private static void writeDescriptorSet(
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

    private static long createPipelineLayout(VkDevice device, long descriptorSetLayout, MemoryStack stack) {
        VkPushConstantRange.Buffer pushConstant = VkPushConstantRange.calloc(1, stack);
        pushConstant.get(0)
                .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT)
                .offset(0)
                .size(20);
        VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pSetLayouts(stack.longs(descriptorSetLayout))
                .pPushConstantRanges(pushConstant);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreatePipelineLayout(device, info, null, out), "vkCreatePipelineLayout");
        return out.get(0);
    }

    private static long createPipeline(
            VkDevice device, long renderPass, long layout,
            String vertexSource, String fragmentSource, MemoryStack stack) {
        byte[] vertexSpirv = ShaderCompiler.compile(
                "xalvulkan-compose.vert", Shaderc.shaderc_glsl_vertex_shader, vertexSource);
        byte[] fragmentSpirv = ShaderCompiler.compile(
                "xalvulkan-compose.frag", Shaderc.shaderc_glsl_fragment_shader, fragmentSource);
        long vertexModule = TriangleRenderer.createShaderModule(device, vertexSpirv, stack);
        long fragmentModule = TriangleRenderer.createShaderModule(device, fragmentSpirv, stack);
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

    /**
     * État OpenGL de lecture (pack) sauvegardé puis restauré autour du readback :
     * d'autres mods (Sodium, Nvidium…) partagent ce contexte.
     */
    private record PackState(
            int packBuffer,
            int readBuffer,
            int framebuffer,
            int rowLength,
            int skipRows,
            int skipPixels,
            int alignment,
            boolean swapBytes) {
        static PackState capture() {
            return new PackState(
                    GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING),
                    GL11.glGetInteger(GL11.GL_READ_BUFFER),
                    GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING),
                    GL11.glGetInteger(GL11.GL_PACK_ROW_LENGTH),
                    GL11.glGetInteger(GL11.GL_PACK_SKIP_ROWS),
                    GL11.glGetInteger(GL11.GL_PACK_SKIP_PIXELS),
                    GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT),
                    GL11.glGetBoolean(GL11.GL_PACK_SWAP_BYTES));
        }

        /** Pack propre : lignes compactes RGBA et lecture du bon tampon (FBO ou back buffer). */
        void applyClean() {
            GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SWAP_BYTES, 0);
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
            GL11.glReadBuffer(framebuffer == 0 ? GL11.GL_BACK : GL30.GL_COLOR_ATTACHMENT0);
        }

        void restore() {
            GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, rowLength);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, skipRows);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, skipPixels);
            GL11.glPixelStorei(GL11.GL_PACK_SWAP_BYTES, swapBytes ? 1 : 0);
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, alignment);
            GL11.glReadBuffer(readBuffer);
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, packBuffer);
        }
    }

    /**
     * Lecture synchrone de la frame OpenGL dans le buffer de staging : chemin par
     * défaut, avec état GL propre et restauré (un autre mod ou une autre passe peut
     * avoir laissé GL_PACK_ROW_LENGTH ou un PBO lié).
     */
    private void readSync() {
        PackState state = PackState.capture();
        try {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            state.applyClean();
            GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, stagingView);
        } finally {
            state.restore();
        }
    }

    /** Lecture PBO optionnelle (désactivée par défaut, voir {@link Readback}). */
    static boolean pboEnabled() {
        return Readback.enabled();
    }    /**
     * Double tampon de PBO, uniquement sur demande explicite
     * ({@code -Dxalvulkan.pbo=true} ou {@code XALVULKAN_PBO=true}). Désactivé par
     * défaut : sur certains pilotes (AMD), le mappage du PBO renvoie une image
     * incomplète (bandes de bruit) et la composition se fige. Même activé, la copie
     * est protégée par une barrière GL et un mappage non signalé retombe sur la
     * lecture synchrone au lieu de bloquer le thread de rendu.
     */
    private static final class Readback implements AutoCloseable {
        private static final int COUNT = 2;
        private final int[] buffers = new int[COUNT];
        private int frame;
        private long size;
        private boolean created;
        private boolean available;
        private long pendingSync;

        static boolean enabled() {
            String value = System.getProperty("xalvulkan.pbo");
            if (value == null) {
                value = System.getenv("XALVULKAN_PBO");
            }
            return value != null && Boolean.parseBoolean(value.trim());
        }

        static Readback create(int width, int height) {
            Readback readback = new Readback();
            readback.size = (long) width * height * BYTES_PER_PIXEL;
            if (!enabled() || readback.size <= 0) {
                return readback;
            }
            try {
                org.lwjgl.opengl.GLCapabilities capabilities = GL.getCapabilities();
                boolean pixelBuffer = capabilities.OpenGL21 || capabilities.GL_ARB_pixel_buffer_object;
                boolean mapRange = capabilities.OpenGL30 || capabilities.GL_ARB_map_buffer_range;
                boolean sync = capabilities.OpenGL32 || capabilities.GL_ARB_sync;
                if (!pixelBuffer || !mapRange || !sync) {
                    return readback;
                }
                GL15.glGenBuffers(readback.buffers);
                readback.created = true;
                for (int buffer : readback.buffers) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, buffer);
                    GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, readback.size, GL15.GL_STREAM_READ);
                }
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                readback.available = true;
            } catch (RuntimeException unavailable) {
                readback.close();
            }
            return readback;
        }

        /** Renvoie vrai quand la frame précédente a été copiée dans {@code destination}. */
        boolean read(ByteBuffer destination, int width, int height) {
            if (!available) {
                return false;
            }
            try {
                PackState state = PackState.capture();
                try {
                    state.applyClean();
                    boolean copied = false;
                    if (frame > 0 && signaled(pendingSync)) {
                        copied = copyMapped(destination, buffers[(frame - 1) % COUNT]);
                    }
                    int current = buffers[frame % COUNT];
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, current);
                    GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                    if (pendingSync != 0L) {
                        GL32.glDeleteSync(pendingSync);
                    }
                    pendingSync = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                    frame++;
                    return copied;
                } finally {
                    state.restore();
                }
            } catch (RuntimeException failed) {
                available = false;
                return false;
            }
        }

        /** Vrai si la copie GPU est terminée (barrière absente ou déjà signalée, sans attente). */
        private static boolean signaled(long sync) {
            if (sync == 0L) {
                return true;
            }
            int status = GL32.glClientWaitSync(sync, 0, 0L);
            return status == GL32.GL_ALREADY_SIGNALED || status == GL32.GL_CONDITION_SATISFIED;
        }

        /** Mappe le PBO rempli et copie son contenu ; refuse tout mappage partiel. */
        private boolean copyMapped(ByteBuffer destination, int buffer) {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, buffer);
            try {
                ByteBuffer mapped = GL30.glMapBufferRange(
                        GL21.GL_PIXEL_PACK_BUFFER, 0L, size, GL30.GL_MAP_READ_BIT);
                if (mapped == null || mapped.remaining() < destination.capacity()) {
                    return false;
                }
                ByteBuffer source = mapped.duplicate();
                source.limit(Math.min(source.remaining(), destination.capacity()));
                destination.clear();
                destination.put(source);
                destination.flip();
                return destination.limit() > 0;
            } finally {
                GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            }
        }

        @Override
        public void close() {
            available = false;
            if (pendingSync != 0L) {
                GL32.glDeleteSync(pendingSync);
                pendingSync = 0L;
            }
            if (created) {
                created = false;
                GL15.glDeleteBuffers(buffers);
            }
        }
    }
    /**
     * Lit la frame OpenGL courante, la téléverse dans la texture Vulkan puis
     * l'affiche en plein écran dans la swapchain.
     */
    public String captureAndPresent() {
        VkDevice device = context.device();
        // La composition GPU de la frame précédente doit être terminée avant de réécrire
        // le staging buffer et la texture intermédiaire ; on n'attend JAMAIS la
        // présentation (c'est elle qui plafonnait au taux de rafraîchissement).
        check(vkWaitForFences(device, sync.fence(), true, NO_TIMEOUT), "vkWaitForFences");
        if (!readback.read(stagingView, width, height)) {
            readSync();
        }
        VkCommandBuffer commandBuffer = context.commandBuffer();
        try (MemoryStack stack = stackPush()) {
            IntBuffer imageIndex = stack.mallocInt(1);
            int acquire = vkAcquireNextImageKHR(device, swapchain.handle(), ACQUIRE_TIMEOUT_NS,
                    sync.acquire(), VK_NULL_HANDLE, imageIndex);
            if (acquire == VK_TIMEOUT || acquire == VK_NOT_READY) {
                // Aucune image libre : frame sautée sans bloquer le jeu (la fence reste
                // signalée, l'écran garde la dernière image présentée).
                return "frame sautée (aucune image de swapchain disponible)";
            }
            if (acquire != VK_SUCCESS && acquire != VK_SUBOPTIMAL_KHR) {
                throw new IllegalStateException("vkAcquireNextImageKHR a échoué (VkResult " + acquire + ")");
            }
            int index = imageIndex.get(0);
            check(vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer");
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer");
            uploadFrame(stack, commandBuffer);
            if (scaled != null) {
                downscaleFrame(stack, commandBuffer);
                scaled.easu().record(stack, commandBuffer, sharpen);
                drawFrame(stack, commandBuffer, index, scaled.easu().outputDescriptorSet(), true);
            } else {
                drawFrame(stack, commandBuffer, index, descriptorSet, false);
            }
            check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
            presentFrame(stack, commandBuffer, index);
            return "frame " + width + "x" + height + " composée";
        }
    }
    /** Barrières + copie du staging buffer (pixels GL) vers la texture Vulkan. */
    private void uploadFrame(MemoryStack stack, VkCommandBuffer commandBuffer) {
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
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(range);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, barrier);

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
        vkCmdCopyBufferToImage(commandBuffer, stagingBuffer, image,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);

        barrier.get(0)
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                0, null, null, barrier);
    }

    /** Quad plein écran échantillonnant la texture indiquée par {@code set}. */
    private void drawFrame(
            MemoryStack stack, VkCommandBuffer commandBuffer, int index, long set, boolean upscale) {
        VkClearValue.Buffer clear = VkClearValue.calloc(1, stack);
        clear.get(0).color().float32(0, 0.0f).float32(1, 0.0f).float32(2, 0.0f).float32(3, 1.0f);
        VkRenderPassBeginInfo renderPassInfo = VkRenderPassBeginInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                .renderPass(renderPass)
                .framebuffer(framebuffers[index])
                .renderArea(area -> area
                        .offset(offset -> offset.x(0).y(0))
                        .extent(extent -> extent.width(width).height(height)))
                .pClearValues(clear);
        vkCmdBeginRenderPass(commandBuffer, renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                stack.longs(set), null);
        if (upscale) {
            // Entrée = image EASU pleine résolution (1:1) : netteté RCAS seulement.
            vkCmdPushConstants(commandBuffer, pipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0,
                    stack.floats((float) width, (float) height,
                            (float) width, (float) height, sharpen));
        }
        VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
        viewport.get(0)
                .x(0.0f)
                .y(0.0f)
                .width(width)
                .height(height)
                .minDepth(0.0f)
                .maxDepth(1.0f);
        vkCmdSetViewport(commandBuffer, 0, viewport);
        VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
        scissor.get(0)
                .offset(offset -> offset.x(0).y(0))
                .extent(extent -> extent.width(width).height(height));
        vkCmdSetScissor(commandBuffer, 0, scissor);
        vkCmdDraw(commandBuffer, 3, 1, 0, 0);
        vkCmdEndRenderPass(commandBuffer);
    }

    /** Passe interne d'upscaling : la frame source est réduite dans la cible basse résolution. */
    private void downscaleFrame(MemoryStack stack, VkCommandBuffer commandBuffer) {
        VkClearValue.Buffer clear = VkClearValue.calloc(1, stack);
        clear.get(0).color().float32(0, 0.0f).float32(1, 0.0f).float32(2, 0.0f).float32(3, 1.0f);
        VkRenderPassBeginInfo renderPassInfo = VkRenderPassBeginInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                .renderPass(scaled.renderPass())
                .framebuffer(scaled.framebuffer())
                .renderArea(area -> area
                        .offset(offset -> offset.x(0).y(0))
                        .extent(extent -> extent.width(scaled.width()).height(scaled.height())))
                .pClearValues(clear);
        vkCmdBeginRenderPass(commandBuffer, renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, scaled.pipeline());
        vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                stack.longs(descriptorSet), null);
        VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
        viewport.get(0)
                .x(0.0f)
                .y(0.0f)
                .width(scaled.width())
                .height(scaled.height())
                .minDepth(0.0f)
                .maxDepth(1.0f);
        vkCmdSetViewport(commandBuffer, 0, viewport);
        VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
        scissor.get(0)
                .offset(offset -> offset.x(0).y(0))
                .extent(extent -> extent.width(scaled.width()).height(scaled.height()));
        vkCmdSetScissor(commandBuffer, 0, scissor);
        vkCmdDraw(commandBuffer, 3, 1, 0, 0);
        vkCmdEndRenderPass(commandBuffer);
    }

    private void presentFrame(MemoryStack stack, VkCommandBuffer commandBuffer, int index) {
        VkDevice device = context.device();
        VkQueue queue = context.graphicsQueue();
        LongBuffer waitSemaphore = stack.longs(sync.acquire());
        IntBuffer waitStages = stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
        PointerBuffer commandBuffers = stack.pointers(commandBuffer);
        LongBuffer signalSemaphore = stack.longs(sync.present()[index]);
        VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .waitSemaphoreCount(1)
                .pWaitSemaphores(waitSemaphore)
                .pWaitDstStageMask(waitStages)
                .pCommandBuffers(commandBuffers)
                .pSignalSemaphores(signalSemaphore);
        check(vkResetFences(device, sync.fence()), "vkResetFences");
        check(vkQueueSubmit(queue, submit, sync.fence()), "vkQueueSubmit");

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
        // Pas de vkQueueWaitIdle ni d'attente de fence ici : la présentation reste
        // asynchrone, la frame suivante attendra seulement la fin de la composition.
    }
    public String describe() {
        String base = "compositeur " + width + "x" + height + ", texture R8G8B8A8_UNORM "
                + (width * height * BYTES_PER_PIXEL) + " octets par frame";
        if (scaled == null) {
            return base;
        }
        return base + ", upscale " + scaled.factor() + " (rendu interne "
                + scaled.width() + "x" + scaled.height() + " → " + width + "x" + height
                + ", EASU compute + RCAS, netteté " + sharpen + ")";
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        VkDevice device = context.device();
        vkDeviceWaitIdle(device);
        vkDestroyFence(device, sync.fence(), null);
        vkDestroySemaphore(device, sync.acquire(), null);
        for (long semaphore : sync.present()) {
            vkDestroySemaphore(device, semaphore, null);
        }
        readback.close();
        if (scaled != null) {
            destroyScaled(device, scaled);
        }
        vkDestroyPipeline(device, pipeline, null);
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        vkDestroyDescriptorPool(device, descriptorPool, null);
        vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null);
        vkDestroySampler(device, sampler, null);
        vkDestroyImageView(device, imageView, null);
        vkDestroyImage(device, image, null);
        vkFreeMemory(device, imageMemory, null);
        vkUnmapMemory(device, stagingMemory);
        vkDestroyBuffer(device, stagingBuffer, null);
        vkFreeMemory(device, stagingMemory, null);
        for (long framebuffer : framebuffers) {
            vkDestroyFramebuffer(device, framebuffer, null);
        }
        for (long view : swapchainViews) {
            vkDestroyImageView(device, view, null);
        }
        vkDestroyRenderPass(device, renderPass, null);
    }

    private static long createScaledRenderPass(VkDevice device, MemoryStack stack) {
        VkAttachmentDescription.Buffer attachment = VkAttachmentDescription.calloc(1, stack);
        attachment.get(0)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .finalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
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
        check(vkCreateRenderPass(device, info, null, out), "vkCreateRenderPass (interne)");
        return out.get(0);
    }

    private static long createScaledImage(VkDevice device, int width, int height, MemoryStack stack) {
        VkImageCreateInfo info = VkImageCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .extent(extent -> extent.width(width).height(height).depth(1))
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        LongBuffer out = stack.mallocLong(1);
        check(vkCreateImage(device, info, null, out), "vkCreateImage (interne)");
        return out.get(0);
    }

    private static Scaled createScaled(
            VkDevice device,
            VulkanContext context,
            long descriptorPool,
            long descriptorSetLayout,
            long pipelineLayout,
            long sampler,
            int width,
            int height,
            float factor,
            MemoryStack stack) {
        int scaledWidth = Math.max(1, Math.round(width * factor));
        int scaledHeight = Math.max(1, Math.round(height * factor));
        long renderPass = createScaledRenderPass(device, stack);
        long image = createScaledImage(device, scaledWidth, scaledHeight, stack);
        long memory = allocateImageMemory(context, image, stack);
        long view = createImageView(device, image, VK_FORMAT_R8G8B8A8_UNORM, stack);
        long framebuffer = createFramebuffer(device, renderPass, view, scaledWidth, scaledHeight, stack);
        long descriptorSet = allocateDescriptorSet(device, descriptorPool, descriptorSetLayout, stack);
        writeDescriptorSet(device, descriptorSet, view, sampler, stack);
        long pipeline = createPipeline(device, renderPass, pipelineLayout, VERTEX_SHADER, FRAGMENT_SHADER, stack);
        EasuStage easu = EasuStage.create(context, sampler, view, scaledWidth, scaledHeight,
                width, height, descriptorPool, descriptorSetLayout);
        return new Scaled(factor, scaledWidth, scaledHeight, image, memory, view, framebuffer,
                renderPass, pipeline, descriptorSet, easu);
    }

    private static void destroyScaled(VkDevice device, Scaled scaled) {
        if (scaled.easu() != null) {
            scaled.easu().close();
        }
        vkDestroyPipeline(device, scaled.pipeline(), null);
        vkDestroyFramebuffer(device, scaled.framebuffer(), null);
        vkDestroyImageView(device, scaled.view(), null);
        vkDestroyImage(device, scaled.image(), null);
        vkFreeMemory(device, scaled.memory(), null);
        vkDestroyRenderPass(device, scaled.renderPass(), null);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " a échoué (VkResult " + result + ")");
        }
    }
}
