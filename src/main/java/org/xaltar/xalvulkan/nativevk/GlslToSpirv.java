package org.xaltar.xalvulkan.nativevk;

import org.lwjgl.util.shaderc.Shaderc;
import org.xaltar.xalvulkan.vk.ShaderCompiler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Traduction GLSL (OpenGL) → SPIR-V (Vulkan) pour le backend natif. */
public final class GlslToSpirv {
    /** Cache mémoire : les shaders d'un même source ne sont compilés qu'une fois (resize, recréations). */
    private static final Map<String, byte[]> SPIRV_CACHE = new ConcurrentHashMap<>();

    private GlslToSpirv() {
    }

    /**
     * Réécrit l'en-tête de version en {@code #version 450} (langage exigé par Vulkan)
     * en conservant le profil {@code core} éventuel et le reste du source.
     */
    public static String normalizeVersion(String source) {
        if (source == null) {
            return "#version 450\n";
        }
        String[] lines = source.split("\n", -1);
        int versionIndex = -1;
        for (int index = 0; index < lines.length; index++) {
            if (lines[index].trim().startsWith("#version")) {
                versionIndex = index;
                break;
            }
        }
        if (versionIndex < 0) {
            return "#version 450\n" + source;
        }
        boolean core = lines[versionIndex].contains("core");
        lines[versionIndex] = core ? "#version 450 core" : "#version 450";
        return String.join("\n", lines);
    }

    public static int stage(boolean vertex) {
        return vertex ? Shaderc.shaderc_glsl_vertex_shader : Shaderc.shaderc_glsl_fragment_shader;
    }

    /** Compile un shader GLSL d'OpenGL en SPIR-V utilisable par Vulkan (cache mémoire par source). */
    public static byte[] compile(String name, boolean vertex, String source) {
        String normalized = normalizeVersion(source);
        return memoize(cacheKey(name, vertex, normalized),
                () -> ShaderCompiler.compile(name, stage(vertex), normalized));
    }

    /** Clé de cache d'un shader : nom + étage + source normalisée. */
    static String cacheKey(String name, boolean vertex, String source) {
        return name + '|' + (vertex ? 'v' : 'f') + '|' + source;
    }

    /**
     * Mémoïse le résultat de {@code compiler} par clé (copies défensives : le cache n'est
     * jamais exposé mutable). Si la compilation échoue, rien n'est mis en cache.
     */
    static byte[] memoize(String key, java.util.function.Supplier<byte[]> compiler) {
        byte[] cached = SPIRV_CACHE.get(key);
        if (cached != null) {
            return cached.clone();
        }
        byte[] spirv = compiler.get();
        SPIRV_CACHE.put(key, spirv.clone());
        return spirv;
    }
}
