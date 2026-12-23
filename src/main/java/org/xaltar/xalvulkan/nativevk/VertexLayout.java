package org.xaltar.xalvulkan.nativevk;

import java.util.List;

/** Flux de sommets (binding 0) : formats et décalages, sans dépendance Vulkan (testable). */
public record VertexLayout(int stride, List<Attribute> attributes) {
    public enum Format {
        FLOAT2(8),
        FLOAT3(12),
        FLOAT4(16),
        UBYTE4_NORMALIZED(4);

        private final int bytes;

        Format(int bytes) {
            this.bytes = bytes;
        }

        public int bytes() {
            return bytes;
        }
    }

    public record Attribute(int location, Format format, int offset) {
        public Attribute {
            if (location < 0 || offset < 0) {
                throw new IllegalArgumentException("attribut invalide : " + location + "@" + offset);
            }
            if (format == null) {
                throw new IllegalArgumentException("format d'attribut manquant");
            }
        }
    }

    public VertexLayout {
        attributes = List.copyOf(attributes);
        if (stride < 0) {
            throw new IllegalArgumentException("stride invalide : " + stride);
        }
        if (!attributes.isEmpty() && stride <= 0) {
            throw new IllegalArgumentException("stride obligatoire avec des attributs");
        }
        for (Attribute attribute : attributes) {
            if (attribute.offset() + attribute.format().bytes() > stride) {
                throw new IllegalArgumentException("attribut hors du stride : " + attribute);
            }
        }
    }

    public static VertexLayout empty() {
        return new VertexLayout(0, List.of());
    }

    public boolean isEmpty() {
        return attributes.isEmpty();
    }
}
