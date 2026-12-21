# Changelog

## 0.1.0

- Socle multi-version Stonecutter (`1.21.11`, `26.1`), XalLib imbriquée en Jar-in-Jar.
- Sonde Vulkan au démarrage (`VulkanProbe`) : instance LWJGL, adaptateurs, version d'API, extensions.
- Catalogue d'extensions suivies (`ExtensionCatalog`, rôles surface / swapchain / latence / HDR / debug).
- Rapport formaté (`ProbeReport`) et journalisation via XalLib → SLF4J.
- Tests JUnit 5 de la logique pure (formatage des versions, catalogues, rapport).
