# XalVulkan

Backend Vulkan pour **Minecraft Java 1.21.11 → 26.1.x** (Fabric), développé par **Xaltar Studio**.
Il s'appuie sur la bibliothèque maison [XalLib](https://github.com/RitchiQc/XalLib) (imbriquée en Jar-in-Jar : aucune dépendance externe à installer, pas même Fabric API).

> Licence : **PolyForm Shield 1.0.0** (voir [LICENSE.md](LICENSE.md) et [NOTICE](NOTICE)).

Minecraft 26.2 a introduit un moteur Vulkan natif (encore expérimental en 26.2–26.3, par défaut en 26.4). XalVulkan couvre les versions antérieures (1.21.11 et 26.1.x), qui n'ont qu'OpenGL.

## État actuel — V3.1 (boucle de présentation)

- Socle multi-version : 2 cibles Stonecutter (`1.21.11`, `26.1`), un jar par cible.
- `fabric.mod.json` minimal : `fabricloader`, `minecraft`, `java` uniquement.
- **V0 — sonde** (`VulkanProbe`) : instance LWJGL (`VK.create()`), énumération des adaptateurs, de leur version d'API et de leurs extensions (instance + device), journalisation du rapport puis destruction. **Aucun effet sur le rendu** : le jeu reste en OpenGL.
- **V1 — contexte** (`VulkanContext`) : instance avec `VK_KHR_surface` + extension de surface de la plateforme (`VK_KHR_win32_surface`, `VK_KHR_xcb_surface` ou `VK_EXT_metal_surface`), sélection de l'adaptateur (`AdapterChoice` : GPU dédié > intégré > virtuel > CPU, puis version Vulkan), device logique avec `VK_KHR_swapchain`, file graphique, command pool et command buffer primaire. Le contexte reste ouvert pour la swapchain.
- **V2 — swapchain** (`VkSurface`, `Swapchain`, mixin `MinecraftMixin`) : au premier tick, le handle de la fenêtre GLFW (`Window.handle()`) est transmis ; sous Windows le HWND est obtenu par `glfwGetWin32Window` puis `vkCreateWin32SurfaceKHR`. La swapchain choisit son format (`B8G8R8A8_UNORM` en priorité), son mode de présentation (`MAILBOX` puis `FIFO`) et sa taille (`SwapchainChoice`, logique pure testée), crée images, sémaphores et fence. `clearAndPresent()` acquiert une image, l'efface en violet Xaltar (`#8b5cf6`) puis la présente — validation de bout en bout.
- **V3 — premier rendu** (`ShaderCompiler`, `TriangleRenderer`) : shaders GLSL 450 compilés en SPIR-V à l'exécution via `lwjgl-shaderc` (embarqué en Jar-in-Jar), render pass sur les images de la swapchain (clear sombre, `PRESENT_SRC_KHR`), image views, framebuffers, pipeline layout, pipeline graphique (vertex input vide, `TRIANGLE_LIST`, viewport/scissor dynamiques, pas de cull, pas de blend) et `renderAndPresent()` : render pass → bind → `vkCmdDraw(3)` → submit → present.
- **V3.1 — boucle de présentation** (`FlipFrameMixin`, `XalVulkan.presentFrame`) : `RenderSystem.flipFrame` est intercepté (signature différente : `flipFrame(Window, TracyFrameCapture)` en 1.21.11, `flipFrame(TracyFrameCapture)` en 26.1, géré par Stonecutter `//? if <26.1`). Quand le rendu Vulkan est actif, la frame Vulkan est présentée **à chaque frame** à la place du flip OpenGL (le flip GL est annulé) : le triangle (rotation lente pilotée par un push constant `time`) tourne à ~60 fps, un compteur journalise toutes les 600 frames.
- Le rendu Minecraft reste assuré par OpenGL : ce mode est activé à la demande (`-Dxalvulkan.frame=true` ou `XALVULKAN_FRAME=true`).
- **`ExtensionCatalog`** : extensions suivies (`VK_KHR_surface`, `VK_KHR_swapchain`, `VK_AMD_anti_lag`, `VK_NV_low_latency2`, `VK_EXT_hdr_metadata`, `VK_EXT_debug_utils`…), classées par rôle et par portée (instance/device).
- **`ProbeReport`** : résultat de la sonde, formatable (`chargeur Vulkan 1.4.359`, par adaptateur `[x] / [ ]` pour chaque extension suivie).
- Journal : `[XalVulkan] ...` via XalLib → SLF4J.

> Limites V3.1 :
> - la surface Vulkan n'est implémentée que pour **Windows** (`VK_KHR_win32_surface`) ; sous Linux/macOS la swapchain est ignorée avec un message explicite, sans impact sur le jeu ;
> - les modes qui présentent une image Vulkan (clear mauve ou triangle) recouvrent la fenêtre du jeu, qui partage le même HWND que le contexte OpenGL : ils sont désactivés par défaut (`-Dxalvulkan.demoSwapchain=true` / `-Dxalvulkan.frame=true`, ou `XALVULKAN_DEMO=true` / `XALVULKAN_FRAME=true`). Sans eux, la surface et la swapchain sont créées et journalisées, mais rien n'est présenté — le jeu reste affiché normalement en OpenGL ;
> - le rendu de Minecraft n'est pas encore remplacé : la prochaine étape est une couche de compatibilité OpenGL → Vulkan derrière Blaze3D (`RenderSystem` / `GlStateManager`).

## Validation en jeu

`./gradlew :1.21.11-fabric:runClient` sur AMD Radeon RX 9070 XT (Vulkan 1.4.359, chargeur 1.4.357) :

```
[XalVulkan] XalVulkan 0.1.0+1.21.11 - sonde des capacités Vulkan
[XalVulkan] chargeur Vulkan 1.4.357
[XalVulkan]   AMD Radeon RX 9070 XT (discrete, Vulkan 1.4.359, 238 extensions)
[XalVulkan]     [x] VK_KHR_surface
[XalVulkan]     [x] VK_KHR_win32_surface
[XalVulkan]     [ ] VK_KHR_xcb_surface
[XalVulkan]     [ ] VK_EXT_metal_surface
[XalVulkan]     [x] VK_KHR_swapchain
[XalVulkan]     [ ] VK_KHR_present_id
[XalVulkan]     [x] VK_AMD_anti_lag
[XalVulkan]     [ ] VK_NV_low_latency2
[XalVulkan]     [x] VK_EXT_hdr_metadata
[XalVulkan]     [x] VK_EXT_debug_utils
[XalVulkan] Contexte Vulkan V1 : AMD Radeon RX 9070 XT (discrete, Vulkan 1.4.359), file graphique #0, extensions d'instance [VK_KHR_surface, VK_KHR_win32_surface]
[XalVulkan] Contexte Vulkan V1 : command buffer primaire enregistré (begin/end OK)
[XalVulkan] Fenêtre GLFW : 0x261aa54eee0
[XalVulkan] Surface Vulkan V2 : Win32 HWND 0x2b0b1e
[XalVulkan] Swapchain V2 : 854x480, 2 images, format 44, mode de présentation 2
[XalVulkan] Swapchain V2 : image 0 effacée puis présentée
```

(Log obtenu avec `-Dxalvulkan.demoSwapchain=true`. Sans cette propriété, la dernière ligne devient `Swapchain V2 : présentation de démonstration désactivée (-Dxalvulkan.demoSwapchain=true pour l'activer)` et la fenêtre du jeu reste affichée normalement en OpenGL.)

Boucle de présentation V3.1 (`XALVULKAN_FRAME=true`) :

```
[XalVulkan] Rendu V3.1 : 1 pipeline, 2 framebuffers 854x480, format 44
[XalVulkan] Rendu V3.1 : boucle de présentation active (flipFrame intercepté)
[XalVulkan] Rendu V3.1 : 600 frames Vulkan présentées
[XalVulkan] Rendu V3.1 : 1200 frames Vulkan présentées
[XalVulkan] Rendu V3.1 : 1800 frames Vulkan présentées
```

Un triangle dégradé (violet Xaltar → orange → vert) sur fond sombre tourne alors à ~60 fps à la place de l'image du jeu (le flip OpenGL est annulé).

Notes :

- Les extensions de **surface** (`VK_KHR_surface`, `VK_KHR_win32_surface`…) et `VK_EXT_debug_utils` sont des extensions **d'instance** (`vkEnumerateInstanceExtensionProperties`) ; `VK_KHR_swapchain`, `VK_AMD_anti_lag`, `VK_NV_low_latency2`… sont des extensions **de device**.
- LWJGL initialise Vulkan automatiquement (`org.lwjgl.vulkan.explicitInit=false`) : la sonde tolère un `VK.create()` déjà effectué et ne détruit que ce qu'elle a créé.
- `lwjgl-vulkan` (version exacte de la cible : 3.3.3 pour 1.21.11, 3.4.1 pour 26.1) est embarqué en Jar-in-Jar, car Minecraft ne le charge jamais.

## Feuille de route

| Étape | Contenu |
|---|---|
| **V0** | Sonde Vulkan (fait) |
| **V1** | Contexte Vulkan : instance, sélection du GPU, device logique, file de commandes, command pool (fait) |
| **V2** | Swapchain sur la fenêtre du jeu : surface Win32, images, sémaphores, clear + présentation (fait) |
| **V3** | Premier rendu Vulkan : render pass, shaders GLSL → SPIR-V, pipeline, triangle dessiné et présenté (fait) |
| **V3.1** | Boucle de présentation : `flipFrame` intercepté, frame Vulkan (triangle animé) présentée à chaque frame (fait) |
| V3.2 | Couche de compatibilité OpenGL → Vulkan derrière Blaze3D (`RenderSystem` / `GlStateManager`) |
| Ensuite | Compatibilité Sodium 0.8/0.9, shim OpenGL, latence (Anti-Lag 2 / Reflex), upscaling FSR |

## Développement

```powershell
./gradlew :1.21.11-fabric:build
./gradlew :26.1-fabric:build
./gradlew :1.21.11-fabric:runClient
```

## Structure

- `src/main/java/org/xaltar/xalvulkan/XalVulkan.java` : point d'entrée client (`ClientModInitializer`) et enchaînement V0 → V1 → V2.
- `src/main/java/org/xaltar/xalvulkan/mixin/MinecraftMixin.java` : transmet le handle de la fenêtre GLFW au premier tick.
- `src/main/java/org/xaltar/xalvulkan/mixin/FlipFrameMixin.java` : intercepte `RenderSystem.flipFrame` pour présenter la frame Vulkan à la place du flip OpenGL (conditions Stonecutter `//? if <26.1`).
- `src/main/java/org/xaltar/xalvulkan/probe/VulkanProbe.java` : sonde LWJGL (instance, adaptateurs, extensions).
- `src/main/java/org/xaltar/xalvulkan/probe/ProbeReport.java` : données et formatage du rapport.
- `src/main/java/org/xaltar/xalvulkan/probe/ExtensionCatalog.java` : extensions Vulkan suivies.
- `src/main/java/org/xaltar/xalvulkan/vk/VulkanQueries.java` : énumérations (extensions, familles de files).
- `src/main/java/org/xaltar/xalvulkan/vk/VulkanContext.java` : contexte V1 (instance, device, file, command pool).
- `src/main/java/org/xaltar/xalvulkan/vk/VkSurface.java` : surface Win32 sur la fenêtre GLFW.
- `src/main/java/org/xaltar/xalvulkan/vk/Swapchain.java` : swapchain, images, sémaphores, fence, `clearAndPresent()`.
- `src/main/java/org/xaltar/xalvulkan/vk/ShaderCompiler.java` : compilation GLSL → SPIR-V via shaderc.
- `src/main/java/org/xaltar/xalvulkan/vk/TriangleRenderer.java` : render pass, framebuffers, pipeline graphique, `renderAndPresent()`.
- `src/main/java/org/xaltar/xalvulkan/vk/AdapterChoice.java`, `SwapchainChoice.java` : logique pure de sélection.
- `src/test/java/org/xaltar/xalvulkan/` : tests JUnit 5 de la logique pure (17 tests/cible).
