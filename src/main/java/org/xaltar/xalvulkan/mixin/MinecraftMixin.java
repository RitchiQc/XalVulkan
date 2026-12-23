package org.xaltar.xalvulkan.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.xaltar.xalvulkan.BlazeBridge;
import org.xaltar.xalvulkan.XalVulkan;

/** Transmet le handle de la fenêtre GLFW à XalVulkan au premier tick du jeu. */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void xalvulkan$onTick(CallbackInfo info) {
        if (!XalVulkan.isTickHandled()) {
            Minecraft minecraft = (Minecraft) (Object) this;
            boolean vsync = minecraft.options.enableVsync().get();
            XalVulkan.onFirstTick(minecraft.getWindow().handle(), vsync);
            if (XalVulkan.consumeResizeRequest() || BlazeBridge.resizePending()) {
                // Render scale : le framebuffer principal est recréé à la taille réduite.
                //? if <26.1 {
                /*minecraft.resizeDisplay();
                *///?}
                //? if >=26.1 {
                minecraft.resizeGui();
                //?}
            }
        }
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void xalvulkan$blazeResize(CallbackInfo info) {
        if (BlazeBridge.resizePending()) {
            Minecraft minecraft = (Minecraft) (Object) this;
            //? if <26.1 {
            /*minecraft.resizeDisplay();
            *///?}
            //? if >=26.1 {
            minecraft.resizeGui();
            //?}
        }
    }
}
