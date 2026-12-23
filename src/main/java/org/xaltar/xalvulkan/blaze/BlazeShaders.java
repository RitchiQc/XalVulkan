package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.shaders.ShaderSource;
import org.xaltar.xalvulkan.nativevk.GlslToSpirv;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Traduction des shaders Blaze3D (GLSL OpenGL) vers Vulkan : {@code layout(location = i)} sur
 * les entrées de sommets et {@code layout(set = 0, binding = n)} sur les samplers et blocs
 * d'uniformes déclarés par le {@code RenderPipeline}, puis compilation SPIR-V (shaderc).
 */
final class BlazeShaders {
    private static volatile ShaderSource source;
    private static final Pattern BLOCK = Pattern.compile(
            "(?s)(?:layout\\s*\\(([^)]*)\\)\\s*)?uniform\\s+(\\w+)(\\s*\\{.*?\\}\\s*(\\w*)\\s*;)");
    private static final Pattern SIMPLE = Pattern.compile(
            "(?m)^([ \\t]*)uniform\\s+(\\w+)\\s+(\\w+)\\s*;");
    private static final Pattern GL_POSITION = Pattern.compile("(?s)(gl_Position\\s*=)(.*?);");

    private BlazeShaders() {
    }

    static void source(ShaderSource provider) {
        if (provider != null) {
            source = provider;
        }
    }

    static ShaderSource source() {
        return source;
    }

    static String source(net.minecraft.resources.Identifier id, boolean vertex) {
        ShaderSource provider = source;
        if (provider == null) {
            throw new IllegalStateException("source de shaders Blaze3D indisponible");
        }
        String text = provider.get(id, vertex
                ? com.mojang.blaze3d.shaders.ShaderType.VERTEX
                : com.mojang.blaze3d.shaders.ShaderType.FRAGMENT);
        if (text == null) {
            throw new IllegalStateException("shader introuvable : " + id);
        }
        return text;
    }

    static byte[] compile(String key, boolean vertex, String glsl,
            Map<String, Integer> bindings, Map<String, Integer> locations) {
        return GlslToSpirv.compile(key, vertex, patch(glsl, vertex, bindings, locations));
    }

    static String patch(String glsl, boolean vertex,
            Map<String, Integer> bindings, Map<String, Integer> locations) {
        String out = GlslToSpirv.normalizeVersion(glsl);
        if (vertex && locations != null && !locations.isEmpty()) {
            for (Map.Entry<String, Integer> entry : locations.entrySet()) {
                out = out.replaceAll(
                        "(?m)^([ \\t]*)in\\s+(\\w+)\\s+" + Pattern.quote(entry.getKey()) + "\\s*;",
                        "$1layout(location = " + entry.getValue() + ") in $2 " + entry.getKey() + ";");
            }
        }
        if (bindings != null && !bindings.isEmpty()) {
            out = rewriteBlocks(out, bindings);
            out = rewriteSimple(out, bindings);
        }
        if (vertex && BlazeFeatures.zRemap) {
            out = GL_POSITION.matcher(out).replaceAll(
                    "$1$2; gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5;");
        }
        return out;
    }

    private static String rewriteBlocks(String glsl, Map<String, Integer> bindings) {
        Matcher matcher = BLOCK.matcher(glsl);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            String existing = matcher.group(1);
            String blockType = matcher.group(2);
            String instance = matcher.group(4);
            String name = instance == null || instance.isEmpty() ? blockType : instance;
            Integer binding = bindings.get(name);
            if (binding == null) {
                binding = bindings.get(blockType);
            }
            if (binding == null) {
                matcher.appendReplacement(builder, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            String layout = existing == null || existing.isBlank()
                    ? "std140, set = 0, binding = " + binding
                    : existing + ", set = 0, binding = " + binding;
            matcher.appendReplacement(builder, Matcher.quoteReplacement(
                    "layout(" + layout + ") uniform " + blockType + matcher.group(3)));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    private static String rewriteSimple(String glsl, Map<String, Integer> bindings) {
        Matcher matcher = SIMPLE.matcher(glsl);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            Integer binding = bindings.get(matcher.group(3));
            if (binding == null) {
                matcher.appendReplacement(builder, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            matcher.appendReplacement(builder, Matcher.quoteReplacement(matcher.group(1)
                    + "layout(set = 0, binding = " + binding + ") uniform " + matcher.group(2)
                    + " " + matcher.group(3) + ";"));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }
}
