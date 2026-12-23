package org.xaltar.xalvulkan.nativevk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_FRAGMENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_VERTEX_BIT;

class NativeFoundationTest {
    @Test
    void pipeline_keys_are_value_objects_with_a_stable_cache_id() {
        PipelineKey base = PipelineKey.standard("terrain", 44, 0);
        PipelineKey same = PipelineKey.standard("terrain", 44, 0);
        assertEquals(base, same);
        assertEquals(base.hashCode(), same.hashCode());
        assertEquals(base.cacheKey(), same.cacheKey());

        PipelineKey blended = base.withBlend(PipelineKey.Blend.ALPHA).withDepth(true, true);
        assertNotEquals(base, blended);
        assertNotEquals(base.cacheKey(), blended.cacheKey());
        assertEquals(PipelineKey.Blend.ALPHA, blended.blend());
        assertTrue(blended.depthTest());
        assertEquals(base, blended.withBlend(PipelineKey.Blend.NONE).withDepth(false, false));
    }

    @Test
    void glsl_version_is_rewritten_for_vulkan() {
        assertEquals("#version 450 core\nvoid main() {}",
                GlslToSpirv.normalizeVersion("#version 330 core\nvoid main() {}"));
        assertEquals("#version 450\nvoid main() {}",
                GlslToSpirv.normalizeVersion("#version 330\nvoid main() {}"));
        assertEquals("#version 450\nvoid main() {}",
                GlslToSpirv.normalizeVersion("void main() {}"));
        assertTrue(GlslToSpirv.normalizeVersion(null).startsWith("#version 450"));
    }

    @Test
    void glsl_stage_selection() {
        assertNotEquals(GlslToSpirv.stage(true), GlslToSpirv.stage(false));
    }

    @Test
    void glsl_compilation_is_cached_by_source() {
        java.util.concurrent.atomic.AtomicInteger compilations = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<byte[]> compiler = () -> {
            compilations.incrementAndGet();
            return new byte[] {1, 2, 3};
        };
        byte[] first = GlslToSpirv.memoize("test|cache|source", compiler);
        byte[] second = GlslToSpirv.memoize("test|cache|source", compiler);
        assertEquals(1, compilations.get());
        assertArrayEquals(first, second);
        assertFalse(first == second);
        first[0] = 9;
        assertEquals((byte) 1, GlslToSpirv.memoize("test|cache|source", compiler)[0]);
        assertEquals("cache.test.vert|v|src", GlslToSpirv.cacheKey("cache.test.vert", true, "src"));
        assertEquals("shader|f|src", GlslToSpirv.cacheKey("shader", false, "src"));
        assertThrows(IllegalStateException.class, () -> GlslToSpirv.memoize("test|cache|echec", () -> {
            throw new IllegalStateException("compilation impossible");
        }));
        assertEquals(1, compilations.get());
    }

    @Test
    void pipeline_cache_store_round_trips_artifacts(@TempDir Path directory) {
        PipelineCacheStore store = new PipelineCacheStore(directory);
        assertNull(store.get("terrain|triangles"));
        byte[] spirv = {0x03, 0x02, 0x23, 0x07, 0x00, 0x00, 0x01, 0x00};
        assertTrue(store.put("terrain|triangles", spirv));
        assertArrayEquals(spirv, store.get("terrain|triangles"));
        assertNull(store.get("autre|cle"));
        assertFalse(store.put("vide", null));
        assertNotEquals(PipelineCacheStore.hash("a"), PipelineCacheStore.hash("b"));
        assertEquals(PipelineCacheStore.hash("a"), PipelineCacheStore.hash("a"));
    }

    @Test
    void transient_arena_aligns_and_reports_overflow() {
        TransientArena arena = new TransientArena(1024);
        assertEquals(0, arena.allocate(16, 16));
        assertEquals(16, arena.allocate(4, 16));
        assertEquals(64, arena.allocate(256, 64));
        assertEquals(1024 - 320, arena.remaining());
        assertEquals(-1, arena.allocate(4096, 16));
        arena.reset();
        assertEquals(0, arena.allocate(1024, 1));
        assertEquals(-1, arena.allocate(1, 1));
    }

    @Test
    void textured_quad_vertices_and_checker_pattern() {
        assertEquals(96, NativeTexturedQuadPresenter.vertexBytes().length);
        byte[] pixels = NativeTexturedQuadPresenter.patternPixels(16);
        assertEquals(16 * 16 * 4, pixels.length);
        assertEquals((byte) 139, pixels[0]);
        assertEquals((byte) 92, pixels[1]);
        assertEquals((byte) 246, pixels[2]);
        assertEquals((byte) 255, pixels[3]);
        int darkBlock = (0 * 16 + 8) * 4;
        assertEquals((byte) 24, pixels[darkBlock]);
        assertEquals((byte) 34, pixels[darkBlock + 2]);
    }

    @Test
    void textured_quad_pattern_scrolls_in_cached_phases() {
        byte[] base = NativeTexturedQuadPresenter.patternPixels(16, 0);
        byte[] shifted = NativeTexturedQuadPresenter.patternPixels(16, 8);
        assertEquals(16 * 16 * 4, shifted.length);
        assertEquals((byte) 24, shifted[0]);
        assertEquals(base[8 * 4], shifted[0]);
        assertArrayEquals(base, NativeTexturedQuadPresenter.patternPixels(16, 16));
        assertArrayEquals(base, NativeTexturedQuadPresenter.patternPixels(16, -16));

        int size = NativeTexturedQuadPresenter.TEXTURE_SIZE;
        byte[] phase0 = NativeTexturedQuadPresenter.patternForPhase(0);
        assertEquals(size * size * 4, phase0.length);
        assertSame(phase0, NativeTexturedQuadPresenter.patternForPhase(NativeTexturedQuadPresenter.PATTERN_PHASES));
        assertSame(phase0, NativeTexturedQuadPresenter.patternForPhase(-NativeTexturedQuadPresenter.PATTERN_PHASES));
        assertEquals((byte) 139, phase0[0]);
        assertEquals((byte) 24, NativeTexturedQuadPresenter.patternForPhase(8)[0]);

        // Défilement cadencé sur le temps : 32 px/s, période 16 px → 1 px toutes les 31,25 ms.
        assertEquals(0, NativeTexturedQuadPresenter.patternPhase(0L));
        assertEquals(0, NativeTexturedQuadPresenter.patternPhase(31_000_000L));
        assertEquals(1, NativeTexturedQuadPresenter.patternPhase(31_250_000L));
        assertEquals(8, NativeTexturedQuadPresenter.patternPhase(250_000_000L));
        assertEquals(NativeTexturedQuadPresenter.PATTERN_PHASES - 1,
                NativeTexturedQuadPresenter.patternPhase(468_750_000L));
        assertEquals(0, NativeTexturedQuadPresenter.patternPhase(500_000_000L));
        assertEquals(0, NativeTexturedQuadPresenter.patternPhase(-1L));
    }

    @Test
    void quad_vertices_cover_both_row_orders() {
        java.nio.ByteBuffer topDown = java.nio.ByteBuffer.wrap(NativeTexturedQuadPresenter.vertexBytes(false))
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        java.nio.ByteBuffer bottomUp = java.nio.ByteBuffer.wrap(NativeTexturedQuadPresenter.vertexBytes(true))
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        assertEquals(96, bottomUp.capacity());
        // Sommet en NDC y = -1 = haut de l'écran en Vulkan : v = 1 pour une source glReadPixels.
        assertEquals(0.0f, topDown.getFloat(12), 0.0001f);
        assertEquals(1.0f, bottomUp.getFloat(12), 0.0001f);
        for (int vertex = 0; vertex < 6; vertex++) {
            int base = vertex * 16;
            for (int offset = 0; offset < 12; offset++) {
                assertEquals(topDown.get(base + offset), bottomUp.get(base + offset));
            }
            assertEquals(1.0f - topDown.getFloat(base + 12), bottomUp.getFloat(base + 12), 0.0001f);
        }
        assertArrayEquals(NativeTexturedQuadPresenter.vertexBytes(), NativeTexturedQuadPresenter.vertexBytes(false));
    }

    @Test
    void descriptor_pool_sizes_follow_bindings() {
        List<NativeDescriptors.Binding> bindings = List.of(
                new NativeDescriptors.Binding(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_SHADER_STAGE_FRAGMENT_BIT),
                new NativeDescriptors.Binding(1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_SHADER_STAGE_FRAGMENT_BIT),
                new NativeDescriptors.Binding(2, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_SHADER_STAGE_VERTEX_BIT));
        Map<Integer, Integer> sizes = NativeDescriptors.poolSizes(bindings, 4);
        assertEquals(8, sizes.get(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER));
        assertEquals(4, sizes.get(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER));
        assertEquals(2, sizes.size());
        assertTrue(NativeDescriptors.poolSizes(List.of(), 2).isEmpty());
    }

    @Test
    void native_triangle_vertices_are_packed_little_endian() {
        byte[] bytes = NativeTrianglePresenter.vertexBytes();
        assertEquals(60, bytes.length);
        float first = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getFloat(0);
        assertEquals(-1.0f, first, 0.0001f);
    }

    @Test
    void memory_type_choice_respects_bits_and_flags() {
        int[] flags = {
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        };
        assertEquals(0, NativeResources.chooseMemoryType(flags, 0b11, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
        assertEquals(1, NativeResources.chooseMemoryType(flags, 0b11,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT));
        assertEquals(-1, NativeResources.chooseMemoryType(flags, 0b01, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT));
        assertEquals(-1, NativeResources.chooseMemoryType(flags, 0, 0));
        assertEquals(-1, NativeResources.chooseMemoryType(new int[0], 0b11, 0));
    }

    @Test
    void vertex_layouts_validate_stride_and_offsets() {
        VertexLayout block = new VertexLayout(24, List.of(
                new VertexLayout.Attribute(0, VertexLayout.Format.FLOAT3, 0),
                new VertexLayout.Attribute(1, VertexLayout.Format.UBYTE4_NORMALIZED, 12),
                new VertexLayout.Attribute(2, VertexLayout.Format.FLOAT2, 16)));
        assertFalse(block.isEmpty());
        assertEquals(4, VertexLayout.Format.UBYTE4_NORMALIZED.bytes());
        assertTrue(VertexLayout.empty().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new VertexLayout(8, List.of(
                new VertexLayout.Attribute(0, VertexLayout.Format.FLOAT4, 0))));
        assertThrows(IllegalArgumentException.class, () -> new VertexLayout(0, List.of(
                new VertexLayout.Attribute(0, VertexLayout.Format.FLOAT2, 0))));
        assertThrows(IllegalArgumentException.class, () -> new VertexLayout(16, List.of(
                new VertexLayout.Attribute(-1, VertexLayout.Format.FLOAT2, 0))));
    }

    @Test
    void coverage_journal_sorts_by_frequency() {
        GlCoverage coverage = new GlCoverage();
        coverage.record("glBindTexture");
        coverage.record("glBindTexture");
        coverage.record("glDrawElements");
        assertEquals(2, coverage.count("glBindTexture"));
        assertTrue(coverage.seen("glDrawElements"));
        assertFalse(coverage.seen("glClear"));
        assertEquals(List.of("glBindTexture=2", "glDrawElements=1"), coverage.snapshot());
        coverage.clear();
        assertTrue(coverage.snapshot().isEmpty());
        coverage.record(null);
        coverage.record("");
        assertTrue(coverage.snapshot().isEmpty());
    }
}
