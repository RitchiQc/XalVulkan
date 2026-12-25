package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBuffer;
import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.BufferUtils;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.nativevk.GlslToSpirv;
import org.xaltar.xalvulkan.sodium.SodiumVkCommandList;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Terrain Sodium 0.8.x (CompactChunkVertex, stride 20) sur le backend Vulkan Blaze3D :
 * pipeline par passe, UBO Globals par frame, push constant par region (offset relatif
 * camera + cutout), draws indirects depuis les MultiDrawBatch de Sodium.
 */
public final class SodiumVkTerrains {
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    private static final int STRIDE = 20;
    private static final int GLOBALS_BYTES = 128;
    private static final int PUSH_BYTES = 16;
    private static final int RING = 64;
    private static final int INDIRECT_STRIDE = 20;
    private static final int INDIRECT_COMMANDS = 262144;
    private static final String SHADER_DIR = "/assets/xalvulkan/shaders/sodium/";

    /** Remplit un batch Sodium (fillCommandBuffer prive de DefaultChunkRenderer, expose par mixin). */
    public interface BatchFiller {
        void fill(MultiDrawBatch batch, RenderRegion region, SectionRenderDataStorage storage,
                ChunkRenderList list, CameraTransform camera, TerrainRenderPass pass,
                boolean useBlockFaceCulling, boolean indexed);
    }

    private static final LongBuffer BIND_VERTEX = BufferUtils.createLongBuffer(1);
    private static final LongBuffer BIND_OFFSETS = BufferUtils.createLongBuffer(1);
    private static final ByteBuffer PUSH_CONSTANTS =
            BufferUtils.createByteBuffer(PUSH_BYTES).order(ByteOrder.nativeOrder());
    private static VulkanContext owner;
    private static final Matrix4f MVP = new Matrix4f();
    private static long setLayout;
    private static long pipelineLayout;
    private static long descriptorPool;
    private static long[] sets = new long[0];
    private static BlazeResources.BlazeBuffer uniforms;
    private static BlazeResources.BlazeBuffer indirect;
    private static final long[] slotBlockView = new long[RING];
    private static final long[] slotLightView = new long[RING];
    private static final long[] slotBlockSampler = new long[RING];
    private static final long[] slotLightSampler = new long[RING];
    private static final Map<Long, Long> pipelines = new HashMap<>();
    private static int globalsSerial = Integer.MIN_VALUE;
    private static int globalsSlot;
    private static int indirectSerial = Integer.MIN_VALUE;
    private static int indirectCursor;
    private static String vertexSource;
    private static final String[] fragmentSources = new String[3];
    private static final boolean FLAT = debugFlag("xalvulkan.sodium.flat", "XALVULKAN_SODIUM_FLAT");
    private static final boolean NOFOG = debugFlag("xalvulkan.sodium.nofog", "XALVULKAN_SODIUM_NOFOG");
    private static final boolean NOTEX = debugFlag("xalvulkan.sodium.notex", "XALVULKAN_SODIUM_NOTEX");
    private static volatile boolean failed;
    private static int uplogPasses;

    private static boolean debugFlag(String property, String env) {
        String value = System.getProperty(property);
        if (value == null) {
            value = System.getenv(env);
        }
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return !(trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("no") || trimmed.equals("0"));
    }

    private SodiumVkTerrains() {
    }

    /** Rend une passe de terrain Sodium dans une render pass Vulkan ouverte sur sa cible. */
    public static void render(ChunkRenderMatrices matrices, CommandList commandList,
            ChunkRenderListIterable lists, TerrainRenderPass pass, CameraTransform camera,
            FogParameters fog, boolean indexed, GpuSampler terrainSampler,
            SharedQuadIndexBuffer sharedIndexBuffer, BatchFiller filler) {
        if (failed) {
            return;
        }
        long pT = System.nanoTime();
        try {
            renderLocked(matrices, commandList, lists, pass, camera, fog, indexed, terrainSampler,
                    sharedIndexBuffer, filler);
        } catch (Throwable error) {
            failed = true;
            LOG.warn("Sodium-Vulkan : rendu du terrain impossible : " + error);
            Blaze.fail(new IllegalStateException("Sodium-Vulkan terrain : " + error, error));
        } finally {
            VkBlazeEncoder.Prof.sodiumNs += System.nanoTime() - pT;
            VkBlazeEncoder.Prof.sodiumN++;
        }
    }

    private static void renderLocked(ChunkRenderMatrices matrices, CommandList commandList,
            ChunkRenderListIterable lists, TerrainRenderPass pass, CameraTransform camera,
            FogParameters fog, boolean indexed, GpuSampler terrainSampler,
            SharedQuadIndexBuffer sharedIndexBuffer, BatchFiller filler) {
        VulkanContext context = Blaze.context();
        VkBlazeEncoder encoder = Blaze.encoder();
        if (context == null || encoder == null) {
            return;
        }
        RenderTarget target = pass.getTarget();
        GpuTextureView colorView = target == null ? null : target.getColorTextureView();
        GpuTextureView depthView = target == null ? null : target.getDepthTextureView();
        if (!(colorView instanceof BlazeTextures.BlazeTextureView color)
                || !(depthView instanceof BlazeTextures.BlazeTextureView depth)) {
            return;
        }
        GpuTextureView atlasView = pass.getAtlas();
        GpuTextureView lightView = lightView();
        if (!(atlasView instanceof BlazeTextures.BlazeTextureView atlas)
                || !(lightView instanceof BlazeTextures.BlazeTextureView light)
                || !(terrainSampler instanceof BlazeSampler blockSampler)) {
            return;
        }
        GpuSampler lightSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        if (!(lightSampler instanceof BlazeSampler lightSamplerBlaze)) {
            return;
        }
        ensureSkeleton(context);
        int colorFormat = color.texture.vkFormat;
        int depthFormat = depth.texture.vkFormat;
        encoder.lockFrame();
        try {
            encoder.transition(atlas.texture.image, atlas.texture.aspect,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            encoder.transition(light.texture.image, light.texture.aspect,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        } finally {
            encoder.unlockFrame();
        }
        String passTag = pass.isTranslucent() ? "sodium translucent"
                : pass.supportsFragmentDiscard() ? "sodium cutout" : "sodium solid";
        int variant = pass.isTranslucent() ? 2 : pass.supportsFragmentDiscard() ? 1 : 0;
        encoder.beginReusablePass(passTag, colorView, depthView);
        int statRegions = 0;
        int statDraws = 0;
        long statIndices = 0L;
        long lastVertex = 0L;
        long lastIndex = 0L;
        try {
            int serial = encoder.frameSerial();
            int slotIndex = encoder.currentSlot();
            VkCommandBuffer cmd = encoder.commandBuffer();
            long pipeline = pipeline(context, encoder.currentRenderPassHandle(), colorFormat,
                    depthFormat, variant, pass.getPipeline());
            int slot = prepareFrame(serial, matrices, fog, atlas.getWidth(0), atlas.getHeight(0),
                    atlas.view, light.view, blockSampler.handle, lightSamplerBlaze.handle);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
            try (MemoryStack stack = stackPush()) {
                VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
                viewport.get(0).x(0f).y(0f).width(target.width).height(target.height)
                        .minDepth(0f).maxDepth(1f);
                vkCmdSetViewport(cmd, 0, viewport);
                VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
                rect.get(0).offset(o -> o.x(0).y(0))
                        .extent(e -> e.width(target.width).height(target.height));
                vkCmdSetScissor(cmd, 0, rect);
            }
            try (MemoryStack stack = stackPush()) {
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                        stack.longs(sets[slot]), null);
            }
            boolean cutout = pass.supportsFragmentDiscard();
            boolean faceCulling = SodiumClientMod.options().performance.useBlockFaceCulling;
            boolean indexedPass = pass.isTranslucent() && indexed;
            for (Iterator<ChunkRenderList> it = lists.iterator(pass.isTranslucent()); it.hasNext();) {
                ChunkRenderList list = it.next();
                RenderRegion region = list.getRegion();
                SectionRenderDataStorage storage = region.getStorage(pass);
                if (storage == null) {
                    continue;
                }
                MultiDrawBatch batch = region.getCachedBatch(pass);
                if (!batch.isFilled) {
                    filler.fill(batch, region, storage, list, camera, pass, faceCulling, indexedPass);
                    VkBlazeEncoder.Prof.sodiumFills++;
                } else {
                    VkBlazeEncoder.Prof.sodiumReuses++;
                }
                if (batch.isEmpty()) {
                    continue;
                }
                if (!indexedPass) {
                    sharedIndexBuffer.ensureCapacity(commandList, batch.getIndexBufferSize());
                }
                RenderRegion.DeviceResources resources = region.getResources();
                GlBuffer geometry = resources == null ? null : resources.getGeometryBuffer();
                GlBuffer index = indexedPass
                        ? (resources == null ? null : resources.getIndexBuffer())
                        : sharedIndexBuffer.getBufferObject();
                GpuBuffer vertexGpu = SodiumVkCommandList.buffer(geometry);
                GpuBuffer indexGpu = SodiumVkCommandList.buffer(index);
                if (!(vertexGpu instanceof BlazeResources.BlazeBuffer vertex)
                        || !(indexGpu instanceof BlazeResources.BlazeBuffer elements)) {
                    continue;
                }
                long indirectOffset = reserveIndirect(serial, slotIndex, batch.size);
                if (indirectOffset < 0) {
                    continue;
                }
                statRegions++;
                statDraws += batch.size;
                statIndices += writeIndirect(batch, indirectOffset);
                if (vertex.buffer != lastVertex) {
                    BIND_VERTEX.put(0, vertex.buffer);
                    BIND_OFFSETS.put(0, 0L);
                    vkCmdBindVertexBuffers(cmd, 0, BIND_VERTEX, BIND_OFFSETS);
                    lastVertex = vertex.buffer;
                }
                if (elements.buffer != lastIndex) {
                    vkCmdBindIndexBuffer(cmd, elements.buffer, 0L, VK_INDEX_TYPE_UINT32);
                    lastIndex = elements.buffer;
                }
                PUSH_CONSTANTS.putFloat(0, (region.getOriginX() - camera.intX) - camera.fracX);
                PUSH_CONSTANTS.putFloat(4, (region.getOriginY() - camera.intY) - camera.fracY);
                PUSH_CONSTANTS.putFloat(8, (region.getOriginZ() - camera.intZ) - camera.fracZ);
                PUSH_CONSTANTS.putFloat(12, cutout ? 1.0f : 0.0f);
                PUSH_CONSTANTS.position(0).limit(PUSH_BYTES);
                vkCmdPushConstants(cmd, pipelineLayout,
                        VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, PUSH_CONSTANTS);
                vkCmdDrawIndexedIndirect(cmd, indirect.buffer, indirectOffset, batch.size,
                        INDIRECT_STRIDE);
                encoder.countDraw();
            }
            VkBlazeEncoder.Prof.SODIUM_REGIONS[variant] += statRegions;
            VkBlazeEncoder.Prof.SODIUM_DRAWS[variant] += statDraws;
            VkBlazeEncoder.Prof.SODIUM_INDICES[variant] += statIndices;
            if (BlazeVulkanBridge.uplogEnabled() && uplogPasses < 160) {
                uplogPasses++;
                BlazeVulkanBridge.uplog("pass variant=" + variant + " serial=" + serial + " slot=" + slotIndex
                        + " regions=" + statRegions + " cmds=" + statDraws + " idx=" + statIndices
                        + " fills=" + VkBlazeEncoder.Prof.sodiumFills
                        + " reuses=" + VkBlazeEncoder.Prof.sodiumReuses);
            }
        } catch (Throwable error) {
            encoder.closeLingeringPass();
            throw error;
        }
    }

    private static GpuTextureView lightView() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return null;
        }
        return minecraft.gameRenderer.lightTexture().getTextureView();
    }

    /** Reserve la place des commandes indirectes de la frame ; -1 si le tampon est plein. */
    private static long reserveIndirect(int serial, int slot, int drawCount) {
        if (serial != indirectSerial) {
            indirectSerial = serial;
            indirectCursor = 0;
        }
        if (indirectCursor + drawCount > INDIRECT_COMMANDS) {
            LOG.warn("Sodium-Vulkan : commandes indirectes epuisees ("
                    + (indirectCursor + drawCount) + " > " + INDIRECT_COMMANDS + ")");
            return -1L;
        }
        long offset = ((long) slot * INDIRECT_COMMANDS + indirectCursor) * INDIRECT_STRIDE;
        indirectCursor += drawCount;
        return offset;
    }

    /** Traduit le batch Sodium (pointeurs par commande) en VkDrawIndexedIndirectCommand ; renvoie le total d'indices. */
    private static long writeIndirect(MultiDrawBatch batch, long offset) {
        ByteBuffer view = indirect.view;
        int base = (int) offset;
        long pointers = batch.pElementPointer;
        long counts = batch.pElementCount;
        long vertices = batch.pBaseVertex;
        long totalIndices = 0L;
        for (int i = 0; i < batch.size; i++) {
            int indexCount = MemoryUtil.memGetInt(counts + i * 4L);
            totalIndices += indexCount;
            long element = MemoryUtil.memGetAddress(pointers + i * 8L);
            int baseVertex = MemoryUtil.memGetInt(vertices + i * 4L);
            int at = base + i * INDIRECT_STRIDE;
            view.putInt(at, indexCount);
            view.putInt(at + 4, 1);
            view.putInt(at + 8, (int) (element >>> 2));
            view.putInt(at + 12, baseVertex);
            view.putInt(at + 16, 0);
        }
        return totalIndices;
    }

    private static int prepareFrame(int serial, ChunkRenderMatrices matrices, FogParameters fog,
            int atlasWidth, int atlasHeight, long blockView, long lightView, long blockSampler,
            long lightSampler) {
        int slot = Math.floorMod(serial, RING);
        if (serial != globalsSerial) {
            globalsSerial = serial;
            globalsSlot = slot;
            writeGlobals(slot, matrices, fog, atlasWidth, atlasHeight);
        }
        int bound = globalsSlot;
        if (slotBlockView[bound] != blockView || slotLightView[bound] != lightView
                || slotBlockSampler[bound] != blockSampler
                || slotLightSampler[bound] != lightSampler) {
            slotBlockView[bound] = blockView;
            slotLightView[bound] = lightView;
            slotBlockSampler[bound] = blockSampler;
            slotLightSampler[bound] = lightSampler;
            updateImages(bound, blockView, lightView, blockSampler, lightSampler);
        }
        return bound;
    }

    private static void writeGlobals(int slot, ChunkRenderMatrices matrices, FogParameters fog,
            int atlasWidth, int atlasHeight) {
        ByteBuffer view = uniforms.view;
        int base = slot * GLOBALS_BYTES;
        MVP.set(matrices.projection()).mul(matrices.modelView());
        putMatrix(view, base, MVP);
        int cursor = base + 64;
        view.putFloat(cursor, fog.red());
        view.putFloat(cursor + 4, fog.green());
        view.putFloat(cursor + 8, fog.blue());
        view.putFloat(cursor + 12, fog.alpha());
        cursor = base + 80;
        view.putFloat(cursor, fog.environmentalStart());
        view.putFloat(cursor + 4, fog.environmentalEnd());
        cursor = base + 88;
        view.putFloat(cursor, fog.renderStart());
        view.putFloat(cursor + 4, fog.renderEnd());
        float width = Math.max(1, atlasWidth);
        float height = Math.max(1, atlasHeight);
        cursor = base + 96;
        view.putFloat(cursor, 1.0f / 32768.0f - (1.0f / width) / 256.0f);
        view.putFloat(cursor + 4, 1.0f / 32768.0f - (1.0f / height) / 256.0f);
        cursor = base + 104;
        view.putFloat(cursor, 1.0f / width);
        view.putFloat(cursor + 4, 1.0f / height);
        float envStart = fog.environmentalStart();
        float envScale = 1.0f / Math.max(fog.environmentalEnd() - envStart, 0.0001f);
        float renderStart = fog.renderStart();
        float renderScale = 1.0f / Math.max(fog.renderEnd() - renderStart, 0.0001f);
        cursor = base + 112;
        view.putFloat(cursor, envScale);
        view.putFloat(cursor + 4, -envStart * envScale);
        view.putFloat(cursor + 8, renderScale);
        view.putFloat(cursor + 12, -renderStart * renderScale);
    }

    private static void putMatrix(ByteBuffer view, int offset, Matrix4fc matrix) {
        int cursor = offset;
        for (int column = 0; column < 4; column++) {
            for (int row = 0; row < 4; row++) {
                view.putFloat(cursor, matrix.get(column, row));
                cursor += 4;
            }
        }
    }

    private static void updateImages(int slot, long blockView, long lightView, long blockSampler,
            long lightSampler) {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorImageInfo.Buffer images = VkDescriptorImageInfo.calloc(2, stack);
            images.get(0).sampler(blockSampler).imageView(blockView)
                    .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            images.get(1).sampler(lightSampler).imageView(lightView)
                    .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            writes.get(0).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(sets[slot])
                    .dstBinding(1).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(images.position(0));
            writes.get(1).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(sets[slot])
                    .dstBinding(2).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(images.position(1));
            vkUpdateDescriptorSets(owner.device(), writes, null);
        }
    }

    /** Apres perte du device : le socle (layouts, pool, sets, pipelines, buffers) sera reconstruit. */
    static void resetForDeviceLost() {
        owner = null;
        setLayout = 0L;
        pipelineLayout = 0L;
        descriptorPool = 0L;
        sets = new long[0];
        pipelines.clear();
        globalsSerial = Integer.MIN_VALUE;
        globalsSlot = 0;
        indirectSerial = Integer.MIN_VALUE;
        indirectCursor = 0;
        failed = false;
        if (uniforms != null) {
            uniforms.abandon();
            uniforms = null;
        }
        if (indirect != null) {
            indirect.abandon();
            indirect = null;
        }
        for (int i = 0; i < RING; i++) {
            slotBlockView[i] = 0L;
            slotLightView[i] = 0L;
            slotBlockSampler[i] = 0L;
            slotLightSampler[i] = 0L;
        }
        vertexSource = null;
        for (int i = 0; i < fragmentSources.length; i++) {
            fragmentSources[i] = null;
        }
    }
   /** Cree (une fois par contexte Vulkan) layouts, pool, sets du ring et buffers. */
    private static void ensureSkeleton(VulkanContext context) {
        if (owner == context && sets.length == RING && pipelineLayout != 0L) {
            return;
        }
        owner = context;
        pipelines.clear();
        globalsSerial = Integer.MIN_VALUE;
        indirectSerial = Integer.MIN_VALUE;
        for (int i = 0; i < RING; i++) {
            slotBlockView[i] = 0L;
            slotLightView[i] = 0L;
            slotBlockSampler[i] = 0L;
            slotLightSampler[i] = 0L;
        }
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(3, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1)
                    .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT);
            VkDescriptorSetLayoutCreateInfo setInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO).pBindings(bindings);
            LongBuffer out = stack.mallocLong(1);
            BlazeResources.check(vkCreateDescriptorSetLayout(device, setInfo, null, out),
                    "vkCreateDescriptorSetLayout (sodium-vk)");
            setLayout = out.get(0);
            VkPushConstantRange.Buffer range = VkPushConstantRange.calloc(1, stack);
            range.get(0).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT)
                    .offset(0).size(PUSH_BYTES);
            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(setLayout)).pPushConstantRanges(range);
            BlazeResources.check(vkCreatePipelineLayout(device, layoutInfo, null, out),
                    "vkCreatePipelineLayout (sodium-vk)");
            pipelineLayout = out.get(0);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(RING);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(RING * 2);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO).maxSets(RING)
                    .pPoolSizes(sizes);
            LongBuffer pool = stack.mallocLong(1);
            BlazeResources.check(vkCreateDescriptorPool(device, poolInfo, null, pool),
                    "vkCreateDescriptorPool (sodium-vk)");
            descriptorPool = pool.get(0);
            VkDescriptorSetAllocateInfo allocate = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descriptorPool);
            LongBuffer layouts = stack.mallocLong(RING);
            for (int i = 0; i < RING; i++) {
                layouts.put(i, setLayout);
            }
            allocate.pSetLayouts(layouts);
            LongBuffer allocated = stack.mallocLong(RING);
            BlazeResources.check(vkAllocateDescriptorSets(device, allocate, allocated),
                    "vkAllocateDescriptorSets (sodium-vk)");
            sets = new long[RING];
            for (int i = 0; i < RING; i++) {
                sets[i] = allocated.get(i);
            }
        }
        uniforms = new BlazeResources.BlazeBuffer(context,
                BlazeState.BUFFER_UNIFORM | BlazeState.BUFFER_MAP_WRITE,
                (long) RING * GLOBALS_BYTES, null);
        indirect = new BlazeResources.BlazeBuffer(context,
                BlazeState.BUFFER_INDIRECT | BlazeState.BUFFER_MAP_WRITE,
                (long) INDIRECT_COMMANDS * VkBlazeEncoder.SLOTS * INDIRECT_STRIDE, null);
        try (MemoryStack stack = stackPush()) {
            VkDescriptorBufferInfo.Buffer infos = VkDescriptorBufferInfo.calloc(RING, stack);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(RING, stack);
            for (int i = 0; i < RING; i++) {
                infos.get(i).buffer(uniforms.buffer).offset((long) i * GLOBALS_BYTES)
                        .range(GLOBALS_BYTES);
                writes.get(i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(sets[i])
                        .dstBinding(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                        .pBufferInfo(infos.position(i));
            }
            vkUpdateDescriptorSets(device, writes, null);
        }
        LOG.info("Sodium-Vulkan : socle terrain initialise (" + RING + " sets, "
                + INDIRECT_COMMANDS + " commandes indirectes)");
    }

    private static long pipeline(VulkanContext context, long renderPass, int colorFormat,
            int depthFormat, int variant, RenderPipeline source) {
        long key = renderPass * 1000003L + colorFormat * 31L + depthFormat * 131L
                + variant * 104729L
                + (source == null ? 0L : System.identityHashCode(source) * 7919L);
        Long cached = pipelines.get(key);
        if (cached != null) {
            return cached;
        }
        long started = System.nanoTime();
        byte[] vertex = GlslToSpirv.compile("sodium-terrain:v", true, vertexSource());
        byte[] fragment = GlslToSpirv.compile("sodium-terrain:f", false, fragmentSource(variant));
        long created = build(context, renderPass, vertex, fragment, source, variant);
        pipelines.put(key, created);
        LOG.info("Sodium-Vulkan : pipeline terrain cree en "
                + (System.nanoTime() - started) / 1_000_000 + " ms (rp " + renderPass
                + ", variante " + variantName(variant) + ")");
        return created;
    }

    private static String variantName(int variant) {
        return variant == 2 ? "translucent" : variant == 1 ? "cutout" : "solid";
    }

    private static long build(VulkanContext context, long renderPass, byte[] vertexSpirv,
            byte[] fragmentSpirv, RenderPipeline source, int variant) {
        VkDevice device = context.device();
        try (MemoryStack stack = stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            long vertexModule = BlazePipelines.module(device, stack, vertexSpirv, out);
            long fragmentModule = BlazePipelines.module(device, stack, fragmentSpirv, out);
            try {
                ByteBuffer mainName = stack.UTF8("main");
                VkPipelineShaderStageCreateInfo.Buffer stages =
                        VkPipelineShaderStageCreateInfo.calloc(2, stack);
                stages.get(0).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertexModule).pName(mainName);
                stages.get(1).sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragmentModule).pName(mainName);
                VkVertexInputBindingDescription.Buffer binding =
                        VkVertexInputBindingDescription.calloc(1, stack);
                binding.get(0).binding(0).stride(STRIDE).inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
                VkVertexInputAttributeDescription.Buffer attrs =
                        VkVertexInputAttributeDescription.calloc(4, stack);
                attrs.get(0).location(0).binding(0).format(VK_FORMAT_R32G32_UINT).offset(0);
                attrs.get(1).location(1).binding(0).format(VK_FORMAT_R8G8B8A8_UNORM).offset(8);
                attrs.get(2).location(2).binding(0).format(VK_FORMAT_R16G16_UINT).offset(12);
                attrs.get(3).location(3).binding(0).format(VK_FORMAT_R8G8B8A8_UINT).offset(16);
                var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
                        .pVertexBindingDescriptions(binding).pVertexAttributeDescriptions(attrs);
                var assembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                        .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
                var viewport = VkPipelineViewportStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                        .viewportCount(1).scissorCount(1);
                int cullMode = source == null ? VK_CULL_MODE_BACK_BIT
                        : BlazeState.cullMode(source.isCull());
                var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                        .polygonMode(VK_POLYGON_MODE_FILL)
                        .cullMode(cullMode)
                        .frontFace(VK_FRONT_FACE_CLOCKWISE).lineWidth(1.0f);
                var multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                        .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
                boolean depthTest = source == null
                        || source.getDepthTestFunction()
                        != com.mojang.blaze3d.platform.DepthTestFunction.NO_DEPTH_TEST;
                boolean depthWrite = depthTest && source != null && source.isWriteDepth();
                var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                        .depthTestEnable(depthTest)
                        .depthWriteEnable(depthWrite)
                        .depthCompareOp(source == null ? VK_COMPARE_OP_LESS_OR_EQUAL
                                : BlazeState.compareOp(source.getDepthTestFunction().name()));
                var blend = source == null ? null : source.getBlendFunction().orElse(null);
                var attachment = VkPipelineColorBlendAttachmentState.calloc(1, stack);
                attachment.get(0).colorWriteMask(0xF);
                if (blend != null) {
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
                        .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT,
                                VK_DYNAMIC_STATE_SCISSOR));
                var info = VkGraphicsPipelineCreateInfo.calloc(1, stack);
                info.get(0).sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                        .pStages(stages).pVertexInputState(vertexInput)
                        .pInputAssemblyState(assembly).pViewportState(viewport)
                        .pRasterizationState(raster).pMultisampleState(multisample)
                        .pDepthStencilState(depth).pColorBlendState(colorBlend)
                        .pDynamicState(dynamic).layout(pipelineLayout).renderPass(renderPass)
                        .subpass(0);
                BlazeResources.check(vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, info, null, out),
                        "vkCreateGraphicsPipelines (sodium-vk)");
                LOG.info("Sodium-Vulkan : etat " + variantName(variant) + " cull=" + cullMode
                        + " depthTest=" + depthTest + " depthWrite=" + depthWrite
                        + " blend=" + (blend != null)
                        + (FLAT ? " FLAT" : "") + (NOFOG ? " NOFOG" : "") + (NOTEX ? " NOTEX" : ""));
                return out.get(0);
            } finally {
                vkDestroyShaderModule(device, vertexModule, null);
                vkDestroyShaderModule(device, fragmentModule, null);
            }
        }
    }

    private static String vertexSource() {
        if (vertexSource == null) {
            String source = load("terrain.vsh");
            if (BlazeFeatures.zRemap) {
                source = source.replace(
                        "gl_Position = u_Globals.MVP * vec4(position, 1.0);",
                        "gl_Position = u_Globals.MVP * vec4(position, 1.0);\n"
                                + "    gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5;");
            }
            vertexSource = source;
        }
        return vertexSource;
    }

    private static String fragmentSource(int variant) {
        int index = variant < 0 || variant >= fragmentSources.length ? 0 : variant;
        String cached = fragmentSources[index];
        if (cached != null) {
            return cached;
        }
        String source;
        if (FLAT) {
            source = "#version 450\nlayout(location = 0) out vec4 fragColor;\n"
                    + "void main() { fragColor = vec4(0.5, 0.5, 0.5, 1.0); }\n";
        } else {
            source = load("terrain.fsh").replace("\r\n", "\n");
            if (index != 1) {
                source = source.replace(
                        "    if (u_Region.RegionOffset.w > 0.5 && color.a < CUTOFFS[(v_Material >> 1u) & 3u]) {\n"
                                + "        discard;\n"
                                + "    }\n",
                        "");
            }
            if (NOFOG) {
                source = source.replace(
                        "    fragColor = vec4(mix(color.rgb, u_Globals.FogColor.rgb, max(envFog, renderFog) * u_Globals.FogColor.a), color.a);",
                        "    fragColor = color;");
            }
            if (NOTEX) {
                source = source.replace(
                        "    vec4 color = texture(u_BlockTex, v_TexCoord) * v_Color;",
                        "    vec4 color = v_Color;");
            }
        }
        fragmentSources[index] = source;
        return source;
    }

    private static String load(String name) {
        try (InputStream stream = SodiumVkTerrains.class.getResourceAsStream(SHADER_DIR + name)) {
            if (stream == null) {
                throw new IllegalStateException("shader Sodium introuvable : " + name);
            }
            return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("lecture du shader Sodium " + name, error);
        }
    }
}
