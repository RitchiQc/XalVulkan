package org.xaltar.xalvulkan.blaze.mixin;

import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.xaltar.xalvulkan.blaze.Blaze;

/**
 * Installe le backend Vulkan Blaze3D a la fin de {@code RenderSystem.initRenderer}, donc avant
 * la creation de toute ressource GPU (UBO statiques, ShaderManager, MainTarget...).
 */
@Mixin(RenderSystem.class)
public abstract class RenderSystemInitMixin {
    @Shadow
    @Mutable
    private static GpuDevice DEVICE;

    @Inject(method = "initRenderer", at = @At("TAIL"))
    private static void xalvulkan$blazeInstall(long window, int debugLevel, boolean unusedA,
            ShaderSource source, boolean unusedB, CallbackInfo ci) {
        boolean installed = Blaze.beginInstall(source, DEVICE);
        Blaze.trace("initRenderer TAIL : beginInstall=" + installed + " device=" + DEVICE);
        if (installed) {
            DEVICE = Blaze.vkDevice();
            Blaze.afterInstall();
            Blaze.trace("initRenderer TAIL : DEVICE remplace par " + DEVICE);
        }
    }
}