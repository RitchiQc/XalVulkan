package org.xaltar.xalvulkan.nativevk;

import java.util.Objects;

/** Clé immuable d'état fixe pour le cache de pipelines Vulkan (PSO) du backend natif. */
public record PipelineKey(
        String program,
        Topology topology,
        Cull cull,
        Blend blend,
        boolean depthTest,
        boolean depthWrite,
        int colorFormat,
        int depthFormat,
        int vertexLayout,
        int samples) {

    public enum Topology {
        TRIANGLES,
        LINES,
        POINTS
    }

    public enum Cull {
        NONE,
        BACK,
        FRONT
    }

    public enum Blend {
        NONE,
        ALPHA
    }

    public PipelineKey {
        Objects.requireNonNull(program, "program");
        Objects.requireNonNull(topology, "topology");
        Objects.requireNonNull(cull, "cull");
        Objects.requireNonNull(blend, "blend");
        if (samples <= 0) {
            throw new IllegalArgumentException("samples invalide : " + samples);
        }
    }

    /** Pipeline par défaut pour une cible couleur donnée (triangle list, sans état). */
    public static PipelineKey standard(String program, int colorFormat, int depthFormat) {
        return new PipelineKey(program, Topology.TRIANGLES, Cull.NONE, Blend.NONE,
                false, false, colorFormat, depthFormat, 0, 1);
    }

    public PipelineKey withBlend(Blend value) {
        return new PipelineKey(program, topology, cull, value, depthTest, depthWrite,
                colorFormat, depthFormat, vertexLayout, samples);
    }

    public PipelineKey withDepth(boolean test, boolean write) {
        return new PipelineKey(program, topology, cull, blend, test, write,
                colorFormat, depthFormat, vertexLayout, samples);
    }

    public PipelineKey withCull(Cull value) {
        return new PipelineKey(program, topology, value, blend, depthTest, depthWrite,
                colorFormat, depthFormat, vertexLayout, samples);
    }

    public PipelineKey withTopology(Topology value) {
        return new PipelineKey(program, value, cull, blend, depthTest, depthWrite,
                colorFormat, depthFormat, vertexLayout, samples);
    }

    public PipelineKey withVertexLayout(int value) {
        return new PipelineKey(program, topology, cull, blend, depthTest, depthWrite,
                colorFormat, depthFormat, value, samples);
    }

    public PipelineKey withSamples(int value) {
        return new PipelineKey(program, topology, cull, blend, depthTest, depthWrite,
                colorFormat, depthFormat, vertexLayout, value);
    }

    /** Identité stable de la clé (hash de cache disque / map). */
    public String cacheKey() {
        return program + '|' + topology + '|' + cull + '|' + blend + '|' + depthTest + '|' + depthWrite
                + '|' + colorFormat + '|' + depthFormat + '|' + vertexLayout + '|' + samples;
    }
}
