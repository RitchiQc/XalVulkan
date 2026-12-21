package org.xaltar.xalvulkan.vk;

import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;

import java.nio.ByteBuffer;

/** Compile des sources GLSL en SPIR-V à l'exécution (via shaderc, embarqué par LWJGL). */
public final class ShaderCompiler {
    private ShaderCompiler() {
    }

    public static byte[] compile(String name, int kind, String source) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        if (compiler == MemoryUtil.NULL) {
            throw new IllegalStateException("shaderc indisponible (compilateur null)");
        }
        long options = Shaderc.shaderc_compile_options_initialize();
        long result = MemoryUtil.NULL;
        try {
            result = Shaderc.shaderc_compile_into_spv(compiler, source, kind, name, "main", options);
            if (result == MemoryUtil.NULL) {
                throw new IllegalStateException("shaderc n'a pas produit de résultat pour " + name);
            }
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("compilation de " + name + " échouée : "
                        + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
            byte[] spirv = new byte[bytes.remaining()];
            bytes.get(spirv);
            return spirv;
        } finally {
            if (result != MemoryUtil.NULL) {
                Shaderc.shaderc_result_release(result);
            }
            if (options != MemoryUtil.NULL) {
                Shaderc.shaderc_compile_options_release(options);
            }
            Shaderc.shaderc_compiler_release(compiler);
        }
    }
}
