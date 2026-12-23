package org.xaltar.xalvulkan.nativevk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Journal de couverture GL : compte les appels d'état OpenGL observés par le backend
 * natif afin de prioriser ce que la traduction Vulkan doit couvrir (Phase 0).
 */
public final class GlCoverage {
    private final Map<String, Long> counts = new LinkedHashMap<>();

    public synchronized void record(String call) {
        if (call == null || call.isEmpty()) {
            return;
        }
        counts.merge(call, 1L, Long::sum);
    }

    public synchronized long count(String call) {
        return counts.getOrDefault(call, 0L);
    }

    public synchronized boolean seen(String call) {
        return counts.containsKey(call);
    }

    /** Lignes « appel=compte » triées par fréquence décroissante. */
    public synchronized List<String> snapshot() {
        List<String> lines = new ArrayList<>();
        counts.entrySet().stream()
                .sorted((left, right) -> Long.compare(right.getValue(), left.getValue()))
                .forEach(entry -> lines.add(entry.getKey() + "=" + entry.getValue()));
        return lines;
    }

    public synchronized void clear() {
        counts.clear();
    }

    public static boolean enabled() {
        String value = System.getProperty("xalvulkan.coverage");
        if (value == null) {
            value = System.getenv("XALVULKAN_COVERAGE");
        }
        return value != null && !value.equalsIgnoreCase("false") && !value.equals("0");
    }
}
