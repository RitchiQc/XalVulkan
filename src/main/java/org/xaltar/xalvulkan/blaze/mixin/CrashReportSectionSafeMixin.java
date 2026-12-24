package org.xaltar.xalvulkan.blaze.mixin;

import net.minecraft.CrashReportCategory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Rend tolerante la comparaison de frames de {@code CrashReportCategory.validateStackTrace}
 * quand {@code StackTraceElement.getFileName()} vaut {@code null} (classe sans attribut SourceFile :
 * classe generee a l'execution, mixin, mod obfusque...). Sans ca, une NPE dans le generateur de
 * rapport masque l'exception d'origine et aucun crash-report n'est ecrit.
 */
@Mixin(CrashReportCategory.class)
public abstract class CrashReportSectionSafeMixin {
    @Redirect(method = "validateStackTrace", at = @At(value = "INVOKE",
            target = "Ljava/lang/StackTraceElement;getFileName()Ljava/lang/String;"))
    private String xalvulkan$nullSafeFileName(StackTraceElement element) {
        String name = element.getFileName();
        return name == null ? "" : name;
    }
}
