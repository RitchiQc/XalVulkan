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
        if (gpu == null || data == null) {
            return;
        }
        ByteBuffer view = BlazeVulkanBridge.mappedView(gpu);
        if (view == null) {
            return;
        }
        ByteBuffer src = data.duplicate();
        int available = Math.max(0, view.capacity() - (int) offset);
        if (src.remaining() > available) {
            src.limit(src.position() + available);
        }
        view.position((int) offset);
        view.put(src);
        view.position(0);
    }

    @Override
    public GlMutableBuffer createMutableBuffer() {
        return new GlMutableBuffer();
    }

    @Override
    public GlImmutableBuffer createImmutableBuffer(long bufferSize, EnumBitField<GlBufferStorageFlags> flags) {
        throw glOnly();
    }

    @Override
    public void allocateStorage(GlMutableBuffer buffer, long bufferSize, GlBufferUsage usage) {
        release(buffer);
        if (bufferSize > 0L) {
            ((SodiumVkBuffer) buffer).xalvulkan$buffer(
                    BlazeVulkanBridge.createBuffer("Sodium", bufferSize, USAGE));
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
        write(buffer, offset, MemoryUtil.memByteBuffer(pointer, size));
    }

    @Override
    public void copyBufferSubData(GlBuffer src, GlBuffer dst, long readOffset, long writeOffset, long bytes) {
        GpuBuffer source = buffer(src);
        GpuBuffer target = buffer(dst);
        if (source == null || target == null) {
            return;
        }
        ByteBuffer sv = BlazeVulkanBridge.mappedView(source);
        ByteBuffer dv = BlazeVulkanBridge.mappedView(target);
        if (sv == null || dv == null) {
            return;
        }
        ByteBuffer copy = sv.duplicate();
        copy.position((int) readOffset);
        copy.limit((int) Math.min(sv.capacity(), readOffset + bytes));
        dv.position((int) writeOffset);
        dv.put(copy);
        dv.position(0);
    }

    @Override
    public void deleteBuffer(GlBuffer buffer) {
        release(buffer);
        buffer.invalidateHandle();
    }

    @Override
    public GlBufferMapping mapBuffer(GlBuffer buffer, long offset, long length, EnumBitField<GlBufferMapFlags> flags) {
        if (offset != 0L || flags.contains(GlBufferMapFlags.READ)) {
            throw new UnsupportedOperationException("Sodium/XalVulkan : seul le mapping d ecriture complet est supporte");
        }
        GlBufferMapping mapping = new GlBufferMapping(buffer, MemoryUtil.memAlloc((int) length));
        buffer.setActiveMapping(mapping);
        return mapping;
    }

    @Override
    public void unmap(GlBufferMapping map) {
        ByteBuffer data = map.getMemoryBuffer();
        GlBuffer buffer = map.getBufferObject();
        try {
            write(buffer, 0L, data);
        } finally {
            MemoryUtil.memFree(data);
            buffer.setActiveMapping(null);
            map.dispose();
        }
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