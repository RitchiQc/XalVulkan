package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.BufferedReader;
import java.util.Optional;

/**
 * Source de shaders Blaze3D lue directement dans les ressources du jeu : utilisée quand le
 * device Vulkan est installé après le chargement des shaders (le {@code ShaderSource} de
 * {@code RenderSystem.initRenderer} n'est alors plus accessible). Le prochain rechargement de
 * ressources fournira la source officielle via {@code precompilePipeline}.
 */
final class BlazeShaderSource implements ShaderSource {
    private final ResourceManager resources;

    BlazeShaderSource(ResourceManager resources) {
        this.resources = resources;
    }

    @Override
    public String get(Identifier id, ShaderType type) {
        Identifier file = type.idConverter().idToFile(id);
        Optional<Resource> resource = resources.getResource(file);
        if (resource.isEmpty()) {
            throw new IllegalStateException("shader introuvable : " + file);
        }
        try (BufferedReader reader = resource.get().openAsReader()) {
            StringBuilder text = new StringBuilder();
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) >= 0) {
                text.append(buffer, 0, read);
            }
            return text.toString();
        } catch (Exception error) {
            throw new IllegalStateException("lecture du shader " + file + " impossible", error);
        }
    }
}
