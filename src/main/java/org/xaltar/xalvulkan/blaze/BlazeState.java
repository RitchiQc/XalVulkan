package org.xaltar.xalvulkan.blaze;

import static org.lwjgl.vulkan.VK10.*;

/** Tables de conversion pures Blaze3D → Vulkan (Phase 2, socle). Sans type Minecraft : noms d'énumération passés en texte, compatible 1.21.11 / 26.1, testable sans GPU. */
public final class BlazeState {
    private BlazeState() {
    }

    public record VertexInput(int location, int vkFormat, int offset) {
    }

    public static final int BUFFER_MAP_READ = 1;
    public static final int BUFFER_MAP_WRITE = 2;
    public static final int BUFFER_HINT_CLIENT_STORAGE = 4;
    public static final int BUFFER_COPY_DST = 8;
    public static final int BUFFER_COPY_SRC = 16;
    public static final int BUFFER_VERTEX = 32;
    public static final int BUFFER_INDEX = 64;
    public static final int BUFFER_UNIFORM = 128;
    public static final int BUFFER_UNIFORM_TEXEL = 256;
    public static final int TEXTURE_COPY_DST = 1;
    public static final int TEXTURE_COPY_SRC = 2;
    public static final int TEXTURE_BINDING = 4;
    public static final int TEXTURE_RENDER_ATTACHMENT = 8;

    public static int vkFormat(String format) {
        return switch (format) {
            case "RGBA8" -> VK_FORMAT_R8G8B8A8_UNORM;
            case "RED8" -> VK_FORMAT_R8_UNORM;
            case "RED8I" -> VK_FORMAT_R8_UINT;
            case "DEPTH32" -> VK_FORMAT_D32_SFLOAT;
            default -> throw new IllegalArgumentException("format inconnu : " + format);
        };
    }

    public static int imageUsage(int usage, boolean depthFormat) {
        int bits = 0;
        if ((usage & TEXTURE_COPY_DST) != 0) bits |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if ((usage & TEXTURE_COPY_SRC) != 0) bits |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        if ((usage & TEXTURE_BINDING) != 0) bits |= VK_IMAGE_USAGE_SAMPLED_BIT;
        if ((usage & TEXTURE_RENDER_ATTACHMENT) != 0) {
            bits |= depthFormat ? VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                    : VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
        }
        return bits;
    }

    public static int bufferUsage(int usage) {
        int bits = 0;
        if ((usage & BUFFER_VERTEX) != 0) bits |= VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
        if ((usage & BUFFER_INDEX) != 0) bits |= VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
        if ((usage & BUFFER_UNIFORM) != 0) bits |= VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        if ((usage & BUFFER_UNIFORM_TEXEL) != 0) bits |= VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT;
        if ((usage & (BUFFER_COPY_DST | BUFFER_MAP_WRITE | BUFFER_HINT_CLIENT_STORAGE)) != 0) {
            bits |= VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        }
        if ((usage & (BUFFER_COPY_SRC | BUFFER_MAP_READ)) != 0) {
            bits |= VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        }
        return bits == 0 ? VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT : bits;
    }

    public static int compareOp(String function) {
        return switch (function) {
            case "NO_DEPTH_TEST" -> VK_COMPARE_OP_ALWAYS;
            case "EQUAL_DEPTH_TEST" -> VK_COMPARE_OP_EQUAL;
            case "LEQUAL_DEPTH_TEST" -> VK_COMPARE_OP_LESS_OR_EQUAL;
            case "LESS_DEPTH_TEST" -> VK_COMPARE_OP_LESS;
            case "GREATER_DEPTH_TEST" -> VK_COMPARE_OP_GREATER;
            default -> throw new IllegalArgumentException("depth test inconnu : " + function);
        };
    }

    public static int cullMode(boolean cull) {
        return cull ? VK_CULL_MODE_BACK_BIT : VK_CULL_MODE_NONE;
    }

    public static int polygonMode(String mode, boolean wireframeSupported) {
        return "WIREFRAME".equals(mode) && wireframeSupported
                ? VK_POLYGON_MODE_LINE : VK_POLYGON_MODE_FILL;
    }

    public static int indexType(int bytesPerIndex) {
        return bytesPerIndex <= 2 ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32;
    }

    public static int primitiveTopology(String mode) {
        return switch (mode) {
            case "TRIANGLES", "QUADS" -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
            case "TRIANGLE_STRIP" -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
            case "TRIANGLE_FAN" -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN;
            case "LINES", "DEBUG_LINES" -> VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
            case "DEBUG_LINE_STRIP" -> VK_PRIMITIVE_TOPOLOGY_LINE_STRIP;
            case "POINTS" -> VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
            default -> throw new IllegalArgumentException("topologie inconnue : " + mode);
        };
    }

    public static int addressMode(String mode) {
        return "REPEAT".equals(mode)
                ? VK_SAMPLER_ADDRESS_MODE_REPEAT : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    }

    public static int filter(String mode) {
        return "LINEAR".equals(mode) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    }
}
