package org.xaltar.xalvulkan.blaze;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.vulkan.VK10.*;

class BlazeStateTest {
    @Test
    void mapsTextureFormatsAndUsage() {
        assertEquals(VK_FORMAT_R8G8B8A8_UNORM, BlazeState.vkFormat("RGBA8"));
        assertEquals(VK_FORMAT_R8_UNORM, BlazeState.vkFormat("RED8"));
        assertEquals(VK_FORMAT_R8_UINT, BlazeState.vkFormat("RED8I"));
        assertEquals(VK_FORMAT_D32_SFLOAT, BlazeState.vkFormat("DEPTH32"));
        assertThrows(IllegalArgumentException.class, () -> BlazeState.vkFormat("INCONNU"));

        int color = BlazeState.imageUsage(BlazeState.TEXTURE_RENDER_ATTACHMENT
                | BlazeState.TEXTURE_BINDING | BlazeState.TEXTURE_COPY_DST, false);
        assertTrue((color & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) != 0);
        assertTrue((color & VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT) == 0);
        assertTrue((color & VK_IMAGE_USAGE_SAMPLED_BIT) != 0);
        assertTrue((color & VK_IMAGE_USAGE_TRANSFER_DST_BIT) != 0);

        int depth = BlazeState.imageUsage(BlazeState.TEXTURE_RENDER_ATTACHMENT, true);
        assertTrue((depth & VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT) != 0);
        assertTrue((depth & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) == 0);
    }

    @Test
    void mapsBufferUsage() {
        assertTrue((BlazeState.bufferUsage(BlazeState.BUFFER_VERTEX)
                & VK_BUFFER_USAGE_VERTEX_BUFFER_BIT) != 0);
        int uniform = BlazeState.bufferUsage(BlazeState.BUFFER_UNIFORM | BlazeState.BUFFER_MAP_WRITE);
        assertTrue((uniform & VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT) != 0);
        assertTrue((uniform & VK_BUFFER_USAGE_TRANSFER_DST_BIT) != 0);
        assertNotEquals(0, BlazeState.bufferUsage(0));
    }

    @Test
    void mapsFixedFunctionState() {
        assertEquals(VK_COMPARE_OP_LESS_OR_EQUAL, BlazeState.compareOp("LEQUAL_DEPTH_TEST"));
        assertEquals(VK_COMPARE_OP_ALWAYS, BlazeState.compareOp("NO_DEPTH_TEST"));
        assertEquals(VK_COMPARE_OP_GREATER, BlazeState.compareOp("GREATER_DEPTH_TEST"));
        assertThrows(IllegalArgumentException.class, () -> BlazeState.compareOp("X"));
        assertEquals(VK_CULL_MODE_BACK_BIT, BlazeState.cullMode(true));
        assertEquals(VK_CULL_MODE_NONE, BlazeState.cullMode(false));
        assertEquals(VK_POLYGON_MODE_LINE, BlazeState.polygonMode("WIREFRAME", true));
        assertEquals(VK_POLYGON_MODE_FILL, BlazeState.polygonMode("WIREFRAME", false));
        assertEquals(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, BlazeState.primitiveTopology("TRIANGLES"));
        assertEquals(VK_PRIMITIVE_TOPOLOGY_LINE_LIST, BlazeState.primitiveTopology("LINES"));
        assertEquals(VK_INDEX_TYPE_UINT16, BlazeState.indexType(2));
        assertEquals(VK_INDEX_TYPE_UINT32, BlazeState.indexType(4));
        assertEquals(VK_SAMPLER_ADDRESS_MODE_REPEAT, BlazeState.addressMode("REPEAT"));
        assertEquals(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, BlazeState.addressMode("CLAMP_TO_EDGE"));
        assertEquals(VK_FILTER_LINEAR, BlazeState.filter("LINEAR"));
        assertEquals(VK_FILTER_NEAREST, BlazeState.filter("NEAREST"));
    }
}
