package org.xaltar.xalvulkan.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.xaltar.xalvulkan.XalVulkan;

/** Transmet le handle de la fenêtre GLFW à XalVulkan au premier tick du jeu. */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void xalvulkan$onTick(CallbackInfo info) {
        if (!XalVulkan.isTickHandled()) {
            XalVulkan.onFirstTick(((Minecraft) (Object) this).getWindow().handle());
        }
    }
}
