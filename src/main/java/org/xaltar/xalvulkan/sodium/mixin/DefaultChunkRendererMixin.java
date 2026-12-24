package org.xaltar.xalvulkan.sodium.mixin;

import com.mojang.blaze3d.textures.GpuSampler;
import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.xaltar.xalvulkan.blaze.SodiumVkTerrains;
import org.xaltar.xalvulkan.sodium.SodiumVk;

/** Le renderer de terrain de Sodium est remplace par le renderer Vulkan (module -Dxalvulkan.blaze.sodium). */
@Mixin(value = DefaultChunkRenderer.class, remap = false)
public abstract class DefaultChunkRendererMixin {
    @Shadow
    @Final
    private SharedQuadIndexBuffer sharedIndexBuffer;

    @Invoker("fillCommandBuffer")
    private static void xalvulkan$fillCommandBuffer(MultiDrawBatch batch, RenderRegion region,
            SectionRenderDataStorage storage, ChunkRenderList list, CameraTransform camera,
            TerrainRenderPass pass, boolean useBlockFaceCulling, boolean indexed) {
        throw new AssertionError();
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void xalvulkan$render(ChunkRenderMatrices matrices, CommandList commandList,
            ChunkRenderListIterable lists, TerrainRenderPass pass, CameraTransform camera,
            FogParameters fog, boolean indexed, GpuSampler sampler, CallbackInfo info) {
        if (SodiumVk.active()) {
            info.cancel();
            SodiumVkTerrains.render(matrices, commandList, lists, pass, camera, fog, indexed,
                    sampler, sharedIndexBuffer,
                    DefaultChunkRendererMixin::xalvulkan$fillCommandBuffer);
        }
    }
}
