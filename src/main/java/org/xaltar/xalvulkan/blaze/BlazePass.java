package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * {@code RenderPass} Vulkan : enregistre dans le command buffer de la frame. Viewport plein
 * cadre à hauteur négative (convention OpenGL, Y vers le haut), scissor en coordonnées
 * haut-gauche (comme Blaze3D), descripteurs mis à jour à la demande avant chaque draw.
 */
final class BlazePass implements RenderPass {
    private static final boolean NO_DRAW = System.getenv("XALVULKAN_BLAZE_NODRAW") != null;
    private static final boolean NO_SPRITE_BLIT = System.getenv("XALVULKAN_BLAZE_NOSPRITEBLIT") != null;
    private static final boolean QUAD_TRACE = System.getenv("XALVULKAN_BLAZE_QUADTRACE") != null;
    private static final boolean NO_SCISSOR = System.getenv("XALVULKAN_BLAZE_NOSCISSOR") != null;
    private static final boolean GTRACE = System.getenv("XALVULKAN_BLAZE_GTRACE") != null;
    private static final boolean BIND_TIME = System.getProperty("xalvulkan.blaze.bindtime") != null
            || System.getenv("XALVULKAN_BLAZE_BINDTIME") != null;
    /** Trace texte active (XALVULKAN_BLAZE_TRACE) : les compteurs de trace par passe ne doivent rien couter sinon. */
    private static final boolean TRACE_ON = Blaze.traceEnabled();
    private static final boolean POS_VIEW = System.getenv("XALVULKAN_BLAZE_POSVIEW") != null;
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private final VkBlazeEncoder enc;
    final VkCommandBuffer cmd;
    final int width;
    final int height;
    final int colorFormat;
    final int depthFormat;
    /** Cible de la passe logique (pour la fusion dans la meme instance VkRenderPass). */
    long renderPassHandle;
    long colorImage;
    long colorAttachmentId;
    long depthImage;
    long depthAttachmentId;
    private BlazePipelines.Pipeline pipeline;
    private long set;
    private boolean bound;
    private boolean dirty;
    private boolean closed;
    /** VkRenderPass terminee (vkCmdEndRenderPass emis) : jamais deux fins pour une meme instance. */
    private boolean ended;
    private Map<String, Long> views;
    private Map<String, Long> samplers;
    private Map<String, long[]> uniforms;
    private int bindTrace;
    private int bindTexTrace;
    private int bindOtherTrace;
    private int guiTextDump;
    private static int guiTextSeq;
    private static final Map<String, Integer> seqCounts = new java.util.concurrent.ConcurrentHashMap<>();
    static volatile boolean menuSeqOn;
    private int vdump;
    private int guiDump;
    private int scissorTrace;
    private int drawTrace;
    private int indexTrace;
    private BlazeResources.BlazeBuffer lastVertex;
    private BlazeResources.BlazeBuffer lastIndex;
    private int indexBytes = 2;
    private String lastTexture;
    private Map<String, String> viewLabels;
    String targetLabel;
    private int scissorX;
    private int scissorY;
    private int scissorW;
    private int scissorH;
    /** Zone native (handle + offset) pour nvkCmdBindVertexBuffers : evite les verifications LongBuffer. */
    private static final long BIND_RAW = org.lwjgl.system.MemoryUtil.nmemAllocChecked(16L);
    private static final long BIND_RAW_OFFSETS = BIND_RAW + 8L;
    private boolean vertexBound;
    private int vertexSlot;
    private long vertexHandle;
    private long vertexOffset;
    private boolean indexBound;
    private long indexHandle;
    private long indexOffset;
    private int indexVkType;

    BlazePass(VkBlazeEncoder enc, VkCommandBuffer cmd, int width, int height,
            int colorFormat, int depthFormat) {
        this.enc = enc;
        this.cmd = cmd;
        this.width = width;
        this.height = height;
        this.colorFormat = colorFormat;
        this.depthFormat = depthFormat;
        this.views = new HashMap<>();
        this.samplers = new HashMap<>();
        this.uniforms = new HashMap<>();
        this.viewLabels = new HashMap<>();
        this.scissorW = width;
        this.scissorH = height;
    }

    /**
     * Passe logique fusionnee dans la meme instance VkRenderPass : herite l'etat lie (pipeline,
     * descriptor set, buffers vertex/index) qui persiste dans le command buffer, et remet le scissor
     * plein cadre (etat dynamique) si necessaire.
     */
    BlazePass(VkBlazeEncoder enc, VkCommandBuffer cmd, int width, int height,
            int colorFormat, int depthFormat, BlazePass inherit) {
        this.enc = enc;
        this.cmd = cmd;
        this.width = width;
        this.height = height;
        this.colorFormat = colorFormat;
        this.depthFormat = depthFormat;
        this.views = inherit.views;
        this.samplers = inherit.samplers;
        this.uniforms = inherit.uniforms;
        this.viewLabels = inherit.viewLabels;
        this.pipeline = inherit.pipeline;
        this.set = inherit.set;
        this.bound = inherit.bound;
        this.dirty = inherit.dirty;
        this.lastVertex = inherit.lastVertex;
        this.lastIndex = inherit.lastIndex;
        this.indexBytes = inherit.indexBytes;
        this.lastTexture = inherit.lastTexture;
        this.vertexBound = inherit.vertexBound;
        this.vertexSlot = inherit.vertexSlot;
        this.vertexHandle = inherit.vertexHandle;
        this.vertexOffset = inherit.vertexOffset;
        this.indexBound = inherit.indexBound;
        this.indexHandle = inherit.indexHandle;
        this.indexOffset = inherit.indexOffset;
        this.indexVkType = inherit.indexVkType;
        boolean scissorWasFull = inherit.scissorX == 0 && inherit.scissorY == 0
                && inherit.scissorW == width && inherit.scissorH == height;
        this.scissorX = 0;
        this.scissorY = 0;
        this.scissorW = width;
        this.scissorH = height;
        if (!scissorWasFull) {
            applyScissor();
        }
    }

    private boolean usable() {
        return !closed && !Blaze.failed();
    }

    /** Marque la VkRenderPass terminee ; renvoie false si elle l'etait deja (double fin interdite). */
    boolean markEnded() {
        if (ended) {
            return false;
        }
        ended = true;
        return true;
    }

    boolean isEnded() {
        return ended;
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("render pass Blaze3D déjà fermée");
        }
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
    }

    @Override
    public void popDebugGroup() {
    }

    @Override
    public void setPipeline(RenderPipeline renderPipeline) {
        if (!usable()) {
            return;
        }
        try {
            pipelineStep(renderPipeline);
        } catch (Throwable error) {
            Blaze.fail(error);
        }
    }

    private void pipelineStep(RenderPipeline renderPipeline) {
        BlazePipelines.Pipeline next = BlazePipelines.pipeline(enc.context(),
                enc.currentRenderPassHandle(), colorFormat, depthFormat, renderPipeline);
        if (next == pipeline) {
            return;
        }
        pipeline = next;
        set = NO_RESET_SETS ? enc.descriptorSet(pipeline) : 0L;
        dirty = true;
        bound = false;
        if (Blaze.traceEnabled()) {
            Blaze.trace("pipeline lie " + renderPipeline.getLocation());
        }
        if (GTRACE && targetLabel != null && (targetLabel.contains("UI items atlas")
                || String.valueOf(renderPipeline.getLocation()).contains("glint")
                || String.valueOf(renderPipeline.getLocation()).contains("item_entity"))) {
            LOG.info("Blaze3D gtr: pipe " + renderPipeline.getLocation() + " target " + targetLabel
                    + " depthTest " + pipeline.source().getDepthTestFunction() + " write " + pipeline.source().isWriteDepth()
                    + " blend " + pipeline.source().getBlendFunction().orElse(null) + " cull " + pipeline.source().isCull()
                    + " scissor " + scissorX + "," + scissorY + " " + scissorW + "x" + scissorH);
        }
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        try (MemoryStack stack = stackPush()) {
            VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
            viewport.get(0).x(0f).y(0f).width(width).height(height).minDepth(0f).maxDepth(1f);
            vkCmdSetViewport(cmd, 0, viewport);
            VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
            rect.get(0).offset(o -> o.x(scissorX).y(scissorY))
                    .extent(e -> e.width(scissorW).height(scissorH));
            vkCmdSetScissor(cmd, 0, rect);
        }
    }


    @Override
    public void bindTexture(String name, GpuTextureView texture, GpuSampler sampler) {
        long pT = System.nanoTime();
        bindTexture0(name, texture, sampler);
        VkBlazeEncoder.Prof.bindNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.bindN++;
    }

    private void bindTexture0(String name, GpuTextureView texture, GpuSampler sampler) {
        if (!usable()) {
            return;
        }
        if (!(texture instanceof BlazeTextures.BlazeTextureView view)
                || !(sampler instanceof BlazeSampler blaze)) {
            Blaze.fail(new IllegalStateException("texture ou sampler etranger au backend Vulkan"));
            return;
        }
        Long prevView = views.put(name, view.view);
        Long prevSampler = samplers.put(name, blaze.handle);
        if (prevView == null || prevView != view.view || prevSampler == null || prevSampler != blaze.handle) {
            dirty = true;
        }
        if (DUMP_ON) {
            lastTexture = view.texture.getLabel() + " " + view.texture.getWidth(0) + "x" + view.texture.getHeight(0)
                    + " sampler(maxLod=" + blaze.getMaxLod() + " min=" + blaze.getMinFilter() + ")";
        }
        if ("Sampler0".equals(name)) {
            if (DUMP_ON) {
                viewLabels.put(name, lastTexture + " mips=" + view.texture.getMipLevels());
            }
            if (view.texture.getLabel() != null && view.texture.getLabel().contains("UI items atlas")) {
                atlasTexture = view.texture;
                if (DUMP_ATLAS) {
                    String lbl = view.texture.getLabel() + " " + view.texture.getWidth(0) + "x"
                            + view.texture.getHeight(0) + "@" + view.texture.image;
                    if (!lbl.equals(lastAtlasLabel)) {
                        lastAtlasLabel = lbl;
                        wantAtlasDump = true;
                    }
                }
            }
        }
        if (Blaze.traceEnabled() && view.texture.getLabel() != null
                && view.texture.getLabel().contains("default") && bindTexTrace++ < 20) {
            Blaze.trace("bindTexture " + name + " view " + view.view + " tex " + view.texture.getLabel()
                    + " sampler " + blaze.handle + " pipeline " + (pipeline == null ? "?"
                    : pipeline.source().getLocation()) + " pass " + width + "x" + height);
        }
        if (Blaze.traceEnabled() && !"Sampler0".equals(name) && bindOtherTrace++ < 60) {
            Blaze.trace("bindTexture " + name + " <- " + view.texture.getLabel() + " fmt "
                    + view.texture.getFormat() + " " + view.texture.getWidth(0) + "x"
                    + view.texture.getHeight(0) + " pipeline " + (pipeline == null ? "?"
                    : pipeline.source().getLocation()));
        }
    }

    @Override
    public void setUniform(String name, GpuBuffer buffer) {
        setUniform(name, buffer.slice(0L, buffer.size()));
    }

    @Override
    public void setUniform(String name, GpuBufferSlice slice) {
        long pT = System.nanoTime();
        setUniform0(name, slice);
        VkBlazeEncoder.Prof.setUniNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.setUniN++;
    }

    private void setUniform0(String name, GpuBufferSlice slice) {
        if (!usable()) {
            return;
        }
        if (!(slice.buffer() instanceof BlazeResources.BlazeBuffer buffer)) {
            Blaze.fail(new IllegalStateException("uniform etranger au backend Vulkan"));
            return;
        }
        long[] slot = uniforms.get(name);
        if (slot == null) {
            slot = new long[6];
            uniforms.put(name, slot);
        }
        boolean changed = true;
        if (pipeline != null && pipeline.texelBinding(name) >= 0) {
            changed = slot[0] != buffer.buffer || slot[1] != slice.offset() || slot[2] != slice.length();
            slot[0] = buffer.buffer;
            slot[1] = slice.offset();
            slot[2] = slice.length();
        } else if (enc.cpuWritten(buffer)) {
            long gen = buffer.cpuGeneration;
            long off = slice.offset();
            long len = slice.length();
            if (slot[3] == gen && slot[4] == off && slot[5] == len) {
                changed = false;
            } else {
                enc.snapshotUniformInto(buffer, off, len, slot);
                slot[3] = gen;
                slot[4] = off;
                slot[5] = len;
            }
        } else {
            // ecrit via l'arene de staging (copie GPU ordonnee dans le CB) ou inchange : liaison directe, zero copie
            changed = slot[0] != buffer.buffer || slot[1] != slice.offset() || slot[2] != slice.length();
            slot[0] = buffer.buffer;
            slot[1] = slice.offset();
            slot[2] = slice.length();
        }
        if (DUMP_ON) {
            if (name.equals("Projection")) {
                projDump = readFloats(buffer, slice.offset(), slice.length(), 20);
            } else if (name.equals("DynamicTransforms")) {
                dynDump = readFloats(buffer, slice.offset(), slice.length(), 40);
            } else if (name.equals("Fog")) {
                fogDump = readFloats(buffer, slice.offset(), slice.length(), 12);
            } else if (name.equals("Lighting")) {
                lightDump = readFloats(buffer, slice.offset(), slice.length(), 8);
            } else if (name.equals("Globals")) {
                globalsDump = readFloats(buffer, slice.offset(), slice.length(), 12);
            }
            dumpUbo(name, buffer, slice.offset(), slice.length());
        }
        if (changed) {
            dirty = true;
        }
    }

    private float[] projDump;
    private float[] dynDump;
    private float[] fogDump;
    private float[] lightDump;
    private float[] globalsDump;
    private static final String PIPE_DUMP = System.getenv("XALVULKAN_BLAZE_DUMPPIPE");
    private static final boolean NO_LINES = System.getenv("XALVULKAN_BLAZE_NOLINES") != null;
    /** Dumps/verifications couteuses (lecture des uniformes, locSeq) : uniquement si un diagnostic est demande. */
    private static final boolean DUMP_ON = PIPE_DUMP != null || QUAD_TRACE || Blaze.traceEnabled();
    private static final boolean DETAIL = DUMP_ON || NO_LINES;
    private int pipeDumpCount;

    private static float[] readFloats(BlazeResources.BlazeBuffer buffer, long offset, long length, int count) {
        if (buffer.view == null) {
            return null;
        }
        java.nio.ByteBuffer data = buffer.view.duplicate();
        data.order(java.nio.ByteOrder.nativeOrder());
        float[] out = new float[count];
        for (int i = 0; i < count && (i + 1) * 4 <= length && offset + (i + 1) * 4 <= data.capacity(); i++) {
            out[i] = data.getFloat((int) offset + i * 4);
        }
        return out;
    }

    private static String fmt(float[] values, int count) {
        if (values == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < count && i < values.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%.4f", values[i]));
        }
        return sb.append(']').toString();
    }

    private static final Map<String, Integer> DUMP_COUNTS = new HashMap<>();

    private static void dumpUbo(String name, BlazeResources.BlazeBuffer buffer, long offset, long length) {
        if (!Blaze.traceEnabled()) {
            return;
        }
        if (!name.equals("Projection") && !name.equals("DynamicTransforms")
                && !name.equals("SpriteAnimationInfo")) {
            return;
        }
        int dumpCount = DUMP_COUNTS.merge(name, 1, Integer::sum);
        if (dumpCount > 3 && (dumpCount <= 2500 || dumpCount % 50 != 0)) {
            return;
        }
        java.nio.ByteBuffer data = buffer.view.duplicate();
        data.order(java.nio.ByteOrder.nativeOrder());
        data.position((int) offset);
        StringBuilder sb = new StringBuilder("ubo#" + dumpCount + " " + name + " @" + offset + " len " + length + " :");
        for (int i = 0; i < 36 && (i + 1) * 4 <= length && data.remaining() >= 4; i++) {
            sb.append(' ').append(String.format("%.4f", data.getFloat()));
        }
        Blaze.trace(sb.toString());
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        if (!usable() || NO_SCISSOR) {
            return;
        }
        if (TRACE_ON && scissorTrace++ < 12) {
            Blaze.trace("scissor " + x + " " + y + " " + width + " " + height);
        }
        scissorX = Math.max(0, x);
        scissorY = Math.max(0, y);
        scissorW = Math.max(0, Math.min(width, this.width - scissorX));
        scissorH = Math.max(0, Math.min(height, this.height - scissorY));
        if (GTRACE && targetLabel != null && targetLabel.contains("UI items atlas")) {
            LOG.info("Blaze3D gtr: scissor " + x + "," + y + " " + width + "x" + height + " -> vk "
                    + scissorX + "," + scissorY + " " + scissorW + "x" + scissorH + " target " + targetLabel
                    + " pass " + this.width + "x" + this.height);
        }
        applyScissor();
    }

    @Override
    public void disableScissor() {
        if (!usable()) {
            return;
        }
        scissorX = 0;
        scissorY = 0;
        scissorW = width;
        scissorH = height;
        applyScissor();
    }

    private void applyScissor() {
        try (MemoryStack stack = stackPush()) {
            VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
            rect.get(0).offset(o -> o.x(scissorX).y(scissorY))
                    .extent(e -> e.width(scissorW).height(scissorH));
            vkCmdSetScissor(cmd, 0, rect);
        }
    }

    @Override
    public void setVertexBuffer(int slot, GpuBuffer buffer) {
        long pT = System.nanoTime();
        setVertexBuffer0(slot, buffer);
        VkBlazeEncoder.Prof.vbindNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.vbindN++;
    }

    private void setVertexBuffer0(int slot, GpuBuffer buffer) {
        if (!usable()) {
            return;
        }
        if (!(buffer instanceof BlazeResources.BlazeBuffer blaze)) {
            Blaze.fail(new IllegalStateException("buffer etranger au backend Vulkan"));
            return;
        }
        long bT0 = BIND_TIME ? System.nanoTime() : 0L;
        lastVertex = blaze;
        if (blaze.size() <= 524288 && (blaze.everMapped || blaze.cpuGeneration > 0L)) {
            enc.shadowNow(blaze);
        }
        long handle = enc.shadowHandle(blaze);
        long offset = enc.shadowOffset(blaze);
        long bT1 = BIND_TIME ? System.nanoTime() : 0L;
        if (vertexBound && vertexSlot == slot && vertexHandle == handle && vertexOffset == offset) {
            return;
        }
        vertexBound = true;
        vertexSlot = slot;
        vertexHandle = handle;
        vertexOffset = offset;
        org.lwjgl.system.MemoryUtil.memPutLong(BIND_RAW, handle);
        org.lwjgl.system.MemoryUtil.memPutLong(BIND_RAW_OFFSETS, offset);
        nvkCmdBindVertexBuffers(cmd, slot, 1, BIND_RAW, BIND_RAW_OFFSETS);
        if (BIND_TIME) {
            long bT2 = System.nanoTime();
            VkBlazeEncoder.Prof.vbindPreNs += bT1 - bT0;
            VkBlazeEncoder.Prof.vbindNativeNs += bT2 - bT1;
            VkBlazeEncoder.Prof.vbindDiagN++;
        }
        if (TRACE_ON && bindTrace++ < 6) {
            Blaze.trace("bind vertex slot " + slot + " stride-size " + blaze.size());
        }
        if (TRACE_ON && vdump++ < 3) {
            StringBuilder sb = new StringBuilder("vbuf " + blaze.size() + " :");
            java.nio.ByteBuffer data = blaze.view.duplicate();
            for (int i = 0; i < 32 && i < data.capacity(); i++) {
                sb.append(' ').append(String.format("%02x", data.get(i) & 0xFF));
            }
            Blaze.trace(sb.toString());
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, VertexFormat.IndexType type) {
        long pT = System.nanoTime();
        setIndexBuffer0(buffer, type);
        VkBlazeEncoder.Prof.vbindNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.vbindN++;
    }

    private void setIndexBuffer0(GpuBuffer buffer, VertexFormat.IndexType type) {
        if (!usable()) {
            return;
        }
        if (!(buffer instanceof BlazeResources.BlazeBuffer blaze)) {
            Blaze.fail(new IllegalStateException("buffer etranger au backend Vulkan"));
            return;
        }
        if (blaze.size() <= 524288 && (blaze.everMapped || blaze.cpuGeneration > 0L)) {
            enc.shadowNow(blaze);
        }
        long handle = enc.shadowHandle(blaze);
        long offset = enc.shadowOffset(blaze);
        int vkType = BlazeState.indexType(type.bytes);
        lastIndex = blaze;
        indexBytes = type.bytes;
        if (indexBound && indexHandle == handle && indexOffset == offset && indexVkType == vkType) {
            return;
        }
        indexBound = true;
        indexHandle = handle;
        indexOffset = offset;
        indexVkType = vkType;
        vkCmdBindIndexBuffer(cmd, handle, offset, vkType);
        if (TRACE_ON && bindTrace++ < 6) {
            Blaze.trace("bind index bytes " + type.bytes + " size " + blaze.size());
        }
    }

    private final long[] setArray = new long[1];
    private static final boolean NO_RESET_SETS = System.getenv("XALVULKAN_BLAZE_NORESETSETS") != null;
    private static final boolean NO_DESC_SET = System.getenv("XALVULKAN_BLAZE_NODESCSET") != null;
    private boolean flush() {
        if (pipeline == null) {
            return false;
        }
        try {
            if (dirty) {
                if (!NO_RESET_SETS) {
                    set = enc.cachedSet(pipeline, views, samplers, uniforms);
                } else {
                    enc.updateDescriptors(pipeline, set, views, samplers, uniforms);
                }
                dirty = false;
                bound = false;
            }
            if (!bound) {
                if (!NO_DESC_SET) {
                    int[] dyn = enc.dynamicOffsets(pipeline, uniforms);
                    VkBlazeEncoder.perfBinds++;
                    setArray[0] = set;
                    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout(), 0,
                            setArray, dyn);
                }
                bound = true;
            }
            return true;
        } catch (Throwable error) {
            Blaze.fail(error);
            return false;
        }
    }

    @Override
    public void drawIndexed(int baseVertex, int firstIndex, int indexCount, int instanceCount) { VkBlazeEncoder.perfDraws++;
        long pT = System.nanoTime();
        drawIndexed0(baseVertex, firstIndex, indexCount, instanceCount);
        VkBlazeEncoder.Prof.drawNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.drawN++;
    }

    private void drawIndexed0(int baseVertex, int firstIndex, int indexCount, int instanceCount) {
        if (!usable()) {
            return;
        }
        if (!flush() || NO_DRAW) {
            return;
        }
        if (Blaze.traceEnabled()) {
            Blaze.trace("drawIndexed " + indexCount + " instances " + instanceCount);
        }
        String locSeq = DETAIL ? BlazePipelines.location(pipeline) : "";
        if (Blaze.traceEnabled() && locSeq.contains("gui_textured")) {
            String key = String.valueOf(viewLabels.get("Sampler0"));
            if (guiSpriteLabels.add(key) && guiSpriteLabels.size() <= 16) {
                Blaze.trace("gui_textured tex0=" + key + " n=" + indexCount + " target=" + targetLabel
                        + " pass " + width + "x" + height + " tex=" + lastTexture);
            }
        }
        if (NO_LINES && locSeq.contains("/lines")) {
            return;
        }
        if (QUAD_TRACE && menuSeqOn) {
            String key = locSeq + "|" + lastTexture;
            int seen = seqCounts.merge(key, 1, Integer::sum);
            if (seen <= 6) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(
                            System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                            "SEQ " + locSeq + " n=" + indexCount + " tex=" + lastTexture
                                    + " target=" + targetLabel + " pass=" + width + "x" + height
                                    + " views=" + views.keySet() + " uniforms=" + uniforms.keySet()
                                    + System.lineSeparator(),
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                } catch (Exception ignored) {
                }
            }
        }
        if (QUAD_TRACE && locSeq.contains("gui_textured")) {
            menuSeqOn = true;
        }
        if (QUAD_TRACE && lastVertex != null && lastIndex != null
                && "minecraft:pipeline/gui_text".equals(String.valueOf(pipeline.source().getLocation()))) {
            int seq = guiTextSeq++;
            if (seq < 2 || (seq >= 400 && seq < 404)) {
            java.nio.ByteBuffer vd = lastVertex.view.duplicate();
            vd.order(java.nio.ByteOrder.nativeOrder());
            java.nio.ByteBuffer id = lastIndex.view.duplicate();
            id.order(java.nio.ByteOrder.nativeOrder());
            StringBuilder sb = new StringBuilder("quad gui_text target=" + targetLabel + " tex " + lastTexture
                    + " tex0=" + viewLabels
                    + " pass " + width + "x" + height
                    + " n=" + indexCount + " bindings=" + pipeline.bindings()
                    + " views=" + views.keySet() + " samplers=" + samplers.keySet()
                    + " fmt=" + pipeline.source().getVertexFormat().getElements()
                    + " :");
            for (int k = 0; k < Math.min(3, indexCount); k++) {
                int idx = indexBytes == 2 ? (id.getShort(firstIndex * 2 + k * 2) & 0xFFFF)
                        : id.getInt(firstIndex * 4 + k * 4);
                int v = (idx + baseVertex) * 28;
                if (v + 28 > vd.capacity()) {
                    sb.append(" [hors ").append(v).append('/').append(vd.capacity()).append(']');
                    continue;
                }
                sb.append(String.format(" [i%d p(%.0f,%.0f,%.2f) col=%02x%02x%02x%02x uv(%.4f,%.4f) uv2(%d,%d)]",
                        idx, vd.getFloat(v), vd.getFloat(v + 4), vd.getFloat(v + 8),
                        vd.get(v + 12) & 0xFF, vd.get(v + 13) & 0xFF, vd.get(v + 14) & 0xFF, vd.get(v + 15) & 0xFF,
                        vd.getFloat(v + 16), vd.getFloat(v + 20),
                        vd.getShort(v + 24) & 0xFFFF, vd.getShort(v + 26) & 0xFFFF));
            }
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                        sb + System.lineSeparator()
                                + "   PROJ " + fmt(projDump, 16)
                                + " MV " + fmt(dynDump, 16)
                                + " FOG " + fmt(fogDump, 10)
                                + " MOD " + fmt(dynDump != null && dynDump.length >= 20 ? java.util.Arrays.copyOfRange(dynDump, 16, 20) : null, 4)
                                + System.lineSeparator(),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
            }
        }
        if (QUAD_TRACE && lastVertex != null && lastIndex != null && guiDump < 10
                && String.valueOf(pipeline.source().getLocation()).contains("gui_textured")) {
            guiDump++;
            java.nio.ByteBuffer vd = lastVertex.view.duplicate();
            vd.order(java.nio.ByteOrder.nativeOrder());
            java.nio.ByteBuffer id = lastIndex.view.duplicate();
            id.order(java.nio.ByteOrder.nativeOrder());
            StringBuilder sb = new StringBuilder("quad gui_textured tex " + lastTexture + " pass " + width + "x"
                    + height + " n=" + indexCount + " names="
                    + pipeline.source().getVertexFormat().getElementAttributeNames()
                    + " bv=" + baseVertex + " fi=" + firstIndex + " :");
            for (int k = 0; k < Math.min(6, indexCount); k++) {
                int idx = indexBytes == 2 ? (id.getShort(firstIndex * 2 + k * 2) & 0xFFFF)
                        : id.getInt(firstIndex * 4 + k * 4);
                int v = (idx + baseVertex) * 24;
                if (v + 24 > vd.capacity()) {
                    sb.append(" [hors]");
                    continue;
                }
                StringBuilder hex = new StringBuilder();
                for (int i = 20; i < 24; i++) {
                    hex.append(String.format("%02x", vd.get(v + i) & 0xFF));
                }
                sb.append(String.format(" [i%d p(%.0f,%.0f) uv(%.4f,%.4f) col4=%s]",
                        idx, vd.getFloat(v), vd.getFloat(v + 4),
                        vd.getFloat(v + 12), vd.getFloat(v + 16), hex));
            }
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                        "QUADGUI " + sb + System.lineSeparator()
                                + "   MAT proj=" + fmt(projDump, 16)
                                + " mv=" + fmt(dynDump, 16)
                                + " mod=" + fmt(dynDump != null && dynDump.length >= 20
                                        ? java.util.Arrays.copyOfRange(dynDump, 16, 20) : null, 4)
                                + System.lineSeparator(),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
        }
        if (PIPE_DUMP != null && lastVertex != null && matchesPipeDump(locSeq)) {
            Integer seen = pipeDumpSeen.get(locSeq);
            if (seen == null || seen < 3) {
                pipeDumpSeen.put(locSeq, (seen == null ? 0 : seen) + 1);
                dumpPipe(locSeq, baseVertex, firstIndex, indexCount);
            }
        }
        if (PIPE_DUMP != null && lastVertex != null && targetLabel != null
                && targetLabel.contains("UI items atlas")) {
            String key = "atlas:" + locSeq;
            Integer seen = pipeDumpSeen.get(key);
            if (seen == null || seen < 60) {
                pipeDumpSeen.put(key, (seen == null ? 0 : seen) + 1);
                dumpPipe(locSeq, baseVertex, firstIndex, indexCount);
            }
        }
        if (PIPE_DUMP != null && lastVertex != null && locSeq.contains("gui_textured")
                && String.valueOf(viewLabels.get("Sampler0")).contains("UI items atlas")) {
            Integer seen = pipeDumpSeen.get("guisprite");
            if (seen == null || seen < 200) {
                pipeDumpSeen.put("guisprite", (seen == null ? 0 : seen) + 1);
                dumpPipe(locSeq, baseVertex, firstIndex, indexCount);
            }
            if (DUMP_ATLAS) {
                wantAtlasDump = true;
            }
        }
        vkCmdDrawIndexed(cmd, indexCount, Math.max(1, instanceCount), firstIndex, baseVertex, 0);
    }

    private static final Map<String, Integer> pipeDumpSeen = new HashMap<>();
    private static final java.util.Set<String> guiSpriteLabels = new java.util.HashSet<>();
    private static final boolean DUMP_ATLAS = System.getenv("XALVULKAN_BLAZE_DUMPATLAS") != null;
    static volatile boolean wantAtlasDump;

    static boolean dumpPeriodic() {
        return DUMP_ATLAS;
    }
    static volatile BlazeTextures.BlazeTexture atlasTexture;
    private static String lastAtlasLabel;

    private boolean matchesPipeDump(String locSeq) {
        for (String part : PIPE_DUMP.split(",")) {
            if (!part.isBlank() && locSeq.contains(part.trim())) {
                return true;
            }
        }
        return false;
    }

    /** Dump cible (XALVULKAN_BLAZE_DUMPPIPE=lines,item_entity) : vertices, UV2, lumiere, matrices, samplers. */
    private void dumpPipe(String locSeq, int baseVertex, int firstIndex, int indexCount) {
        try {
            java.nio.ByteBuffer vdBase = lastVertex == null ? null : lastVertex.view;
            boolean shadowed = false;
            if (lastVertex != null && enc.shadowValid(lastVertex)) {
                java.nio.ByteBuffer sv = enc.vertexShadowView(lastVertex);
                if (sv != null) {
                    java.nio.ByteBuffer dup = sv.duplicate();
                    int off = (int) enc.shadowOffset(lastVertex);
                    int size = (int) Math.max(1L, Math.min(lastVertex.size(), dup.capacity() - off));
                    dup.position(off);
                    dup.limit(off + size);
                    vdBase = dup.slice();
                    shadowed = true;
                }
            }
            java.nio.ByteBuffer idBase = lastIndex == null ? null : lastIndex.view;
            boolean idxShadowed = false;
            if (lastIndex != null && enc.shadowValid(lastIndex)) {
                java.nio.ByteBuffer sv = enc.vertexShadowView(lastIndex);
                if (sv != null) {
                    java.nio.ByteBuffer dup = sv.duplicate();
                    int off = (int) enc.shadowOffset(lastIndex);
                    int size = (int) Math.max(1L, Math.min(lastIndex.size(), dup.capacity() - off));
                    dup.position(off);
                    dup.limit(off + size);
                    idBase = dup.slice();
                    idxShadowed = true;
                }
            }
            StringBuilder sb = new StringBuilder("PIPEDUMP " + locSeq + " target=" + targetLabel
                    + " scissor " + scissorX + "," + scissorY + " " + scissorW + "x" + scissorH
                    + " pass " + width + "x" + height
                    + " topo " + BlazeState.primitiveTopology(pipeline.source().getVertexFormatMode().name())
                    + " n=" + indexCount + " fi=" + firstIndex + " bv=" + baseVertex
                    + " views=" + views.keySet() + " uniforms=" + uniforms.keySet()
                    + " stride=" + pipeline.source().getVertexFormat().getVertexSize()
                    + " elements=" + pipeline.source().getVertexFormat().getElementAttributeNames()
                    + " tex0=" + viewLabels.get("Sampler0"));
            sb.append(System.lineSeparator()).append("   LIGHT " + fmt(lightDump, 8)
                    + " PROJ " + fmt(projDump, 16) + " MV " + fmt(dynDump, 16)
                    + " MOD " + fmt(dynDump != null && dynDump.length >= 20
                            ? java.util.Arrays.copyOfRange(dynDump, 16, 20) : null, 4)
                    + " FOG " + fmt(fogDump, 10));
            var src = pipeline.source();
            sb.append(System.lineSeparator()).append("   STATES depthTest=" + src.getDepthTestFunction()
                    + " writeDepth=" + src.isWriteDepth() + " wantsDepth=" + src.wantsDepthTexture()
                    + " blend=" + src.getBlendFunction().orElse(null) + " cull=" + src.isCull()
                    + " shadow=" + shadowed + " indexShadow=" + idxShadowed);
            sb.append(System.lineSeparator()).append("   GLOBALS " + fmt(globalsDump, 12)
                    + " attribs " + pipeline.source().getVertexFormat().getElements());
            if (lastIndex != null) {
                java.nio.ByteBuffer id = idBase.duplicate();
                id.order(java.nio.ByteOrder.nativeOrder());
                java.nio.ByteBuffer vd = vdBase.duplicate();
                vd.order(java.nio.ByteOrder.nativeOrder());
                int stride = Math.max(1, pipeline.source().getVertexFormat().getVertexSize());
                for (int k = 0; k < Math.min(8, indexCount); k++) {
                    int idx = indexBytes == 2 ? (id.getShort(firstIndex * 2 + k * 2) & 0xFFFF)
                            : id.getInt(firstIndex * 4 + k * 4);
                    int v = (idx + baseVertex) * stride;
                    if (v + 12 > vd.capacity()) {
                        sb.append(System.lineSeparator()).append("   v[" + k + "] idx " + idx
                                + " hors buffer (" + v + "/" + vd.capacity() + ")");
                        continue;
                    }
                    StringBuilder raw = new StringBuilder();
                    for (int o = 12; o < Math.min(stride, 24); o++) {
                        raw.append(String.format("%02x ", vd.get(v + o) & 0xFF));
                    }
                    sb.append(System.lineSeparator()).append(String.format(
                            "   v[%d] idx %d pos(%.3f, %.3f, %.3f) buf %d raw=",
                            k, idx, vd.getFloat(v), vd.getFloat(v + 4), vd.getFloat(v + 8), vd.capacity()))
                            .append(raw);
                }
            }
            if (lastIndex != null) {
                java.nio.ByteBuffer id = idBase.duplicate();
                id.order(java.nio.ByteOrder.nativeOrder());
                java.nio.ByteBuffer vd = vdBase.duplicate();
                vd.order(java.nio.ByteOrder.nativeOrder());
                int stride = Math.max(1, pipeline.source().getVertexFormat().getVertexSize());
                int idxMax = -1;
                float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
                float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
                java.util.TreeSet<Integer> outOfRange = new java.util.TreeSet<>();
                for (int k = 0; k < indexCount; k++) {
                    int idx = indexBytes == 2 ? (id.getShort(firstIndex * 2 + k * 2) & 0xFFFF)
                            : id.getInt(firstIndex * 4 + k * 4);
                    idxMax = Math.max(idxMax, idx);
                    int v = (idx + baseVertex) * stride;
                    if (v + 12 > vd.capacity()) {
                        outOfRange.add(idx);
                        continue;
                    }
                    float x = vd.getFloat(v), y = vd.getFloat(v + 4), z = vd.getFloat(v + 8);
                    minX = Math.min(minX, x); minY = Math.min(minY, y); minZ = Math.min(minZ, z);
                    maxX = Math.max(maxX, x); maxY = Math.max(maxY, y); maxZ = Math.max(maxZ, z);
                    if (Math.abs(x) > 64f || Math.abs(y) > 64f || Math.abs(z) > 64f
                            || Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z)) {
                        outOfRange.add(idx);
                    }
                }
                sb.append(System.lineSeparator()).append(String.format(
                        "   EXTREMES x[%.2f..%.2f] y[%.2f..%.2f] z[%.2f..%.2f] idxMax=%d vertices=%d horsGamme=%s",
                        minX, maxX, minY, maxY, minZ, maxZ, idxMax,
                        vd.capacity() / stride, outOfRange));
            }
            if (lastIndex != null && indexCount <= 300) {
                java.nio.ByteBuffer idl = idBase.duplicate();
                idl.order(java.nio.ByteOrder.nativeOrder());
                StringBuilder list = new StringBuilder();
                for (int k = 0; k < indexCount; k++) {
                    int idx = indexBytes == 2 ? (idl.getShort(firstIndex * 2 + k * 2) & 0xFFFF)
                            : idl.getInt(firstIndex * 4 + k * 4);
                    list.append(idx);
                    if (k + 1 < indexCount) {
                        list.append(',');
                    }
                }
                sb.append(System.lineSeparator()).append("   INDICES " + list);
            }
            if (lastIndex != null && lastVertex != null && indexCount <= 600 && indexCount % 6 == 0
                    && pipeline.source().getVertexFormat().getVertexSize() == 24) {
                java.nio.ByteBuffer qv = vdBase.duplicate();
                qv.order(java.nio.ByteOrder.nativeOrder());
                StringBuilder qs = new StringBuilder("   QUADS");
                for (int q = 0; q < indexCount / 6; q++) {
                    int v = (baseVertex + q * 4) * 24;
                    if (v + 24 > qv.capacity()) {
                        break;
                    }
                    qs.append(String.format(" [%d pos(%.0f,%.0f) uv(%.4f,%.4f)]", q,
                            qv.getFloat(v), qv.getFloat(v + 4), qv.getFloat(v + 12), qv.getFloat(v + 16)));
                }
                sb.append(System.lineSeparator()).append(qs);
            }
            java.nio.file.Files.writeString(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                    sb + System.lineSeparator(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void draw(int firstVertex, int vertexCount) {
        long pT = System.nanoTime();
        draw0(firstVertex, vertexCount);
        VkBlazeEncoder.Prof.drawNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.drawN++;
    }

    private void draw0(int firstVertex, int vertexCount) {
        if (!usable()) {
            return;
        }
        if (NO_SPRITE_BLIT && String.valueOf(pipeline == null ? "" : pipeline.source().getLocation())
                .contains("animate_sprite")) {
            return;
        }
        if (!flush() || NO_DRAW) {
            return;
        }
        if (TRACE_ON && drawTrace++ < 8) {
            Blaze.trace("draw " + vertexCount + " first " + firstVertex);
        }
        if (QUAD_TRACE) {
            String key = "D|" + pipeline.source().getLocation() + "|" + lastTexture;
            int seen = seqCounts.merge(key, 1, Integer::sum);
            if (seen <= 2) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(
                            System.getProperty("java.io.tmpdir"), "xal-quads.txt"),
                            "SEQDRAW " + pipeline.source().getLocation() + " n=" + vertexCount
                                    + " tex=" + lastTexture + " target=" + targetLabel
                                    + " pass=" + width + "x" + height
                                    + " views=" + views.keySet() + " uniforms=" + uniforms.keySet()
                                    + System.lineSeparator(),
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                } catch (Exception ignored) {
                }
            }
        }
        vkCmdDraw(cmd, vertexCount, 1, firstVertex, 0);
    }

    @Override
    public <T> void drawMultipleIndexed(Collection<Draw<T>> draws, GpuBuffer indexBuffer,
            VertexFormat.IndexType indexType, Collection<String> dynamicUniforms, T extra) {
        long pT = System.nanoTime();
        drawMultipleIndexed0(draws, indexBuffer, indexType, dynamicUniforms, extra);
        VkBlazeEncoder.Prof.drawNs += System.nanoTime() - pT;
        VkBlazeEncoder.Prof.drawN++;
    }

    private <T> void drawMultipleIndexed0(Collection<Draw<T>> draws, GpuBuffer indexBuffer,
            VertexFormat.IndexType indexType, Collection<String> dynamicUniforms, T extra) {
        if (!usable()) {
            return;
        }
        for (Draw<T> draw : draws) {
            GpuBuffer indices = draw.indexBuffer() != null ? draw.indexBuffer() : indexBuffer;
            VertexFormat.IndexType type = draw.indexType() != null ? draw.indexType() : indexType;
            setIndexBuffer(indices, type);
            setVertexBuffer(draw.slot(), draw.vertexBuffer());
            if (draw.uniformUploaderConsumer() != null) {
                draw.uniformUploaderConsumer().accept(extra, this::setUniform);
            }
            if (!flush() || NO_DRAW) {
                return;
            }
            vkCmdDrawIndexed(cmd, draw.indexCount(), 1, draw.firstIndex(), 0, 0);
            enc.countDraw();
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            enc.closePassDeferred(this);
            enc.passDone();
        } finally {
            enc.unlockFrame();
        }
    }
}
