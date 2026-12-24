package org.xaltar.xalvulkan.sodium.mixin;

import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.GLRenderDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.xaltar.xalvulkan.sodium.SodiumVk;
import org.xaltar.xalvulkan.sodium.SodiumVkCommandList;

/** Les CommandList de Sodium passent par les buffers Vulkan de XalVulkan quand le backend Vulkan est actif. */
@Mixin(value = GLRenderDevice.class, remap = false)
public abstract class GLRenderDeviceMixin {
    @Inject(method = "createCommandList", at = @At("HEAD"), cancellable = true)
    private void xalvulkan$createCommandList(CallbackInfoReturnable<CommandList> info) {
        if (SodiumVk.active()) {
            info.setReturnValue(SodiumVkCommandList.INSTANCE);
        }
    }
}