package org.xaltar.xalvulkan.vk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Sélection de l'adaptateur Vulkan (logique pure, sans LWJGL, testée par JUnit).
 *
 * <p>Ordre de préférence : GPU dédié &gt; intégré &gt; virtuel &gt; CPU, puis la
 * version d'API la plus récente, puis l'ordre d'énumération.
 */
public final class AdapterChoice {
    private AdapterChoice() {
    }

    public record Candidate(
            int index,
            String name,
            String deviceType,
            int apiVersion,
            boolean hasSwapchain,
            boolean hasGraphicsQueue) {
        /** Éligible pour le futur backend : swapchain et file graphique disponibles. */
        public boolean eligible() {
            return hasSwapchain && hasGraphicsQueue;
        }
    }

    public record Selection(Candidate chosen, List<Candidate> rejected, String reason) {
        public boolean found() {
            return chosen != null;
        }
    }

    private static final Comparator<Candidate> ORDER = Comparator
            .comparingInt((Candidate candidate) -> rank(candidate.deviceType()))
            .thenComparing(Comparator.comparingInt(Candidate::apiVersion).reversed())
            .thenComparingInt(Candidate::index);

    private static int rank(String deviceType) {
        return switch (deviceType) {
            case "discrete" -> 0;
            case "integrated" -> 1;
            case "virtual" -> 2;
            case "cpu" -> 3;
            default -> 4;
        };
    }

    public static Selection select(List<Candidate> candidates) {
        List<Candidate> eligible = new ArrayList<>();
        List<Candidate> rejected = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (candidate.eligible()) {
                eligible.add(candidate);
            } else {
                rejected.add(candidate);
            }
        }
        if (eligible.isEmpty()) {
            return new Selection(null, rejected,
                    "aucun adaptateur avec VK_KHR_swapchain et une file graphique");
        }
        eligible.sort(ORDER);
        Candidate chosen = eligible.get(0);
        for (int position = 1; position < eligible.size(); position++) {
            rejected.add(eligible.get(position));
        }
        return new Selection(chosen, rejected, "adaptateur compatible le plus rapide (type puis version Vulkan)");
    }
}
