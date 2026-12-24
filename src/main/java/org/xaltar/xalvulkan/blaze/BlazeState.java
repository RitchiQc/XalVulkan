package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;

import java.util.ArrayList;
import java.util.List;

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
    public static final int BUFFER_INDIRECT = 512;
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
        if ((usage & BUFFER_INDIRECT) != 0) bits |= VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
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

    public static int blendFactor(String factor) {
        return switch (factor) {
            case "ZERO" -> VK_BLEND_FACTOR_ZERO;
            case "ONE" -> VK_BLEND_FACTOR_ONE;
            case "SRC_COLOR" -> VK_BLEND_FACTOR_SRC_COLOR;
            case "ONE_MINUS_SRC_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case "SRC_ALPHA" -> VK_BLEND_FACTOR_SRC_ALPHA;
            case "ONE_MINUS_SRC_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case "SRC_ALPHA_SATURATE" -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            case "DST_COLOR" -> VK_BLEND_FACTOR_DST_COLOR;
            case "ONE_MINUS_DST_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case "DST_ALPHA" -> VK_BLEND_FACTOR_DST_ALPHA;
            case "ONE_MINUS_DST_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case "CONSTANT_COLOR" -> VK_BLEND_FACTOR_CONSTANT_COLOR;
            case "ONE_MINUS_CONSTANT_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
            case "CONSTANT_ALPHA" -> VK_BLEND_FACTOR_CONSTANT_ALPHA;
            case "ONE_MINUS_CONSTANT_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_ALPHA;
            default -> throw new IllegalArgumentException("blend inconnu : " + factor);
        };
    }

    public static int addressMode(String mode) {
        return "REPEAT".equals(mode)
                ? VK_SAMPLER_ADDRESS_MODE_REPEAT : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    }

    public static int filter(String mode) {
        return "LINEAR".equals(mode) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    }

    /** Attributs d'un {@link VertexFormat} dans l'ordre des éléments (localisation = index). */
    public static List<VertexInput> vertexInputs(VertexFormat format) {
        List<VertexInput> inputs = new ArrayList<>();
        List<VertexFormatElement> elements = format.getElements();
        for (int index = 0; index < elements.size(); index++) {
            VertexFormatElement element = elements.get(index);
            if (element == VertexFormatElement.LINE_WIDTH) {
                continue;
            }
            inputs.add(new VertexInput(index, elementFormat(element), format.getOffset(element)));
        }
        return inputs;
    }

    static int elementFormat(VertexFormatElement element) {
        int count = Math.max(1, Math.min(4, element.count()));
        return switch (element.type()) {
            case FLOAT -> switch (count) {
                case 1 -> VK_FORMAT_R32_SFLOAT;
                case 2 -> VK_FORMAT_R32G32_SFLOAT;
                case 3 -> VK_FORMAT_R32G32B32_SFLOAT;
                default -> VK_FORMAT_R32G32B32A32_SFLOAT;
            };
            case UBYTE -> switch (count) {
                case 1 -> VK_FORMAT_R8_UNORM;
                case 2 -> VK_FORMAT_R8G8_UNORM;
                case 3 -> VK_FORMAT_R8G8B8_UNORM;
                default -> VK_FORMAT_R8G8B8A8_UNORM;
            };
            case BYTE -> switch (count) {
                case 1 -> VK_FORMAT_R8_SNORM;
                case 2 -> VK_FORMAT_R8G8_SNORM;
                case 3 -> VK_FORMAT_R8G8B8_SNORM;
                default -> VK_FORMAT_R8G8B8A8_SNORM;
            };
            case USHORT -> switch (count) {
                case 1 -> VK_FORMAT_R16_UINT;
                case 2 -> VK_FORMAT_R16G16_UINT;
                case 3 -> VK_FORMAT_R16G16B16_UINT;
                default -> VK_FORMAT_R16G16B16A16_UINT;
            };
            case SHORT -> switch (count) {
                case 1 -> VK_FORMAT_R16_SINT;
                case 2 -> VK_FORMAT_R16G16_SINT;
                case 3 -> VK_FORMAT_R16G16B16_SINT;
                default -> VK_FORMAT_R16G16B16A16_SINT;
            };
            case UINT -> switch (count) {
                case 1 -> VK_FORMAT_R32_UINT;
                case 2 -> VK_FORMAT_R32G32_UINT;
                case 3 -> VK_FORMAT_R32G32B32_UINT;
                default -> VK_FORMAT_R32G32B32A32_UINT;
            };
            case INT -> switch (count) {
                case 1 -> VK_FORMAT_R32_SINT;
                case 2 -> VK_FORMAT_R32G32_SINT;
                case 3 -> VK_FORMAT_R32G32B32_SINT;
                default -> VK_FORMAT_R32G32B32A32_SINT;
            };
        };
    }
}
