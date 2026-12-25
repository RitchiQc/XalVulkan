package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDrawIndexedIndirectCommand;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect;

/**
 * Pont public (0.19.58) entre le backend Blaze3D Vulkan de XalVulkan et un renderer tiers
 * (ex. un fork de Voxy) : device, command buffer de la frame, cible couleur/profondeur
 * courante et fenetre de rendu externe (dynamic rendering) entre deux render passes.
 * Aucun second device, aucune interop GL.
 */
public final class BlazeVulkanBridge {
    private static final boolean STAGING_COPY = enabled("xalvulkan.blaze.stagingcopy", "XALVULKAN_BLAZE_STAGINGCOPY");
    private static final boolean UPLOG = System.getProperty("xalvulkan.sodium.uplogtrace") != null
            || System.getenv("XALVULKAN_SODIUM_UPLOGTRACE") != null;
    private static final long UPLOG_START = System.nanoTime();
    private static java.io.BufferedWriter uplogWriter;
    private static int uplogCount;

    private BlazeVulkanBridge() {
    }

    /** Trace des uploads/copies Sodium (diagnostic ghost blocks) : -Dxalvulkan.sodium.uplogtrace. */
    public static boolean uplogEnabled() {
        return UPLOG;
    }

    public static synchronized void uplog(String message) {
        if (!UPLOG || ++uplogCount > 300000) {
            return;
        }
        try {
            if (uplogWriter == null) {
                java.nio.file.Path path = java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "xal-sodium-uplog.txt");
                uplogWriter = java.nio.file.Files.newBufferedWriter(path,
                        java.nio.charset.StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
            }
            uplogWriter.write("[" + ((System.nanoTime() - UPLOG_START) / 1_000_000L) + "ms] " + message);
            uplogWriter.newLine();
            uplogWriter.flush();
        } catch (Exception ignored) {
        }
    }

    /** Numero de frame Vulkan courante (diagnostic). */
    public static int frameSerial() {
        VkBlazeEncoder encoder = Blaze.encoder();
        return encoder == null ? -1 : encoder.frameSerial();
    }

    /** Slot Vulkan actif (diagnostic). */
    public static int activeSlot() {
        VkBlazeEncoder encoder = Blaze.encoder();
        return encoder == null ? -1 : encoder.currentSlot();
    }

    private static boolean enabled(String property, String env) {
        String value = System.getProperty(property);
        if (value == null) {
            value = System.getenv(env);
        }
        if (value == null) {
            return true;
        }
        String trimmed = value.trim();
        return !(trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("no") || trimmed.equals("0"));
    }

    /** Cible de la frame au moment du rendu externe : images/views bruts et formats Vulkan. */
    public record Target(long colorImage, long colorView, int colorFormat,
            long depthImage, long depthView, int depthFormat, int width, int height) {
        public boolean hasDepth() {
            return depthImage != 0L;
        }
    }

    /** Vrai quand le backend Vulkan Blaze3D de XalVulkan est actif. */
    public static boolean available() {
        return Blaze.active() && Blaze.context() != null;
    }

    /** Vrai si VK_KHR_dynamic_rendering a ete activee (requis pour vkCmdBeginRendering). */
    public static boolean dynamicRendering() {
        VulkanContext context = Blaze.context();
        return context != null && context.dynamicRendering();
    }

    public static VkInstance instance() {
        return context().instance();
    }

    public static VkPhysicalDevice physicalDevice() {
        return context().physical();
    }

    public static VkDevice device() {
        return context().device();
    }

    public static VkQueue graphicsQueue() {
        return context().graphicsQueue();
    }

    public static int graphicsQueueFamily() {
        return context().graphicsFamily();
    }

    private static VulkanContext context() {
        VulkanContext context = Blaze.context();
        if (context == null) {
            throw new IllegalStateException("XalVulkan Blaze3D inactif");
        }
        return context;
    }

    /** Command buffer de la frame en cours, ou null hors frame. */
    public static VkCommandBuffer frameCommandBuffer() {
        VkBlazeEncoder encoder = Blaze.encoder();
        return encoder != null && encoder.frameIsOpen() ? encoder.commandBuffer() : null;
    }

    /** Cible couleur/profondeur de la derniere render pass Blaze3D, ou null si aucune. */
    public static Target target() {
        VkBlazeEncoder encoder = Blaze.encoder();
        return encoder == null ? null : encoder.currentTarget();
    }

    /**
     * Ouvre une fenetre de rendu externe : verrouille la frame, demarre le command buffer si
     * besoin, transitionne la cible en layouts attachment (COLOR_ATTACHMENT_OPTIMAL /
     * DEPTH_STENCIL_ATTACHMENT_OPTIMAL). Le renderer externe enregistre ensuite
     * vkCmdBeginRendering ... vkCmdEndRendering sur {@link External#commandBuffer()}.
     */
    public static External beginExternal(String label) {
        VkBlazeEncoder encoder = Blaze.encoder();
        if (encoder == null) {
            throw new IllegalStateException("XalVulkan Blaze3D inactif");
        }
        return encoder.beginExternal(label);
    }

    /** VkImage de la texture Blaze3D (0 si pas une texture de ce backend). */
    public static long vkImage(GpuTexture texture) {
        return texture instanceof BlazeTextures.BlazeTexture blaze ? blaze.image : 0L;
    }

    /** VkImageView de la vue Blaze3D (mip de base, 1 niveau), 0 sinon. */
    public static long vkImageView(GpuTextureView view) {
        if (!(view instanceof BlazeTextures.BlazeTextureView blaze)) {
            return 0L;
        }
        VkBlazeEncoder encoder = Blaze.encoder();
        return encoder == null ? 0L : encoder.attachmentView(blaze);
    }

    /** Format Vulkan de la texture Blaze3D (0 sinon). */
    public static int vkFormat(GpuTexture texture) {
        return texture instanceof BlazeTextures.BlazeTexture blaze ? blaze.vkFormat : 0;
    }

    /** Buffer Vulkan hote mappe (usage Blaze3D) pour un module externe (Sodium). */
    public static GpuBuffer createBuffer(String label, long size, int usage) {
        return createBuffer(label, size, usage, false);
    }

    /** Buffer externe ; {@code deviceLocal=true} prefere la VRAM mappee (option devicebuffers). */
    public static GpuBuffer createBuffer(String label, long size, int usage, boolean deviceLocal) {
        return new BlazeResources.BlazeBuffer(context(), usage, size, null,
                deviceLocal && BlazeResources.deviceBuffersEnabled());
    }

    /** Vue mappee d un buffer Blaze3D (memoire hote coherente), ou null. */
    public static ByteBuffer mappedView(GpuBuffer buffer) {
        return buffer instanceof BlazeResources.BlazeBuffer blaze ? blaze.view : null;
    }

    /**
     * Copie ordonnee source -> destination via staging GPU de la frame courante (sans attendre les
     * frames en vol). Renvoie false si la copie doit se faire en repli CPU (render pass ouverte, etc.).
     */
    public static boolean copyBuffer(GpuBuffer source, long sourceOffset, GpuBuffer destination,
            long destinationOffset, long length) {
        VkBlazeEncoder encoder = Blaze.encoder();
        if (!STAGING_COPY || encoder == null || length <= 0L || length > Integer.MAX_VALUE
                || !(source instanceof BlazeResources.BlazeBuffer from)
                || !(destination instanceof BlazeResources.BlazeBuffer to)) {
            return false;
        }
        return encoder.stageBufferCopy(from, sourceOffset, to, destinationOffset, (int) length);
    }

    /** Attend que les frames precedentes aient fini de lire les buffers avant une ecriture CPU (uploads Sodium). */
    public static void awaitUploadSafety() {
        VkBlazeEncoder encoder = Blaze.encoder();
        if (encoder != null) {
            encoder.awaitUploadSafety();
        }
    }
    /** vkCmdDrawIndexedIndirect dans la frame en cours (RenderPass ouvert, pipeline et index buffer lies). */
    public static void drawIndexedIndirect(GpuBuffer commands, long offset, int drawCount) {
        VkBlazeEncoder encoder = Blaze.encoder();
        if (encoder == null || !encoder.frameIsOpen()) {
            throw new IllegalStateException("XalVulkan Blaze3D : frame fermee");
        }
        if (!(commands instanceof BlazeResources.BlazeBuffer buffer)) {
            throw new IllegalArgumentException("buffer indirect etranger au backend Vulkan");
        }
        vkCmdDrawIndexedIndirect(encoder.commandBuffer(), buffer.buffer, offset, drawCount,
                VkDrawIndexedIndirectCommand.SIZEOF);
    }
    /** Ouvre une passe de rendu sur la cible (couleur + profondeur, sans clear) : setPipeline/bindTexture/setUniform/setVertexBuffer/setIndexBuffer/drawIndexed. */
    public static RenderPass beginCustomPass(GpuTextureView colorView, GpuTextureView depthView) {
        VkBlazeEncoder encoder = Blaze.encoder();
        if (encoder == null) {
            throw new IllegalStateException("XalVulkan Blaze3D inactif");
        }
        encoder.lockFrame();
        try {
            return encoder.beginCustomPass(colorView, depthView);
        } catch (Throwable error) {
            encoder.unlockFrame();
            throw error;
        }
    }
    /** Fenetre de rendu externe ; a fermer (try-with-resources) avant le present. */
    public static final class External implements AutoCloseable {
        private final VkBlazeEncoder encoder;
        private final BlazeTextures.BlazeTexture color;
        private final BlazeTextures.BlazeTexture depth;
        private boolean closed;

        External(VkBlazeEncoder encoder, BlazeTextures.BlazeTexture color,
                BlazeTextures.BlazeTexture depth) {
            this.encoder = encoder;
            this.color = color;
            this.depth = depth;
        }

        public VkCommandBuffer commandBuffer() {
            return encoder.commandBuffer();
        }

        public Target target() {
            return encoder.currentTarget();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                encoder.endExternal(color, depth);
            } catch (Throwable error) {
                Blaze.fail(new IllegalStateException("Blaze3D Vulkan external end : " + error, error));
            } finally {
                encoder.unlockFrame();
            }
        }
    }
}
