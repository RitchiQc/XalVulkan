package org.xaltar.xalvulkan.vk;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdapterChoiceTest {
    private static int version(int major, int minor, int patch) {
        return (major << 22) | (minor << 12) | patch;
    }

    private static AdapterChoice.Candidate candidate(
            int index, String type, String name, int apiVersion, boolean swapchain) {
        return new AdapterChoice.Candidate(index, name, type, apiVersion, swapchain, true);
    }

    @Test
    void prefersDiscreteOverIntegrated() {
        AdapterChoice.Selection selection = AdapterChoice.select(List.of(
                candidate(0, "integrated", "Intel UHD", version(1, 4, 300), true),
                candidate(1, "discrete", "AMD Radeon RX 9070 XT", version(1, 4, 359), true)));
        assertTrue(selection.found());
        assertEquals("AMD Radeon RX 9070 XT", selection.chosen().name());
        assertEquals(1, selection.rejected().size());
        assertEquals("Intel UHD", selection.rejected().get(0).name());
    }

    @Test
    void rejectsAdaptersWithoutSwapchainOrGraphicsQueue() {
        AdapterChoice.Candidate noSwapchain = new AdapterChoice.Candidate(
                0, "discrete", "No Swapchain", version(1, 4, 300), false, true);
        AdapterChoice.Candidate noQueue = new AdapterChoice.Candidate(
                1, "discrete", "No Queue", version(1, 4, 300), true, false);
        AdapterChoice.Candidate usable = candidate(2, "integrated", "Integrated", version(1, 3, 280), true);

        AdapterChoice.Selection selection = AdapterChoice.select(List.of(noSwapchain, noQueue, usable));
        assertTrue(selection.found());
        assertEquals("Integrated", selection.chosen().name());
        assertEquals(2, selection.rejected().size());
    }

    @Test
    void prefersNewerApiVersionAmongSameType() {
        AdapterChoice.Selection selection = AdapterChoice.select(List.of(
                candidate(0, "discrete", "Old Discrete", version(1, 3, 280), true),
                candidate(1, "discrete", "New Discrete", version(1, 4, 359), true)));
        assertEquals("New Discrete", selection.chosen().name());
    }

    @Test
    void returnsNothingWhenNoAdapterIsEligible() {
        AdapterChoice.Selection empty = AdapterChoice.select(List.of());
        assertFalse(empty.found());
        assertTrue(empty.rejected().isEmpty());

        AdapterChoice.Candidate noSwapchain = candidate(0, "discrete", "No Swapchain", version(1, 4, 300), false);
        AdapterChoice.Selection selection = AdapterChoice.select(List.of(noSwapchain));
        assertFalse(selection.found());
        assertEquals(1, selection.rejected().size());
        assertTrue(selection.reason().contains("swapchain"));
    }

    @Test
    void keepsEnumerationOrderOnExactTies() {
        AdapterChoice.Candidate first = candidate(0, "discrete", "First", version(1, 4, 359), true);
        AdapterChoice.Candidate second = candidate(1, "discrete", "Second", version(1, 4, 359), true);
        AdapterChoice.Selection selection = AdapterChoice.select(List.of(second, first));
        assertEquals(0, selection.chosen().index());
        assertEquals("First", selection.chosen().name());
    }
}
