# XalVulkan

Backend Vulkan pour **Minecraft Java 1.21.11 → 26.1.x** (Fabric), développé par **Xaltar Studio**.
Il s'appuie sur la bibliothèque maison [XalLib](https://github.com/RitchiQc/XalLib) (imbriquée en Jar-in-Jar : aucune dépendance externe à installer, pas même Fabric API).

> Licence : **PolyForm Shield 1.0.0** (voir [LICENSE.md](LICENSE.md) et [NOTICE](NOTICE)).

Minecraft 26.2 a introduit un moteur Vulkan natif (encore expérimental en 26.2–26.3, par défaut en 26.4). XalVulkan couvre les versions antérieures (1.21.11 et 26.1.x), qui n'ont qu'OpenGL.

## État actuel — V1 (contexte Vulkan)

- Socle multi-version : 2 cibles Stonecutter (`1.21.11`, `26.1`), un jar par cible.
- `fabric.mod.json` minimal : `fabricloader`, `minecraft`, `java` uniquement.
- **V0 — sonde** (`VulkanProbe`) : instance LWJGL (`VK.create()`), énumération des adaptateurs, de leur version d'API et de leurs extensions (instance + device), journalisation du rapport puis destruction. **Aucun effet sur le rendu** : le jeu reste en OpenGL.
- **V1 — contexte** (`VulkanContext`) : instance avec `VK_KHR_surface` + extension de surface de la plateforme (`VK_KHR_win32_surface`, `VK_KHR_xcb_surface` ou `VK_EXT_metal_surface`), sélection de l'adaptateur (`AdapterChoice` : GPU dédié > intégré > virtuel > CPU, puis version Vulkan), device logique avec `VK_KHR_swapchain`, file graphique, command pool et command buffer primaire (enregistré puis validé). Le contexte est créé puis libéré au démarrage ; la swapchain sera branchée en V2.
- **`ExtensionCatalog`** : extensions suivies (`VK_KHR_surface`, `VK_KHR_swapchain`, `VK_AMD_anti_lag`, `VK_NV_low_latency2`, `VK_EXT_hdr_metadata`, `VK_EXT_debug_utils`…), classées par rôle et par portée (instance/device).
- **`ProbeReport`** : résultat de la sonde, formatable (`chargeur Vulkan 1.4.359`, par adaptateur `[x] / [ ]` pour chaque extension suivie).
- Journal : `[XalVulkan] ...` via XalLib → SLF4J.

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
[XalVulkan] Contexte Vulkan V1 libéré (la swapchain sera branchée en V2)
```

Notes :

- Les extensions de **surface** (`VK_KHR_surface`, `VK_KHR_win32_surface`…) et `VK_EXT_debug_utils` sont des extensions **d'instance** (`vkEnumerateInstanceExtensionProperties`) ; `VK_KHR_swapchain`, `VK_AMD_anti_lag`, `VK_NV_low_latency2`… sont des extensions **de device**.
- LWJGL initialise Vulkan automatiquement (`org.lwjgl.vulkan.explicitInit=false`) : la sonde tolère un `VK.create()` déjà effectué et ne détruit que ce qu'elle a créé.
- `lwjgl-vulkan` (version exacte de la cible : 3.3.3 pour 1.21.11, 3.4.1 pour 26.1) est embarqué en Jar-in-Jar, car Minecraft ne le charge jamais.

## Feuille de route

| Étape | Contenu |
|---|---|
| **V0** | Sonde Vulkan (fait) |
| **V1** | Contexte Vulkan : instance, sélection du GPU, device logique, file de commandes, command pool (fait) |
| V2 | Swapchain sur la fenêtre du jeu (surface `VK_KHR_win32_surface`, échange d'images) |
| V3 | Backend de rendu derrière Blaze3D (pipeline de base, première image) |
| Ensuite | Compatibilité Sodium 0.8/0.9, shim OpenGL, latence (Anti-Lag 2 / Reflex), upscaling FSR |

## Développement

```powershell
./gradlew :1.21.11-fabric:build
./gradlew :26.1-fabric:build
./gradlew :1.21.11-fabric:runClient
```

## Structure

- `src/main/java/org/xaltar/xalvulkan/XalVulkan.java` : point d'entrée client (`ClientModInitializer`).
- `src/main/java/org/xaltar/xalvulkan/probe/VulkanProbe.java` : sonde LWJGL (instance, adaptateurs, extensions).
- `src/main/java/org/xaltar/xalvulkan/probe/ProbeReport.java` : données et formatage du rapport.
- `src/main/java/org/xaltar/xalvulkan/probe/ExtensionCatalog.java` : extensions Vulkan suivies.
- `src/test/java/org/xaltar/xalvulkan/probe/` : tests JUnit 5 de la logique pure.
