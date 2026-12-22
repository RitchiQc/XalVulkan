package org.xaltar.xalvulkan.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VulkanProbeTest {
    @Test
    void explainsSaturatedLwjglStack() {
        String message = VulkanProbe.describeFailure(new OutOfMemoryError("Out of stack space"));
        assertTrue(message.contains("LWJGL"));
        assertTrue(message.contains("-Dorg.lwjgl.system.stackSize=512"));
    }

    @Test
    void keepsTheOriginalFailureDetail() {
        assertEquals(
                "IllegalStateException : vkCreateInstance a échoué (VkResult -9)",
                VulkanProbe.describeFailure(
                        new IllegalStateException("vkCreateInstance a échoué (VkResult -9)")));
        assertEquals(
                "IllegalStateException",
                VulkanProbe.describeFailure(new IllegalStateException()));
    }
}
