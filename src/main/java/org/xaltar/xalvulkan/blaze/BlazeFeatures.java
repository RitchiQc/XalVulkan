package org.xaltar.xalvulkan.blaze;

/** Capacites GPU et reglages du backend Blaze3D (lus par les builders de pipelines). */
final class BlazeFeatures {
    static volatile boolean wireframe;
    static volatile boolean anisotropy;
    static volatile float maxAnisotropy = 1.0f;
    /** Inverse V lors du blit de presentation (defaut vrai : compense la convention OpenGL). */
    static final boolean presentFlipV = flag("xalvulkan.blaze.flipv", true);

    private BlazeFeatures() {
    }

    private static boolean flag(String key, boolean fallback) {
        String value = System.getProperty(key);
        return value == null ? fallback : !value.equalsIgnoreCase("false") && !value.equals("0");
    }
}