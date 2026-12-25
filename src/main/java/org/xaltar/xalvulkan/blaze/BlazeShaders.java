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
    private static final Pattern IO_DECL = Pattern.compile(
            "(?m)^([ \\t]*)((?:flat|smooth|noperspective)\\s+)?(in|out)\\s+(\\w+)\\s+(\\w+)\\s*;");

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
        return resolveImports(text, 0);
    }

    private static final Pattern IMPORT = Pattern.compile(
            "(?m)^[ \\t]*#moj_import[ \\t]+<([A-Za-z0-9_.-]+):([A-Za-z0-9_./-]+)>[ \\t]*");

    /** Remplace les {@code #moj_import <ns:chemin>} par le contenu de l'include (sans sa ligne #version). */
    static String resolveImports(String glsl, int depth) {
        if (depth > 4 || !glsl.contains("#moj_import")) {
            return glsl;
        }
        Matcher matcher = IMPORT.matcher(glsl);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            String included = include(matcher.group(1), matcher.group(2));
            matcher.appendReplacement(builder, Matcher.quoteReplacement(resolveImports(included, depth + 1)));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    private static String include(String namespace, String path) {
        try {
            net.minecraft.server.packs.resources.ResourceManager resources =
                    net.minecraft.client.Minecraft.getInstance().getResourceManager();
            if (resources == null) {
                return "";
            }
            net.minecraft.resources.Identifier file = net.minecraft.resources.Identifier
                    .fromNamespaceAndPath(namespace, "shaders/include/" + path);
            java.util.Optional<net.minecraft.server.packs.resources.Resource> resource =
                    resources.getResource(file);
            if (resource.isEmpty()) {
                return "";
            }
            StringBuilder text = new StringBuilder();
            try (java.io.BufferedReader reader = resource.get().openAsReader()) {
                char[] buffer = new char[4096];
                int read;
                while ((read = reader.read(buffer)) >= 0) {
                    text.append(buffer, 0, read);
                }
            }
            return text.toString().replaceAll("(?m)^[ \\t]*#version[^\\n]*\\n?", "");
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static final Pattern UNIFORM_BLOCK_NAME = Pattern.compile("\\buniform\\s+(\\w+)\\s*\\{");
    private static final Pattern TEXEL_LIGHTMAP =
            Pattern.compile("texelFetch\\(\\s*Sampler2\\s*,\\s*UV2\\s*/\\s*16\\s*,\\s*0\\s*\\)");

    /** Noms des blocs uniform declares dans un ou plusieurs shaders (ex : Globals). */
    static java.util.Set<String> uniformBlocks(String glsl) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        Matcher matcher = UNIFORM_BLOCK_NAME.matcher(glsl);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    /** Samplers declares dans les shaders (ex : Sampler1/Sampler2 de entity.vsh) : { type, nom }. */
    static java.util.List<String[]> uniformSamplers(String glsl) {
        java.util.List<String[]> names = new java.util.ArrayList<>();
        Matcher matcher = SIMPLE.matcher(glsl);
        while (matcher.find()) {
            String type = matcher.group(2);
            if (type.startsWith("sampler") || type.startsWith("isampler") || type.startsWith("usampler")) {
                names.add(new String[] {type, matcher.group(3)});
            }
        }
        return names;
    }

    static byte[] compile(String key, boolean vertex, String glsl,
            Map<String, Integer> bindings, Map<String, Integer> locations) {
        return compile(key, vertex, glsl, bindings, locations, "");
    }

    /** Compile avec les defines du RenderPipeline (ex : ALPHA_CUTOUT, EMISSIVE, APPLY_TEXTURE_MATRIX). */
    static byte[] compile(String key, boolean vertex, String glsl,
            Map<String, Integer> bindings, Map<String, Integer> locations, String defines) {
        String patched = patch(glsl, vertex, bindings, locations);
        if (defines != null && !defines.isEmpty()) {
            patched = injectDefines(patched, defines);
        }
        if (System.getenv("XALVULKAN_BLAZE_DUMPSHADERS") != null) {
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(
                        "xalvulkan-shader-" + key.replace(':', '_').replace('/', '_') + ".glsl"), patched);
            } catch (Throwable ignored) {
            }
        }
        return GlslToSpirv.compile(key, vertex, patched);
    }

    /** Insere les {@code #define} du pipeline juste apres la ligne {@code #version}. */
    private static String injectDefines(String glsl, String defines) {
        int index = glsl.indexOf('\n');
        if (glsl.startsWith("#version") && index >= 0) {
            return glsl.substring(0, index + 1) + defines + "\n" + glsl.substring(index + 1);
        }
        return defines + "\n" + glsl;
    }

    static String patch(String glsl, boolean vertex,
            Map<String, Integer> bindings, Map<String, Integer> locations) {
        String out = GlslToSpirv.normalizeVersion(glsl);
        out = out.replaceAll("\\bgl_VertexID\\b", "gl_VertexIndex");
        out = out.replaceAll("\\bgl_InstanceID\\b", "gl_InstanceIndex");
        out = out.replaceAll("\\bsampler\\b", "xalSampler");
        int nextIn = 0;
        if (vertex && locations != null && !locations.isEmpty()) {
            for (Map.Entry<String, Integer> entry : locations.entrySet()) {
                out = out.replaceAll(
                        "(?m)^([ \\t]*)in\\s+(\\w+)\\s+" + Pattern.quote(entry.getKey()) + "\\s*;",
                        "$1layout(location = " + entry.getValue() + ") in $2 " + entry.getKey() + ";");
                nextIn = Math.max(nextIn, entry.getValue() + 1);
            }
        }
        if (bindings != null && !bindings.isEmpty()) {
            out = rewriteBlocks(out, bindings);
            out = rewriteSimple(out, bindings);
        }
        boolean lineWidthAttr = out.contains("in float LineWidth;");
        if (lineWidthAttr) {
            out = out.replace("in float LineWidth;", "");
            out = out.replaceAll("\\bLineWidth\\b", "2.0");
        }
        out = assignStageLocations(out, vertex ? nextIn : 0, vertex ? null : locations);
        out = out.replaceAll("(?m)^([ \\t]*)const\\s+(\\w+)\\s*\\[\\s*\\]\\s+(\\w+)\\s*=",
                "$1$2[] $3 =");
        if (!vertex && System.getenv("XALVULKAN_BLAZE_NODISCARD") != null) {
            out = out.replace("if (color.a == 0.0)", "if (false)");
        }
        if (vertex && System.getenv("XALVULKAN_BLAZE_NOLIGHTMAP") != null) {
            out = TEXEL_LIGHTMAP.matcher(out).replaceAll("vec4(1.0)");
        }
        if (out.contains("vec2 lineOffset =")) {
            out = out.replaceAll("(?s)vec2 lineOffset = [^;]*;", "vec2 lineOffset = vec2(0.0);");
        }
        if (vertex && BlazeFeatures.zRemap && System.getenv("XALVULKAN_BLAZE_NOZREMAP") == null) {
            out = GL_POSITION.matcher(out).replaceAll(
                    "$1$2; gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5;");
        }
        return out;
    }

    /** Ajoute une location aux entrees/sorties d'etape non qualifiees (exigence SPIR-V). */
    private static final Pattern PATCHED_OUT = Pattern.compile(
            "(?m)^[ \\t]*layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*(?:(?:flat|smooth|noperspective)\\s+)?out\\s+\\w+\\s+(\\w+)\\s*;");

    /**
     * Locations des sorties du vertex APRES patch et defines (les branches #ifdef comptent comme dans
     * le shader patche), pour que le fragment retrouve chaque sortie par son nom.
     */
    static Map<String, Integer> patchedOutputLocations(String glsl, Map<String, Integer> bindings,
            Map<String, Integer> locations, String defines) {
        String patched = patch(glsl, true, bindings, locations);
        if (defines != null && !defines.isEmpty()) {
            patched = injectDefines(patched, defines);
        }
        Map<String, Integer> map = new java.util.LinkedHashMap<>();
        Matcher matcher = PATCHED_OUT.matcher(patched);
        while (matcher.find()) {
            map.putIfAbsent(matcher.group(2), Integer.parseInt(matcher.group(1)));
        }
        return map;
    }

    /** Locations des sorties d'un shader de sommets (ordre de declaration), pour le fragment. */
    static Map<String, Integer> outputLocations(String vertexSource) {
        Map<String, Integer> map = new java.util.LinkedHashMap<>();
        Matcher matcher = IO_DECL.matcher(vertexSource);
        int index = 0;
        while (matcher.find()) {
            if ("out".equals(matcher.group(3))) {
                map.putIfAbsent(matcher.group(5), index++);
            }
        }
        return map;
    }

    private static String assignStageLocations(String glsl, int firstInput, Map<String, Integer> namedInputs) {
        Matcher matcher = IO_DECL.matcher(glsl);
        StringBuilder builder = new StringBuilder();
        int inputs = firstInput;
        int outputs = 0;
        while (matcher.find()) {
            String indent = matcher.group(1);
            String quals = matcher.group(2) == null ? "" : matcher.group(2);
            String dir = matcher.group(3);
            String type = matcher.group(4);
            String name = matcher.group(5);
            int location;
            if ("in".equals(dir)) {
                Integer named = namedInputs == null ? null : namedInputs.get(name);
                if (named != null) {
                    location = named;
                } else {
                    location = namedInputs != null ? 64 + inputs++ : inputs++;
                }
            } else {
                location = outputs++;
            }
            matcher.appendReplacement(builder, Matcher.quoteReplacement(indent + "layout(location = "
                    + location + ") " + quals + dir + " " + type + " " + name + ";"));
        }
        matcher.appendTail(builder);
        return builder.toString();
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
