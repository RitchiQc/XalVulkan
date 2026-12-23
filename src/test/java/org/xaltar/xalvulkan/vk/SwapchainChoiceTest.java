package org.xaltar.xalvulkan.vk;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SwapchainChoiceTest {
    private static final int B8G8R8A8_UNORM = 44;
    private static final int R8G8B8A8_UNORM = 37;
    private static final int R8G8B8A8_SRGB = 43;
    private static final int SRGB_NONLINEAR = 0;
    private static final int FIFO = 2;
    private static final int MAILBOX = 1;
    private static final int IMMEDIATE = 0;

    @Test
    void choosesPreferredFormatThenFallbackThenFirst() {
        List<SwapchainChoice.Format> formats = List.of(
                new SwapchainChoice.Format(R8G8B8A8_SRGB, SRGB_NONLINEAR),
                new SwapchainChoice.Format(R8G8B8A8_UNORM, SRGB_NONLINEAR),
                new SwapchainChoice.Format(B8G8R8A8_UNORM, SRGB_NONLINEAR));
        assertEquals(B8G8R8A8_UNORM,
                SwapchainChoice.chooseFormat(formats, B8G8R8A8_UNORM, R8G8B8A8_UNORM).format());

        List<SwapchainChoice.Format> withoutPreferred = List.of(
                new SwapchainChoice.Format(R8G8B8A8_SRGB, SRGB_NONLINEAR),
                new SwapchainChoice.Format(R8G8B8A8_UNORM, SRGB_NONLINEAR));
        assertEquals(R8G8B8A8_UNORM,
                SwapchainChoice.chooseFormat(withoutPreferred, B8G8R8A8_UNORM, R8G8B8A8_UNORM).format());

        List<SwapchainChoice.Format> onlyOther = List.of(
                new SwapchainChoice.Format(R8G8B8A8_SRGB, SRGB_NONLINEAR));
        assertEquals(R8G8B8A8_SRGB,
                SwapchainChoice.chooseFormat(onlyOther, B8G8R8A8_UNORM, R8G8B8A8_UNORM).format());

        assertNull(SwapchainChoice.chooseFormat(List.of(), B8G8R8A8_UNORM, R8G8B8A8_UNORM));
    }

    @Test
    void choosesPreferredPresentMode() {
        assertEquals(MAILBOX,
                SwapchainChoice.choosePresentMode(List.of(FIFO, MAILBOX, IMMEDIATE), MAILBOX, FIFO));
        assertEquals(FIFO,
                SwapchainChoice.choosePresentMode(List.of(FIFO, IMMEDIATE), MAILBOX, FIFO));
        assertEquals(IMMEDIATE,
                SwapchainChoice.choosePresentMode(List.of(IMMEDIATE), MAILBOX, FIFO));
        assertEquals(FIFO, SwapchainChoice.choosePresentMode(List.of(), MAILBOX, FIFO));
    }

    @Test
    void choosesExtentFromSurfaceOrMinimums() {
        assertEquals(new SwapchainChoice.Extent(1920, 1080),
                SwapchainChoice.chooseExtent(1920, 1080, 1, 1, 4096, 4096));
        // currentExtent indéfini (0xFFFFFFFF = -1) : repli sur le minimum
        assertEquals(new SwapchainChoice.Extent(800, 600),
                SwapchainChoice.chooseExtent(-1, -1, 800, 600, 4096, 4096));
        assertEquals(new SwapchainChoice.Extent(1280, 720),
                SwapchainChoice.chooseExtent(-1, -1, 0, 0, 0, 0));
        assertEquals(new SwapchainChoice.Extent(640, 480),
                SwapchainChoice.chooseExtent(-1, -1, 800, 600, 640, 480));
    }

    @Test
    void normalizesRequestedPresentMode() {
        assertEquals("mailbox", SwapchainChoice.normalizePresent(null));
        assertEquals("mailbox", SwapchainChoice.normalizePresent("  "));
        assertEquals("mailbox", SwapchainChoice.normalizePresent("mailbox"));
        assertEquals("immediate", SwapchainChoice.normalizePresent("IMMEDIATE"));
        assertEquals("immediate", SwapchainChoice.normalizePresent("uncapped"));
        assertEquals("fifo", SwapchainChoice.normalizePresent("vsync"));
        assertEquals("mailbox", SwapchainChoice.normalizePresent("inconnu"));
    }

    @Test
    void prefersImmediateThenMailboxWhenVsyncIsOff() {
        assertEquals(IMMEDIATE,
                SwapchainChoice.chooseUncappedPresentMode(List.of(FIFO, MAILBOX, IMMEDIATE),
                        IMMEDIATE, MAILBOX, FIFO));
        assertEquals(MAILBOX,
                SwapchainChoice.chooseUncappedPresentMode(List.of(FIFO, MAILBOX),
                        IMMEDIATE, MAILBOX, FIFO));
        assertEquals(FIFO, SwapchainChoice.chooseUncappedPresentMode(List.of(FIFO),
                IMMEDIATE, MAILBOX, FIFO));
        assertEquals(FIFO, SwapchainChoice.chooseUncappedPresentMode(List.of(),
                IMMEDIATE, MAILBOX, FIFO));
    }

    @Test
    void namesCommonVkResults() {
        assertEquals("VK_ERROR_NATIVE_WINDOW_IN_USE_KHR", Swapchain.resultName(-1000000001));
        assertEquals("VK_ERROR_SURFACE_LOST_KHR", Swapchain.resultName(-1000000000));
        assertEquals("VK_ERROR_OUT_OF_DATE_KHR", Swapchain.resultName(-1000001004));
        assertEquals("VK_ERROR_DEVICE_LOST", Swapchain.resultName(-4));
        assertEquals("VK_ERROR", Swapchain.resultName(-12345));
    }
}
