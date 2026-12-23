package org.xaltar.xalvulkan.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.xaltar.xalvulkan.XalVulkan;

/**
 * Intercepte la fin de frame de Minecraft (`RenderSystem.flipFrame`) : quand
 * le rendu Vulkan est actif, la frame Vulkan est presentee a la place du flip
 * OpenGL. Seul `glfwSwapBuffers` est court-circuite : le reste du corps
 * (`RenderBuffers.endFrame`, `DynamicUniforms.nextFrame`, compteurs FPS,
 * `glfwPollEvents`) doit continuer a s'executer, sinon les anneaux d'uniformes
 * du jeu grandissent sans fin. La signature de `flipFrame` differe entre
 * 1.21.11 et 26.1 mais l'appel redirige est le meme.
 */
@Mixin(RenderSystem.class)
public abstract class FlipFrameMixin {
    //? if <26.1 {
/*@Redirect(method = "flipFrame", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"))
private static void xalvulkan$swapBuffers(long handle) {
    if (!XalVulkan.presentFrame()) {
        org.lwjgl.glfw.GLFW.glfwSwapBuffers(handle);
    }
}
*///?}
    //? if >=26.1 {
    @Redirect(method = "flipFrame", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"))
    private static void xalvulkan$swapBuffers(long handle) {
        if (!XalVulkan.presentFrame()) {
            org.lwjgl.glfw.GLFW.glfwSwapBuffers(handle);
        }
    }
    //?}
}