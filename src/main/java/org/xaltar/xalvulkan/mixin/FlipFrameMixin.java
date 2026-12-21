package org.xaltar.xalvulkan.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.xaltar.xalvulkan.XalVulkan;

/**
 * Intercepte la fin de frame de Minecraft (`RenderSystem.flipFrame`) : quand
 * le rendu Vulkan est actif, la frame Vulkan est présentée à la place du flip
 * OpenGL. La signature de `flipFrame` diffère entre 1.21.11 et 26.1.
 */
@Mixin(RenderSystem.class)
public abstract class FlipFrameMixin {
    //? if <26.1 {
/*@Inject(method = "flipFrame", at = @At("HEAD"), cancellable = true)
private static void xalvulkan$flipFrame(com.mojang.blaze3d.platform.Window window, com.mojang.blaze3d.TracyFrameCapture capture, CallbackInfo info) {
    if (XalVulkan.presentFrame()) {
        info.cancel();
    }
}
*///?}
    //? if >=26.1 {
    @Inject(method = "flipFrame", at = @At("HEAD"), cancellable = true)
    private static void xalvulkan$flipFrame(com.mojang.blaze3d.TracyFrameCapture capture, CallbackInfo info) {
        if (XalVulkan.presentFrame()) {
            info.cancel();
        }
    }
    //?}
}
