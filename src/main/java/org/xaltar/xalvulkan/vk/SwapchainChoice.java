package org.xaltar.xalvulkan.vk;

import java.util.List;

/** Choix des paramètres de swapchain (logique pure, testée par JUnit). */
public final class SwapchainChoice {
    private SwapchainChoice() {
    }

    public record Format(int format, int colorSpace) {
    }

    public record Extent(int width, int height) {
    }

    /** Format préféré parmi ceux de la surface, sinon le format de repli, sinon le premier. */
    public static Format chooseFormat(List<Format> available, int preferred, int fallback) {
        for (Format candidate : available) {
            if (candidate.format() == preferred) {
                return candidate;
            }
        }
        for (Format candidate : available) {
            if (candidate.format() == fallback) {
                return candidate;
            }
        }
        return available.isEmpty() ? null : available.get(0);
    }

    /** Mode de présentation préféré s'il est disponible, sinon le repli, sinon le premier. */
    public static int choosePresentMode(List<Integer> available, int preferred, int fallback) {
        if (available.contains(preferred)) {
            return preferred;
        }
        if (available.contains(fallback)) {
            return fallback;
        }
        return available.isEmpty() ? fallback : available.get(0);
    }

    /**
     * Taille de l'image : celle imposée par la surface (`currentExtent`) si elle
     * est définie, sinon la taille minimale (ou 1280×720 si elle est nulle),
     * bornée par la taille maximale.
     */
    public static Extent chooseExtent(
            int currentWidth, int currentHeight,
            int minWidth, int minHeight,
            int maxWidth, int maxHeight) {
        if (currentWidth > 0 && currentHeight > 0) {
            return new Extent(currentWidth, currentHeight);
        }
        int width = minWidth > 0 ? minWidth : 1280;
        int height = minHeight > 0 ? minHeight : 720;
        if (maxWidth > 0) {
            width = Math.min(width, maxWidth);
        }
        if (maxHeight > 0) {
            height = Math.min(height, maxHeight);
        }
        return new Extent(width, height);
    }

    /**
     * Mode de présentation demandé (`XALVULKAN_PRESENT` / `-Dxalvulkan.present`) :
     * `immediate` (non cadencé, tearing possible), `fifo` (V-Sync strict) ou
     * `mailbox` (non cadencé sans tearing, défaut).
     */
    public static String normalizePresent(String value) {
        if (value == null) {
            return "mailbox";
        }
        return switch (value.trim().toLowerCase()) {
            case "immediate", "off", "none", "uncapped", "0" -> "immediate";
            case "fifo", "vsync", "sync", "on", "1" -> "fifo";
            default -> "mailbox";
        };
    }

    /**
     * Mode de présentation non plafonné quand le joueur a désactivé le V-Sync :
     * IMMEDIATE d'abord (aucune cadence écran, tearing possible — comme le swap
     * interval 0 d'OpenGL), puis MAILBOX (sans tearing), puis FIFO en dernier recours.
     */
    public static int chooseUncappedPresentMode(
            List<Integer> available, int immediate, int mailbox, int fifo) {
        if (available.contains(immediate)) {
            return immediate;
        }
        if (available.contains(mailbox)) {
            return mailbox;
        }
        return available.contains(fifo) || available.isEmpty() ? fifo : available.get(0);
    }}
