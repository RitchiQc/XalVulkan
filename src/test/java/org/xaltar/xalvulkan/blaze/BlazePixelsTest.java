package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.platform.NativeImage;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BlazePixelsTest {
    @Test
    void extractsArgbRegionAsRgba() {
        NativeImage image = new NativeImage(4, 4, false);
        try {
            image.setPixel(1, 2, 0x11223344);
            ByteBuffer out = VkBlazeEncoder.argbPixels(image, 0, 0, 4, 4, 4);
            int argb = image.getPixel(1, 2);
            int offset = (2 * 4 + 1) * 4;
            assertEquals((byte) (argb >> 16), out.get(offset));
            assertEquals((byte) (argb >> 8), out.get(offset + 1));
            assertEquals((byte) argb, out.get(offset + 2));
            assertEquals((byte) (argb >>> 24), out.get(offset + 3));
        } finally {
            image.close();
        }
    }

    @Test
    void extractsRedOnly() {
        NativeImage image = new NativeImage(2, 2, false);
        try {
            image.setPixel(1, 1, 0x00ABCDEF);
            ByteBuffer out = VkBlazeEncoder.argbPixels(image, 0, 0, 2, 2, 1);
            int argb = image.getPixel(1, 1);
            assertEquals((byte) (argb >> 16), out.get(3));
        } finally {
            image.close();
        }
    }
}