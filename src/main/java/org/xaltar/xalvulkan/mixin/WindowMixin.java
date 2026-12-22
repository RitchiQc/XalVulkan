package org.xaltar.xalvulkan.mixin;

import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.xaltar.xalvulkan.XalVulkan;

/**
 * Render scale : quand l'upscale Vulkan est actif (XALVULKAN_SCALE < 1), la taille
 * logique du framebuffer OpenGL du jeu est réduite d'autant. Minecraft rend donc
 * moins de pixels (gain de FPS réel), XalVulkan lit cette frame réduite et
 * l'agrandit en Vulkan (EASU + RCAS).
 */
@Mixin(Window.class)
abstract class WindowMixin {
    @Inject(method = "getScreenWidth", at = @At("RETURN"), cancellable = true)
    private void xalvulkan$scaleWidth(CallbackInfoReturnable<Integer> info) {
        float scale = XalVulkan.framebufferScale();
        if (scale < 0.99f) {
            info.setReturnValue(Math.max(1, Math.round(info.getReturnValue() * scale)));
        }
    }

    @Inject(method = "getScreenHeight", at = @At("RETURN"), cancellable = true)
    private void xalvulkan$scaleHeight(CallbackInfoReturnable<Integer> info) {
        float scale = XalVulkan.framebufferScale();
        if (scale < 0.99f) {
            info.setReturnValue(Math.max(1, Math.round(info.getReturnValue() * scale)));
        }
    }
}
