# Changelog

## 0.2.0

- Contexte Vulkan V1 (`VulkanContext`) : instance avec `VK_KHR_surface` + extension de surface de la plateforme, sélection de l'adaptateur (`AdapterChoice`), device logique avec `VK_KHR_swapchain`, file graphique, command pool et command buffer primaire (begin/end validé).
- `VulkanQueries` : énumération des extensions (instance et device) et des familles de files graphiques, partagée avec la sonde.
- Validation en jeu (1.21.11, RX 9070 XT) : contexte créé et libéré proprement, aucune erreur.
- 5 tests JUnit pour la sélection d'adaptateur (type, version d'API, éligibilité, ordre d'énumération).

## 0.1.0

- Socle multi-version Stonecutter (`1.21.11`, `26.1`), XalLib imbriquée en Jar-in-Jar.
- Sonde Vulkan au démarrage (`VulkanProbe`) : instance LWJGL, adaptateurs, version d'API, extensions.
- Catalogue d'extensions suivies (`ExtensionCatalog`, rôles surface / swapchain / latence / HDR / debug).
- Rapport formaté (`ProbeReport`) et journalisation via XalLib → SLF4J.
- Tests JUnit 5 de la logique pure (formatage des versions, catalogues, rapport).
