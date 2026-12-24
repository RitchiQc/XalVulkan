package org.xaltar.xalvulkan.blaze.mixin;

import net.minecraft.CrashReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ecrit l'exception d'origine d'un {@link CrashReport} dans {@code %TEMP%\xal-crash-source.txt}.
 * Le generateur de rapport vanilla peut lui-meme planter (NPE dans
 * {@code CrashReportSection.shouldGenerateStackTrace} quand un frame n'a pas de nom de fichier),
 * ce qui masque l'erreur reelle et empeche l'ecriture du rapport : ici on garde toujours la pile.
 */
@Mixin(CrashReport.class)
public abstract class CrashReportSourceMixin {
    @Inject(method = "<init>(Ljava/lang/String;Ljava/lang/Throwable;)V", at = @At("RETURN"))
    private void xalvulkan$dumpSource(String message, Throwable cause, CallbackInfo ci) {
        try {
            StringBuilder sb = new StringBuilder(4096);
            sb.append("=== CrashReport : ").append(message).append(System.lineSeparator());
            if (cause == null) {
                sb.append("cause=null").append(System.lineSeparator());
            } else {
                Throwable current = cause;
                int depth = 0;
                while (current != null && depth++ < 8) {
                    sb.append("--- ").append(current).append(System.lineSeparator());
                    for (StackTraceElement element : current.getStackTrace()) {
                        sb.append("    at ").append(element.getClassName()).append('.')
                                .append(element.getMethodName())
                                .append(" file=").append(element.getFileName() == null ? "<null>" : element.getFileName())
                                .append(" line=").append(element.getLineNumber())
                                .append(System.lineSeparator());
                    }
                    current = current.getCause();
                }
            }
            java.nio.file.Files.writeString(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir"), "xal-crash-source.txt"), sb.toString());
        } catch (Throwable ignored) {
        }
    }
}
