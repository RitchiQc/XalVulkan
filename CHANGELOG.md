# Changelog

## 0.3.1

- La présentation de démonstration (image mauve `#8b5cf6`) n'a plus lieu par défaut : la surface et la swapchain sont créées et journalisées, mais rien n'est présenté, pour laisser le jeu affiché normalement en OpenGL. Elle s'active avec `-Dxalvulkan.demoSwapchain=true`.
- Validé en jeu (1.21.11) : swapchain 854×480 créée, « présentation de démonstration désactivée », aucune erreur.

## 0.3.0

- Swapchain V2 (`VkSurface`, `Swapchain`) : surface `VK_KHR_win32_surface` créée sur le HWND de la fenêtre GLFW (`glfwGetWin32Window`), swapchain (format `B8G8R8A8_UNORM` préféré, présentation `MAILBOX` puis `FIFO`, taille issue de `currentExtent`), images, sémaphores et fence.
- `Swapchain.clearAndPresent()` : acquisition d'une image, effacement en violet Xaltar via barrières `UNDEFINED → TRANSFER_DST → PRESENT_SRC`, submit et présentation.
- Mixin `MinecraftMixin` (`tick`) : transmet le handle de fenêtre au premier tick ; configuration de mixins générée par Gradle (`JAVA_21`/`JAVA_25`).
- `SwapchainChoice` : choix pur format / mode de présentation / taille, 3 tests JUnit supplémentaires (16 tests par cible).
- Validé en jeu (1.21.11, RX 9070 XT) : surface Win32 + swapchain 854×480 (2 images, format 44, FIFO), image effacée et présentée, aucune erreur.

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
