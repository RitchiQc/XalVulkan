package org.xaltar.xalvulkan.sodium;

import com.mojang.blaze3d.buffers.GpuBuffer;
import net.caffeinemc.mods.sodium.client.gl.array.GlVertexArray;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferMapFlags;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferMapping;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferStorageFlags;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferTarget;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferUsage;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlImmutableBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlMutableBuffer;
import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.DrawCommandList;
import net.caffeinemc.mods.sodium.client.gl.sync.GlFence;
import net.caffeinemc.mods.sodium.client.gl.tessellation.GlPrimitiveType;
import net.caffeinemc.mods.sodium.client.gl.tessellation.GlTessellation;
import net.caffeinemc.mods.sodium.client.gl.tessellation.TessellationBinding;
import net.caffeinemc.mods.sodium.client.gl.util.EnumBitField;
import org.lwjgl.system.MemoryUtil;
import org.xaltar.xalvulkan.blaze.BlazeState;
import org.xaltar.xalvulkan.blaze.BlazeVulkanBridge;

import java.nio.ByteBuffer;

/** CommandList de Sodium sur les buffers Vulkan de XalVulkan : aucune allocation ni upload GL. */
public final class SodiumVkCommandList implements CommandList {
    public static final SodiumVkCommandList INSTANCE = new SodiumVkCommandList();

    private static final int USAGE = BlazeState.BUFFER_VERTEX | BlazeState.BUFFER_INDEX
            | BlazeState.BUFFER_UNIFORM | BlazeState.BUFFER_COPY_DST | BlazeState.BUFFER_COPY_SRC
            | BlazeState.BUFFER_MAP_WRITE;

    private SodiumVkCommandList() {
    }

    public static GpuBuffer buffer(GlBuffer buffer) {
        return buffer == null ? null : ((SodiumVkBuffer) buffer).xalvulkan$buffer();
    }

    private static void release(GlBuffer buffer) {
        GpuBuffer old = buffer(buffer);
        if (old != null) {
            old.close();
            ((SodiumVkBuffer) buffer).xalvulkan$buffer(null);
        }
    }

    private static void write(GlBuffer buffer, long offset, ByteBuffer data) {
        GpuBuffer gpu = buffer(buffer);
        ByteBuffer view = gpu == null ? null : BlazeVulkanBridge.mappedView(gpu);
        if (view == null || data == null) {
            return;
        }
        int available = Math.max(0, view.capacity() - (int) offset);
        int length = Math.min(data.remaining(), available);
        if (length <= 0) {
            return;
        }
        if (data.isDirect()) {
            ByteBuffer src = data.duplicate();
            src.limit(src.position() + length);
            MemoryUtil.memCopy(MemoryUtil.memAddress(src), MemoryUtil.memAddress(view, (int) offset),
                    length);
        } else {
            ByteBuffer dst = view.duplicate();
            dst.position((int) offset);
            ByteBuffer src = data.duplicate();
            src.limit(src.position() + length);
            dst.put(src);
        }
    }

    @Override
    public GlMutableBuffer createMutableBuffer() {
        return new GlMutableBuffer();
    }

    @Override
    public GlImmutableBuffer createImmutableBuffer(long bufferSize, EnumBitField<GlBufferStorageFlags> flags) {
        GlImmutableBuffer buffer = new GlImmutableBuffer(flags);
        if (bufferSize > 0L) {
            ((SodiumVkBuffer) buffer).xalvulkan$buffer(
                    BlazeVulkanBridge.createBuffer("Sodium", bufferSize, USAGE, false));
        }
        return buffer;
    }

    @Override
    public void allocateStorage(GlMutableBuffer buffer, long bufferSize, GlBufferUsage usage) {
        GpuBuffer current = buffer(buffer);
        if (bufferSize <= 0L) {
            release(buffer);
        } else if (current == null || current.size() < bufferSize) {
            release(buffer);
            boolean geometry = usage == GlBufferUsage.STATIC_DRAW;
            ((SodiumVkBuffer) buffer).xalvulkan$buffer(
                    BlazeVulkanBridge.createBuffer("Sodium", bufferSize, USAGE, geometry));
        }
        buffer.setSize(bufferSize);
    }

    @Override
    public void uploadData(GlMutableBuffer buffer, ByteBuffer data, GlBufferUsage usage) {
        allocateStorage(buffer, data.remaining(), usage);
        write(buffer, 0L, data);
    }

    @Override
    public void uploadDataToOffset(GlMutableBuffer buffer, int offset, long pointer, int size) {
        GpuBuffer gpu = buffer(buffer);
        ByteBuffer view = gpu == null ? null : BlazeVulkanBridge.mappedView(gpu);
        if (view == null || pointer == 0L || size <= 0 || offset < 0
                || offset + size > view.capacity()) {
            return;
        }
        MemoryUtil.memCopy(pointer, MemoryUtil.memAddress(view, offset), size);
    }

    @Override
    public void copyBufferSubData(GlBuffer src, GlBuffer dst, long readOffset, long writeOffset, long bytes) {
        copyCalls++;
        copyBytes += bytes;
        GpuBuffer source = buffer(src);
        GpuBuffer target = buffer(dst);
        ByteBuffer sv = source == null ? null : BlazeVulkanBridge.mappedView(source);
        ByteBuffer dv = target == null ? null : BlazeVulkanBridge.mappedView(target);
        if (sv == null || dv == null || bytes <= 0L || readOffset < 0L || writeOffset < 0L
                || readOffset + bytes > sv.capacity() || writeOffset + bytes > dv.capacity()) {
            copyDropped++;
            BlazeVulkanBridge.uplog("copy DROP dstSize=" + (dv == null ? "null" : String.valueOf(dv.capacity()))
                    + " write=" + writeOffset + " bytes=" + bytes
                    + " sv=" + (sv == null ? "null" : String.valueOf(sv.capacity()))
                    + " read=" + readOffset);
            return;
        }
        if (BlazeVulkanBridge.copyBuffer(source, readOffset, target, writeOffset, bytes)) {
            copyStage++;
            BlazeVulkanBridge.uplog("copy STAGE dstSize=" + dv.capacity() + " write=" + writeOffset
                    + " bytes=" + bytes + " serial=" + BlazeVulkanBridge.frameSerial()
                    + " slot=" + BlazeVulkanBridge.activeSlot());
            return;
        }
        copyFallback++;
        BlazeVulkanBridge.uplog("copy FALLBACK dstSize=" + dv.capacity() + " write=" + writeOffset
                + " bytes=" + bytes + " serial=" + BlazeVulkanBridge.frameSerial()
                + " slot=" + BlazeVulkanBridge.activeSlot());
        BlazeVulkanBridge.awaitUploadSafety();
        MemoryUtil.memCopy(MemoryUtil.memAddress(sv, (int) readOffset),
                MemoryUtil.memAddress(dv, (int) writeOffset), bytes);
    }

    /** Statistiques de copies Sodium (diagnostic ghost blocks, lues par xal-perf). */
    public static long copyCalls, copyStage, copyFallback, copyDropped, copyBytes;

    public static String copyCounters() {
        return copyStage + "/" + copyFallback + "/" + copyDropped + "x" + copyCalls
                + "b" + (copyBytes >> 20);
    }

    @Override
    public void deleteBuffer(GlBuffer buffer) {
        release(buffer);
        buffer.invalidateHandle();
    }

    @Override
    public GlBufferMapping mapBuffer(GlBuffer buffer, long offset, long length, EnumBitField<GlBufferMapFlags> flags) {
        ByteBuffer base = BlazeVulkanBridge.mappedView(buffer(buffer));
        if (base == null) {
            throw glOnly();
        }
        int start = (int) offset;
        int end = (int) Math.min(base.capacity(), offset + length);
        if (start < 0 || end < start) {
            throw new IllegalArgumentException("Sodium/XalVulkan : mapping hors buffer");
        }
        ByteBuffer view = base.duplicate();
        view.position(start);
        view.limit(end);
        // duplicate()/slice() repassent en BIG_ENDIAN : les indices u32/u16 doivent rester en ordre natif.
        ByteBuffer slice = view.slice().order(java.nio.ByteOrder.nativeOrder());
        GlBufferMapping mapping = new GlBufferMapping(buffer, slice);
        buffer.setActiveMapping(mapping);
        return mapping;
    }

    @Override
    public void unmap(GlBufferMapping map) {
        if (map == null) {
            return;
        }
        GlBuffer buffer = map.getBufferObject();
        if (buffer.getActiveMapping() == map) {
            buffer.setActiveMapping(null);
        }
        map.dispose();
    }

    @Override
    public void flushMappedRange(GlBufferMapping map, int offset, int length) {
    }

    @Override
    public void flush() {
    }

    @Override
    public GlTessellation createTessellation(GlPrimitiveType primitiveType, TessellationBinding[] bindings) {
        throw glOnly();
    }

    @Override
    public void deleteTessellation(GlTessellation tessellation) {
    }

    @Override
    public DrawCommandList beginTessellating(GlTessellation tessellation) {
        throw glOnly();
    }

    @Override
    public void bindVertexArray(GlVertexArray array) {
        throw glOnly();
    }

    @Override
    public void unbindVertexArray() {
        throw glOnly();
    }

    @Override
    public void deleteVertexArray(GlVertexArray vertexArray) {
        throw glOnly();
    }

    @Override
    public void bindBuffer(GlBufferTarget target, GlBuffer buffer) {
        throw glOnly();
    }

    @Override
    public GlFence createFence() {
        return new NoopFence();
    }

    private static UnsupportedOperationException glOnly() {
        return new UnsupportedOperationException("Appel OpenGL-only de Sodium atteint sur le backend Vulkan (module Sodium-Vulkan incomplet)");
    }

    /** Fence toujours signalee : nos uploads sont des copies CPU directes dans une memoire coherente. */
    private static final class NoopFence extends GlFence {
        NoopFence() {
            super(0L);
        }

        @Override
        public boolean isCompleted() {
            return true;
        }

        @Override
        public void sync() {
        }

        @Override
        public void sync(long timeout) {
        }

        @Override
        public void delete() {
        }
    }
}