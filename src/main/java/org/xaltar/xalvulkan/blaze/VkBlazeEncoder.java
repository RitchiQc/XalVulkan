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
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private int passCount;
    private int uploadCount;
    private int presentCount;
    private final VkBlazeDevice device;
    private final VulkanContext context;
    private final VkDevice vk;
    private final VkCommandBuffer cmd;
    private final long commandHandle;
    private final long descriptorPool;
    private boolean frameOpen;
    private boolean closed;
    private final Map<Long, Integer> layouts = new HashMap<>();
    private final Map<Long, Long> renderPasses = new HashMap<>();
    private final Map<FbKey, Long> framebuffers = new HashMap<>();
    private final Map<Long, Long> descriptorSets = new HashMap<>();
    private final List<AutoCloseable> graveyard = new ArrayList<>();
    private long currentRenderPass;
    private GpuTextureView dummyView;
    private GpuSampler dummySampler;
    private GpuBuffer dummyUniform;
    private BlazePresenter presenter;

    private record FbKey(long renderPass, long colorView, long depthView, int width, int height) {
    }

    VkBlazeEncoder(VkBlazeDevice device, VulkanContext context) {
        this.device = device;
        this.context = context;
        this.vk = context.device();
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocate = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(context.commandPool())
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            PointerBuffer out = stack.mallocPointer(1);
            BlazeResources.check(vkAllocateCommandBuffers(vk, allocate, out), "vkAllocateCommandBuffers (blaze)");
            cmd = new VkCommandBuffer(out.get(0), vk);
            commandHandle = out.get(0);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(256);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(512);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO).maxSets(512).pPoolSizes(sizes);
            LongBuffer pool = stack.mallocLong(1);
            BlazeResources.check(vkCreateDescriptorPool(vk, poolInfo, null, pool), "vkCreateDescriptorPool (blaze)");
            descriptorPool = pool.get(0);
        }
    }

    VulkanContext context() {
        return context;
    }

    /** Debut de frame paresseux : reinitialise command buffer et pool de descripteurs. */
    VkCommandBuffer frame() {
        if (!frameOpen) {
            BlazeResources.check(vkResetCommandBuffer(cmd, 0), "vkResetCommandBuffer (blaze)");
            try (MemoryStack stack = stackPush()) {
                BlazeResources.check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer (blaze)");
            }
            frameOpen = true;
            BlazeResources.check(vkResetDescriptorPool(vk, descriptorPool, 0), "vkResetDescriptorPool (blaze)");
            descriptorSets.clear();
        }
        return cmd;
    }

    void barrier(long image, int aspect, int oldLayout, int newLayout, int baseMip, int levelCount) {
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
            barrier.get(0).sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
                    .oldLayout(oldLayout).newLayout(newLayout)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .subresourceRange(r -> r.aspectMask(aspect).baseMipLevel(baseMip)
                            .levelCount(levelCount).baseArrayLayer(0).layerCount(1));
            vkCmdPipelineBarrier(frame(), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier);
        }
    }

    void transition(long image, int aspect, int newLayout) {
        int old = layouts.getOrDefault(image, VK_IMAGE_LAYOUT_UNDEFINED);
        if (old == newLayout) {
            return;
        }
        barrier(image, aspect, old, newLayout, 0, VK_REMAINING_MIP_LEVELS);
        layouts.put(image, newLayout);
    }

    /** Oublie une image/vue detruite (layout + framebuffers susceptibles de la referencer). */
    void forget(long handle) {
        layouts.remove(handle);
        if (!framebuffers.isEmpty()) {
            vkDeviceWaitIdle(vk);
            for (long framebuffer : framebuffers.values()) {
                vkDestroyFramebuffer(vk, framebuffer, null);
            }
            framebuffers.clear();
        }
    }

    long currentRenderPassHandle() {
        return currentRenderPass;
    }

    void beginRenderPass(long handle) {
        currentRenderPass = handle;
    }

    void endRenderPass() {
        currentRenderPass = 0;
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

    long renderPassFor(int colorFormat, int depthFormat) {
        long key = colorFormat | ((long) depthFormat << 32);
        Long existing = renderPasses.get(key);
        if (existing != null) {
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            int count = depthFormat != 0 ? 2 : 1;
            VkAttachmentDescription.Buffer att = VkAttachmentDescription.calloc(count, stack);
            att.get(0).format(colorFormat).samples(VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            if (count == 2) {
                att.get(1).format(depthFormat).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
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
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT)
                    .srcAccessMask(0)
                    .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT);
            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO)
                    .pAttachments(att).pSubpasses(subpass).pDependencies(dep);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateRenderPass(vk, info, null, out), "vkCreateRenderPass (blaze)");
            renderPasses.put(key, out.get(0));
            return out.get(0);
        }
    }

    long framebuffer(long renderPass, long colorView, long depthView, int width, int height) {
        FbKey key = new FbKey(renderPass, colorView, depthView, width, height);
        Long existing = framebuffers.get(key);
        if (existing != null) {
            return existing;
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
            framebuffers.put(key, out.get(0));
            return out.get(0);
        }
    }

    long descriptorSet(BlazePipelines.Pipeline pipeline) {
        Long existing = descriptorSets.get(pipeline.handle());
        if (existing != null) {
            return existing;
        }
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descriptorPool).pSetLayouts(stack.longs(pipeline.setLayout()));
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkAllocateDescriptorSets(vk, info, out), "vkAllocateDescriptorSets (blaze)");
            descriptorSets.put(pipeline.handle(), out.get(0));
            return out.get(0);
        }
    }
    void updateDescriptors(BlazePipelines.Pipeline pipeline, long set, Map<Integer, Long> views,
            Map<Integer, Long> samplers, Map<Integer, long[]> uniformValues) {
        int total = pipeline.samplers() + pipeline.uniformCount();
        if (total == 0) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(total, stack);
            VkDescriptorImageInfo.Buffer images =
                    VkDescriptorImageInfo.calloc(Math.max(1, pipeline.samplers()), stack);
            VkDescriptorBufferInfo.Buffer buffers =
                    VkDescriptorBufferInfo.calloc(Math.max(1, pipeline.uniformCount()), stack);
            int slot = 0;
            int ii = 0;
            int bi = 0;
            for (int b = 0; b < total; b++) {
                if (pipeline.isSampler(b)) {
                    long view = views.getOrDefault(b, dummyViewHandle());
                    long sampler = samplers.getOrDefault(b, dummySamplerHandle());
                    images.get(ii).sampler(sampler).imageView(view)
                            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    writes.get(slot).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(b)
                            .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(images.position(ii));
                    ii++;
                } else {
                    long[] u = uniformValues.getOrDefault(b, dummyUniformSlice());
                    buffers.get(bi).buffer(u[0]).offset(u[1]).range(Math.max(16L, u[2]));
                    writes.get(slot).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(b)
                            .descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                            .pBufferInfo(buffers.position(bi));
                    bi++;
                }
                slot++;
            }
            vkUpdateDescriptorSets(vk, writes, null);
        }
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
        if (!frameOpen) {
            return;
        }
        BlazeResources.check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer (blaze)");
        frameOpen = false;
        try (MemoryStack stack = stackPush()) {
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(stack.pointers(commandHandle));
            BlazeResources.check(vkQueueSubmit(context.graphicsQueue(), submit, VK_NULL_HANDLE),
                    "vkQueueSubmit (blaze)");
        }
        vkQueueWaitIdle(context.graphicsQueue());
        cleanup();
    }

    void cleanup() {
        for (AutoCloseable item : graveyard) {
            try {
                item.close();
            } catch (Exception ignored) {
            }
        }
        graveyard.clear();
    }

    VkCommandBuffer commandBuffer() {
        return cmd;
    }

    long commandBufferHandle() {
        return commandHandle;
    }

    void stage(AutoCloseable resource) {
        graveyard.add(resource);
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
        try {
            return beginPass(colorView, clearColor, depthView, clearDepth);
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan createRenderPass : " + error, error));
            return noopPass();
        }
    }

    private RenderPass beginPass(GpuTextureView colorView, OptionalInt clearColor,
            GpuTextureView depthView, OptionalDouble clearDepth) {
        if (passCount++ == 0) {
            LOG.info("Blaze3D Vulkan : premiere render pass " + colorView.getWidth(0) + "x"
                    + colorView.getHeight(0));
        }
        BlazeTextures.BlazeTextureView cv = (BlazeTextures.BlazeTextureView) colorView;
        BlazeTextures.BlazeTexture ct = cv.texture;
        BlazeTextures.BlazeTexture dt = null;
        long depthAttachment = 0L;
        if (depthView != null) {
            BlazeTextures.BlazeTextureView dv = (BlazeTextures.BlazeTextureView) depthView;
            dt = dv.texture;
            depthAttachment = dv.view;
        }
        int width = cv.getWidth(0);
        int height = cv.getHeight(0);
        int depthFormat = dt == null ? 0 : dt.vkFormat;
        long renderPass = renderPassFor(ct.vkFormat, depthFormat);
        VkCommandBuffer buffer = frame();
        transition(ct.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        if (dt != null) {
            transition(dt.image, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        }
        long fb = framebuffer(renderPass, cv.view, depthAttachment, width, height);
        try (MemoryStack stack = stackPush()) {
            VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(renderPass).framebuffer(fb)
                    .renderArea(a -> a.offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height)));
            vkCmdBeginRenderPass(buffer, begin, VK_SUBPASS_CONTENTS_INLINE);
            boolean clearD = dt != null && clearDepth.isPresent();
            if (clearColor.isPresent() || clearD) {
                VkClearAttachment.Buffer clears = VkClearAttachment.calloc(2, stack);
                int count = 0;
                if (clearColor.isPresent()) {
                    clears.get(count).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).colorAttachment(0);
                    clearColor(clears.get(count).clearValue().color(), clearColor.getAsInt());
                    count++;
                }
                if (clearD) {
                    clears.get(count).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).colorAttachment(1);
                    clears.get(count).clearValue().depthStencil().depth((float) clearDepth.getAsDouble()).stencil(0);
                    count++;
                }
                clears.limit(count);
                VkClearRect.Buffer rect = VkClearRect.calloc(1, stack);
                rect.get(0).rect(r -> r.offset(o -> o.x(0).y(0)).extent(e -> e.width(width).height(height)));
                rect.get(0).baseArrayLayer(0).layerCount(1);
                vkCmdClearAttachments(buffer, clears, rect);
            }
        }
        beginRenderPass(renderPass);
        return new BlazePass(this, buffer, width, height, ct.vkFormat, depthFormat);
    }

    @Override
    public void clearColorTexture(GpuTexture texture, int color) {
        BlazeTextures.BlazeTexture t = (BlazeTextures.BlazeTexture) texture;
        transition(t.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkClearColorValue value = VkClearColorValue.calloc(stack);
            clearColor(value, color);
            vkCmdClearColorImage(frame(), t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, value,
                    VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0).levelCount(VK_REMAINING_MIP_LEVELS).baseArrayLayer(0).layerCount(1));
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
        clearColorTexture(color, colorValue);
        clearDepthTexture(depth, depthValue);
    }

    @Override
    public void clearDepthTexture(GpuTexture texture, double depth) {
        BlazeTextures.BlazeTexture t = (BlazeTextures.BlazeTexture) texture;
        transition(t.image, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkClearDepthStencilValue value = VkClearDepthStencilValue.calloc(stack)
                    .depth((float) depth).stencil(0);
            vkCmdClearDepthStencilImage(frame(), t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, value,
                    VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT)
                            .baseMipLevel(0).levelCount(VK_REMAINING_MIP_LEVELS).baseArrayLayer(0).layerCount(1));
        }
    }
    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        if (!(slice.buffer() instanceof BlazeResources.BlazeBuffer buffer)) {
            foreign("writeToBuffer");
            return;
        }
        try {
            ByteBuffer source = data.duplicate();
            int length = (int) Math.min(source.remaining(), slice.length());
            ByteBuffer target = buffer.view.duplicate();
            target.position((int) slice.offset());
            if (source.hasArray()) {
                target.put(source.array(), source.arrayOffset() + source.position(), length);
            } else {
                int limit = source.limit();
                source.limit(source.position() + length);
                target.put(source);
                source.limit(limit);
            }
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan writeToBuffer : " + error, error));
        }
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
            BlazeTextures.BlazeTexture target = (BlazeTextures.BlazeTexture) texture;
            upload(target, mipLevel, depthOrLayer, x, y, width, height,
                    convertPixels(data, format, width, height, target.getFormat().pixelSize()));
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan writeToTexture : " + error, error));
        }
    }

    /** Extrait un rectangle d'une NativeImage (ARGB) vers RGBA8 ou RED8. */
    private static ByteBuffer argbPixels(NativeImage image, int sourceX, int sourceY, int width, int height,
            int bpp) {
        NativeImage.Format format = image.format();
        int components = Math.max(1, format.components());
        int stride = image.getWidth() * components;
        ByteBuffer src = org.lwjgl.system.MemoryUtil.memByteBuffer(image.getPointer(),
                stride * image.getHeight());
        ByteBuffer out = ByteBuffer.allocateDirect(width * height * bpp);
        for (int row = 0; row < height; row++) {
            int rowBase = (sourceY + row) * stride + sourceX * components;
            for (int col = 0; col < width; col++) {
                putPixel(src, rowBase + col * components, format, out, bpp);
            }
        }
        out.flip();
        return out;
    }

    private static void putPixel(ByteBuffer src, int base, NativeImage.Format format, ByteBuffer out, int bpp) {
        int lum = format.hasLuminance() ? src.get(base + format.luminanceOffset()) & 0xFF : 0;
        int r = format.hasRed() ? src.get(base + format.redOffset()) & 0xFF : lum;
        if (bpp == 4) {
            int g = format.hasGreen() ? src.get(base + format.greenOffset()) & 0xFF : lum;
            int b = format.hasBlue() ? src.get(base + format.blueOffset()) & 0xFF : lum;
            int a = format.hasAlpha() ? src.get(base + format.alphaOffset()) & 0xFF : 255;
            out.put((byte) r).put((byte) g).put((byte) b).put((byte) a);
        } else {
            out.put((byte) r);
        }
    }

    /** Convertit des pixels au format NativeImage donne vers RGBA8 ou RED8. */
    private static ByteBuffer convertPixels(ByteBuffer data, NativeImage.Format format, int width, int height,
            int bpp) {
        int components = Math.max(1, format.components());
        ByteBuffer src = data.duplicate();
        int base = src.position();
        if (components == 4 && format.hasRed() && format.hasGreen() && format.hasBlue()
                && format.redOffset() == 0 && format.greenOffset() == 1 && format.blueOffset() == 2
                && format.hasAlpha() && format.alphaOffset() == 3) {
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
            int lum = format.hasLuminance() ? src.get(p + format.luminanceOffset()) & 0xFF : 0;
            int r = format.hasRed() ? src.get(p + format.redOffset()) & 0xFF : lum;
            if (bpp == 4) {
                int g = format.hasGreen() ? src.get(p + format.greenOffset()) & 0xFF : lum;
                int b = format.hasBlue() ? src.get(p + format.blueOffset()) & 0xFF : lum;
                int a = format.hasAlpha() ? src.get(p + format.alphaOffset()) & 0xFF : 255;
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
        int bpp = texture.getFormat().pixelSize();
        BlazeResources.BlazeBuffer staging = new BlazeResources.BlazeBuffer(context,
                BlazeState.BUFFER_COPY_SRC, (long) width * height * bpp, pixels);
        VkCommandBuffer buffer = frame();
        transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).bufferOffset(0L).bufferRowLength(0).bufferImageHeight(0)
                    .imageSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(mip)
                            .baseArrayLayer(layer).layerCount(1))
                    .imageOffset(o -> o.x(x).y(y).z(0))
                    .imageExtent(e -> e.width(width).height(height).depth(1));
            vkCmdCopyBufferToImage(buffer, staging.buffer, texture.image,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        }
        graveyard.add(staging);
        if (graveyard.size() >= 64 && currentRenderPass == 0) {
            submitAndWait();
        }
        if (mip == 0 && texture.getMipLevels() > 1) {
            generateMips(texture);
        }
        int target = (texture.usage() & BlazeState.TEXTURE_BINDING) != 0
                ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
        transition(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, target);
    }

    /** Chaine de mipmaps par blits successifs (niveau 0 deja en TRANSFER_DST_OPTIMAL). */
    private void generateMips(BlazeTextures.BlazeTexture texture) {
        int mips = texture.getMipLevels();
        int width = texture.getWidth(0);
        int height = texture.getHeight(0);
        barrier(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, 0, 1);
        for (int level = 1; level < mips; level++) {
            int previousWidth = width;
            int previousHeight = height;
            width = Math.max(1, width >> 1);
            height = Math.max(1, height >> 1);
            int w = width;
            int h = height;
            final int lvl = level;
            try (MemoryStack stack = stackPush()) {
                VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
                blit.get(0).srcSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(lvl - 1).baseArrayLayer(0).layerCount(1));
                blit.get(0).srcOffsets().get(0).set(0, 0, 0);
                blit.get(0).srcOffsets().get(1).set(previousWidth, previousHeight, 1);
                blit.get(0).dstSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(lvl).baseArrayLayer(0).layerCount(1));
                blit.get(0).dstOffsets().get(0).set(0, 0, 0);
                blit.get(0).dstOffsets().get(1).set(w, h, 1);
                vkCmdBlitImage(frame(), texture.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        texture.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit, VK_FILTER_LINEAR);
            }
            barrier(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, level, 1);
        }
        barrier(texture.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_REMAINING_MIP_LEVELS);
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
        submitAndWait();
        if (callback != null) {
            callback.run();
        }
    }

    @Override
    public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel, int x, int y,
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
    }

    @Override
    public void presentTexture(GpuTextureView texture) {
        try {
            presentNow(texture);
        } catch (Throwable error) {
            Blaze.fail(new IllegalStateException("Blaze3D Vulkan presentTexture : " + error, error));
        }
    }

    private void presentNow(GpuTextureView texture) {
        if (presentCount++ == 0) {
            LOG.info("Blaze3D Vulkan : premiere presentation");
        }
        if (!(texture instanceof BlazeTextures.BlazeTextureView view)) {
            throw new IllegalArgumentException("vue etrangere au backend Vulkan");
        }
        if (presenter == null) {
            presenter = new BlazePresenter(this, context);
        }
        presenter.present(view);
    }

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
        submitAndWait();
        if (presenter != null) {
            presenter.close();
            presenter = null;
        }
        vkDeviceWaitIdle(vk);
        for (long framebuffer : framebuffers.values()) {
            vkDestroyFramebuffer(vk, framebuffer, null);
        }
        framebuffers.clear();
        for (long renderPass : renderPasses.values()) {
            vkDestroyRenderPass(vk, renderPass, null);
        }
        renderPasses.clear();
        if (descriptorPool != 0L) {
            vkDestroyDescriptorPool(vk, descriptorPool, null);
        }
        try (MemoryStack stack = stackPush()) {
            vkFreeCommandBuffers(vk, context.commandPool(), stack.pointers(commandHandle));
        }
    }

    /** Appelé par le presenter après vkEndCommandBuffer : la frame n'est plus enregistrée. */
    void endFrame() {
        frameOpen = false;
    }

    /** Appelé après attente du fence de présentation : libère les ressources temporaires. */
    void releaseFrameResources() {
        cleanup();
    }
}
