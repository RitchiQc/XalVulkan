package org.xaltar.xalvulkan;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xaltar.xallib.log.LogRecord;
import org.xaltar.xallib.log.XalLog;
import org.xaltar.xalvulkan.probe.ProbeReport;
import org.xaltar.xalvulkan.probe.VulkanProbe;

/**
 * Point d'entrée client de XalVulkan.
 *
 * <p>V0 : au démarrage, la sonde Vulkan énumère les adaptateurs et leurs
 * extensions (swapchain, latence AMD/NVIDIA, HDR…) et journalise le rapport.
 * Rien n'est encore substitué au rendu OpenGL de Minecraft : le backend
 * Vulkan viendra dans une étape ultérieure.
 */
public final class XalVulkan implements ClientModInitializer {
    public static final String MOD_ID = "xalvulkan";
    private static final Logger SLF4J = LoggerFactory.getLogger("XalVulkan");
    private static final XalLog LOG = XalLog.forTag("XalVulkan");
    private static volatile ProbeReport report;

    @Override
    public void onInitializeClient() {
        XalLog.addSink(XalVulkan::forwardLog);
        String version = FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("dev");
        LOG.info("XalVulkan " + version + " - sonde des capacités Vulkan");
        ProbeReport result = VulkanProbe.run();
        report = result;
        for (String line : result.format().split("\n")) {
            LOG.info(line);
        }
    }

    /** Dernier rapport de sonde, ou {@code null} si le client n'a pas encore démarré. */
    public static ProbeReport report() {
        return report;
    }

    private static void forwardLog(LogRecord record) {
        switch (record.level()) {
            case ERROR -> {
                if (record.error() == null) {
                    SLF4J.error(record.format());
                } else {
                    SLF4J.error(record.format(), record.error());
                }
            }
            case WARN -> {
                if (record.error() == null) {
                    SLF4J.warn(record.format());
                } else {
                    SLF4J.warn(record.format(), record.error());
                }
            }
            case INFO -> SLF4J.info(record.format());
            case DEBUG -> SLF4J.debug(record.format());
            case TRACE -> SLF4J.trace(record.format());
        }
    }
}
