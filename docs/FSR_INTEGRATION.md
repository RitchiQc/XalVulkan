# Intégration FSR Redstone (4.1.2) et DLSS 4.5 — plan technique

> État : analyse (aucune ligne de code FSR/DLSS intégrée à ce jour). Voir le README pour l'existant (V0 → V4.4).

## 1. Constat sur le moteur Minecraft 26.4 (Vulkan natif)

- API de rendu : `com.mojang.renderpearl.api` — `GpuDevice`, `GpuSurface`, `CommandEncoder`, `RenderPass`, `RenderPassDescriptor`, `GpuTexture`, `GpuTextureView`, `GpuBuffer`, `GpuSampler`, `SpvModule`, pipelines…
- Cibles de rendu : `com.mojang.blaze3d.pipeline.RenderTarget` (`public int width`, `public int height`,
  `resize(int,int)`, `createBuffers(int,int)`, `blitAndBlendToTexture(GpuTextureView)`, `getColorTextureView()`,
  `getDepthTextureView()`, `copyColorFrom`, `copyDepthFrom`) et `MainTarget extends RenderTarget`
  (`createFrameBuffer(int,int)`, `allocateAttachments(int,int)`).
- **Aucune option ni classe de « render scale » / upscaling** n'existe dans 26.4 (seule la « Fullscreen Resolution »).
- Point de présentation : `blitAndBlendToTexture(...)` / passe finale du moteur (accès déjà exploité pour
  `VK_AMD_anti_lag` et `VK_NV_low_latency2` via les mixins `VulkanBackendAntiLagMixin`, `VulkanGpuSurfaceAntiLagMixin`,
  `VulkanDeviceAntiLagMixin` de XalOptimizer).

## 1bis. Fenêtre de versions (vérifié sur les jars 26.2 / 26.3 / 26.4)

| Version | Moteur | FSR Redstone possible | API notable |
|---|---|---|---|
| 1.21.11 | OpenGL | non (pas de Vulkan) | `GlStateManager`, pas de `MainTarget` Vulkan |
| 26.1 | OpenGL | non (pas de Vulkan) | idem |
| 26.2 | Vulkan expérimental (`preferredGraphicsBackend:"vulkan"`) | **oui** | `RenderTarget`: `width/height`, `resize(int,int)`, `createBuffers(int,int)`, `blitAndBlendToTexture(GpuTextureView, GpuTextureView)` (types `com.mojang.blaze3d.textures.*`) ; moteur `com.mojang.blaze3d.vulkan.*` ; pas de `copyColorFrom` |
| 26.3 | Vulkan (`com.mojang.renderpearl`) | **oui** | `blitAndBlendToTexture(2 args)` (types `com.mojang.renderpearl.api.textures.*`), + `copyColorFrom` |
| 26.4 | Vulkan par défaut | **oui** | `blitAndBlendToTexture(1 arg)` |

- Compatibilité croisée à gérer via Stonecutter : package des `GpuTextureView` (26.2 `blaze3d.textures` → 26.3+
  `renderpearl.api.textures`) et arité de `blitAndBlendToTexture` (2 args en 26.2–26.3, 1 arg en 26.4).
- 26.2/26.3 exigent `preferredGraphicsBackend:"vulkan"` dans `options.txt` (XalLauncher le gère via son mode graphique).
- Anti-Lag 2 (requis par FSR Frame Generation) déjà implémenté côté XalOptimizer sur 26.2–26.4.
- 1.21.11 et 26.1 : FSR Redstone impossible sans couche GL → VK complète (V5).

## 2. Ce que permettent réellement les bibliothèques

| | FSR 4.1.2 « Redstone » (SDK AMD FSR 2.4.0) | DLSS 4.5 (NVIDIA Streamline) |
|---|---|---|
| API | **Vulkan supporté « at feature parity with DX12 »** (Upscaling 4.1.2, Frame Generation 4.0.2, Swapchain 4.0.0/3.1.7, FSR 3.1.6) | Vulkan (Streamline 310.x) |
| GPU | RX 9000 / RX 7000 / RX 6000, Ryzen AI (modèle léger) | **RTX uniquement** (SR/DLAA toutes RTX, MFG 4×/6× RTX 50/40) |
| Latence | Anti-Lag 2 (SDK) — déjà implémenté côté XalOptimizer 26.2–26.4 | Reflex (`VK_NV_low_latency2`) — déjà implémenté côté XalOptimizer 26.2–26.4 |
| Hors sujet ici | FSR Ray Regeneration (RDN), Radiance Caching (DX12) | — |

→ Sur la machine de dev (RX 9070 XT), **seul FSR Redstone peut tourner** ; DLSS 4.5 est une branche à coder
(détection GPU + Streamline) mais **non testable sans RTX**.

## 3. Pourquoi l'upscaling n'apporte rien aujourd'hui

XalVulkan V3.2–V4.4 lit la frame **OpenGL pleine résolution** (`glReadPixels`, 854×480) puis la dégrade en 427×240
pour la reconstruire : aucun pixel de moins est rendu par le jeu, donc **aucun FPS gagné** (cf. limite documentée).
Un upscaler n'est utile que si **le jeu rend moins de pixels**.

## 4. Architecture cible (26.2–26.4, Vulkan natif)

1. **Render scale** : mixin sur `MainTarget` / `RenderTarget` (`resize`, `createFrameBuffer`) pour allouer la cible
   principale à `window × facteur` (0,5–0,85), en gardant `Window` comme référence d'affichage (les matrices sont en
   NDC, le GUI suit ; le blit final agrandit).
2. **Passe d'upscale** : remplacer le blit final par
   - **FSR Upscaling 4.1.2** (SDK AMD, Vulkan) : `ffxCreateContextDescUpscale` + `ffxDispatchDescUpscale` sur
     l'image réduite → image de swapchain (avec profondeur/motion vectors si le moteur les expose : `getDepthTextureView()` est là) ;
   - **FSR Frame Generation 4.0.2** (swapchain) + Anti-Lag 2 (déjà actif) ;
3. **DLSS 4.5** : même point d'insertion via Streamline (SR/DLAA/MFG + Reflex), activé si GPU NVIDIA détecté, sinon FSR.
4. **1.21.11 → 26.1 (OpenGL)** : nécessite la couche GL → VK complète (V5). Différé.

## 5. Prérequis techniques

- **SDK AMD FSR 2.4.0 « Redstone »** (DLL + shaders binaires signés) : à intégrer via un pont natif
  (JNI C/C++ ou **FFM Java 25** disponible sur 26.1+) ; vérifier les termes de redistribution (DLL à placer à côté du
  loader ; Adrenalin 26.10.1+ fournit aussi les DLL via le driver : « SDK-driver communication »).
- Accès au `VkDevice`, au `VkQueue` et à l'image de swapchain du moteur 26.4 : déjà utilisés par les mixins
  Anti-Lag/Reflex de XalOptimizer (mêmes classes `com.mojang.renderpearl.backend.vulkan.*`).
- Frame generation : sans motion vectors, le mode « swapchain » (extrapolation) reste qualitativement inférieur ;
  les motion vectors du moteur (s'ils sont exposés) seraient à récupérer.
- Mesure : instrumentation FPS/GPU (XalLib `metrics` ou `GpuQuery` de renderpearl).

## 6. Étapes

| Étape | Livrable | Testable sur RX 9070 XT |
|---|---|---|
| A | Render scale 26.4 (sans upscaler) : `MainTarget` réduit + blit bilinéaire, mesure des FPS | oui |
| B | Pont natif FSR API (Vulkan) + FSR Upscaling 4.1.2 à la place du blit | oui |
| C | FSR Frame Generation 4.0.2 + vérification Anti-Lag 2 | oui |
| D | Branche DLSS 4.5 (Streamline), détection GPU, repli FSR | non (RTX requis) |
| E | 1.21.11–26.1 : couche GL → VK (V5) puis mêmes passes | oui (plus tard) |
