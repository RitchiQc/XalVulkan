package org.xaltar.xalvulkan.mixin;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vulkan exige un stride de vertex binding multiple de 4 (VUID-VkVertexInputBindingDescription-stride) :
 * le format POSITION_COLOR_NORMAL_LINE_WIDTH a LineWidth a l'offset 19 (stride 23) -> lecture des vertices de
 * travers (lignes a l'infini). Meme correctif que le backport Vulkan de Mojang / Polydium : LineWidth aligne
 * sur 4 octets (offset 20, stride 24).
 */
@Mixin(VertexFormat.Builder.class)
public abstract class VertexFormatAlignMixin {
    @Shadow
    private int offset;

    @Inject(method = "add", at = @At("HEAD"))
    private void xalvulkan$alignLineWidth(String name, VertexFormatElement element,
            CallbackInfoReturnable<VertexFormat.Builder> cir) {
        if (element == VertexFormatElement.LINE_WIDTH) {
            this.offset = (this.offset + 3) & ~3;
        }
    }
}
