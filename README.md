# XalVulkan

Backend Vulkan pour **Minecraft Java 1.21.11 → 26.1.x** (Fabric), développé par **Xaltar Studio**.
Il s'appuie sur la bibliothèque maison [XalLib](https://github.com/RitchiQc/XalLib) (imbriquée en Jar-in-Jar : aucune dépendance externe à installer, pas même Fabric API).

> Licence : **PolyForm Shield 1.0.0** (voir [LICENSE.md](LICENSE.md) et [NOTICE](NOTICE)).

Minecraft 26.2 a introduit un moteur Vulkan natif (encore expérimental en 26.2–26.3, par défaut en 26.4). XalVulkan couvre les versions antérieures (1.21.11 et 26.1.x), qui n'ont qu'OpenGL.

## État actuel — V4.4 (passe compute EASU + RCAS)

- Socle multi-version : 2 cibles Stonecutter (`1.21.11`, `26.1`), un jar par cible.
- `fabric.mod.json` minimal : `fabricloader`, `minecraft`, `java` uniquement.
- **V0 — sonde** (`VulkanProbe`) : instance LWJGL (`VK.create()`), énumération des adaptateurs, de leur version d'API et de leurs extensions (instance + device), journalisation du rapport puis destruction. **Aucun effet sur le rendu** : le jeu reste en OpenGL.
- **V1 — contexte** (`VulkanContext`) : instance avec `VK_KHR_surface` + extension de surface de la plateforme (`VK_KHR_win32_surface`, `VK_KHR_xcb_surface` ou `VK_EXT_metal_surface`), sélection de l'adaptateur (`AdapterChoice` : GPU dédié > intégré > virtuel > CPU, puis version Vulkan), device logique avec `VK_KHR_swapchain`, file graphique, command pool et command buffer primaire. Le contexte reste ouvert pour la swapchain.
- **V2 — swapchain** (`VkSurface`, `Swapchain`, mixin `MinecraftMixin`) : au premier tick, le handle de la fenêtre GLFW (`Window.handle()`) est transmis ; sous Windows le HWND est obtenu par `glfwGetWin32Window` puis `vkCreateWin32SurfaceKHR`. La swapchain choisit son format (`B8G8R8A8_UNORM` en priorité), son mode de présentation (`MAILBOX` puis `FIFO`) et sa taille (`SwapchainChoice`, logique pure testée), crée images, sémaphores et fence. `clearAndPresent()` acquiert une image, l'efface en violet Xaltar (`#8b5cf6`) puis la présente.
- **V3 — premier rendu** (`ShaderCompiler`, `TriangleRenderer`) : shaders GLSL 450 compilés en SPIR-V à l'exécution via `lwjgl-shaderc` (embarqué en Jar-in-Jar), render pass, image views, framebuffers, pipeline graphique (vertex input vide, `TRIANGLE_LIST`, viewport/scissor dynamiques, pas de cull, pas de blend), triangle dégradé animé par push constant `time`.
- **V3.1 — boucle de présentation** (`FlipFrameMixin`) : `RenderSystem.flipFrame` est intercepté (deux signatures, Stonecutter `//? if <26.1`) ; la frame Vulkan est présentée **à chaque frame** à la place du flip OpenGL.
- **V3.2 — composition OpenGL → Vulkan** (`FrameCompositor`) : à chaque `flipFrame`, la frame rendue par Minecraft en OpenGL est lue avec `glReadPixels` dans un **staging buffer** mappé (`HOST_VISIBLE | HOST_COHERENT`), copiée (`vkCmdCopyBufferToImage`) dans une **texture Vulkan** `R8G8B8A8_UNORM` (`DEVICE_LOCAL`), échantillonnée par un sampler linéaire via un **descriptor set** (`COMBINED_IMAGE_SAMPLER`) et affichée par un **quad plein écran** — la swapchain Vulkan présente donc l'image réelle du jeu.
- **V4 — chaîne d'upscaling en deux passes** (`FrameCompositor` avec facteur d'échelle) : quand `XALVULKAN_SCALE` (ou `-Dxalvulkan.scale=`) est inférieur à 1 (0,25 à 1,0), une **cible de rendu interne réduite** (`largeur × facteur`, format `R8G8B8A8_UNORM`, `COLOR_ATTACHMENT | SAMPLED`, `finalLayout SHADER_READ_ONLY_OPTIMAL`) est créée avec son render pass, son framebuffer, un second pipeline (layout partagé) et un **second descriptor set** : la passe A réduit la source dans la cible interne, la passe B l'agrandit vers la swapchain (échantillonnage linéaire). 1,0 = composition directe V3.2. C'est la structure d'un FSR spatial (réduction + reconstruction) et le point d'insertion du vrai FidelityFX.
  - **Orientation** : l'image lue par `glReadPixels` a son origine en bas, donc la passe qui la lit utilise des UV inversés (`VERTEX_SHADER`, `v = 1 − …`) ; la cible réduite étant déjà à l'endroit, la passe d'agrandissement utilise des UV directs (`VERTEX_SHADER_DIRECT`, `v = (y+1)/2`). Appliquer l'inversion deux fois retournait l'image (corrigé en 0.7.1, garde-fou `FrameCompositorShaderTest`).
- **V4.1 — upscaler spatial avec netteté adaptative** : en mode upscale (échelle < 1), la passe d'affichage utilise le fragment shader `UPSCALE_FRAGMENT_SHADER` : 5 taps (centre + 4 voisins à ±1 texel source), contraste local `|centre − flou|`, renforcement borné entre le min et le max des 5 taps (principe RCAS, sans halos). Les tailles source et cible sont transmises par push constant (stage fragment). C'est l'implémentation maison ; le vrai FidelityFX (FSR 3.1 EASU+RCAS puis FSR 4.1.2) reste à brancher sur ce même point d'insertion.
- **V4.2 — upscale bicubique + netteté paramétrable** : le centre est échantillonné en **bicubique Catmull-Rom (16 taps**, poids séparables `cubicWeights`), puis netteté adaptative bornée min/max avec une force réglable (`XALVULKAN_SHARPEN` / `-Dxalvulkan.sharpen`, 0 à 1, défaut 0,5) transmise dans la push constant (20 octets : `sourceSize`, `targetSize`, `sharpness`).
  - État de l'intégration FidelityFX : le portage GLSL public (`agyild/FSR.glsl`, base AMD MIT) est passé en **compute shaders 64 threads** (tuiles 16×16) et le SDK FidelityFX demande sa chaîne native + shaders SPIR-V précompilés ; l'intégration du vrai EASU/RCAS (puis FSR 3.1/4.1.2) nécessitera une passe compute (V4.3).
- **V4.4 — passe compute EASU + RCAS** (`EasuStage`) : en mode upscale, la chaîne devient *downscale (graphique) → **EASU compute** → RCAS (graphique) → swapchain*.
- **V4.5 — lecture de la frame OpenGL sans blocage** (`FrameCompositor.Readback`) : double tampon de **PBO** (`GL_PIXEL_PACK_BUFFER`, `GL_STREAM_READ`) — `glReadPixels` écrit dans le PBO courant pendant que le PBO de la frame précédente est mappé (`glMapBufferRange`) et copié dans le buffer de staging Vulkan. Une frame de latence en plus, plus de synchronisation GPU/CPU par image. Repli automatique sur la lecture synchrone si `GL_PIXEL_PACK_BUFFER` ou `glMapBufferRange` manquent, ou en cas d'erreur GL ; PBO libérés à la fermeture du compositeur.
  - `EasuStage` : image de sortie pleine résolution `R8G8B8A8_UNORM` (`STORAGE_BIT | SAMPLED_BIT`, `DEVICE_LOCAL`), layout compute (binding 0 = `COMBINED_IMAGE_SAMPLER` source réduite, binding 1 = `STORAGE_IMAGE` destination), push constant 20 octets (stage compute), **pipeline compute** (shader GLSL `local_size 16×16`), dispatch `ceil(w/16) × ceil(h/16)`.
  - Shader EASU-like : filtre **Lanczos2 4×4** pondéré avec **anisotropie orientée par le gradient local** (support allongé le long de la tangente au contour, resserré en travers) — approche « edge-adaptive » inspirée d'EASU, écrite maison.
  - Synchronisation : barrière mémoire `COLOR_ATTACHMENT_OUTPUT → COMPUTE_SHADER`, transition `UNDEFINED → GENERAL`, `vkCmdDispatch`, transition `GENERAL → SHADER_READ_ONLY_OPTIMAL`, puis passe graphique finale **RCAS** (`RCAS_FRAGMENT_SHADER`, 5 taps, non linéaire) vers la swapchain.
  - Pool de descripteurs : 4 sets (`COMBINED_IMAGE_SAMPLER` ×4, `STORAGE_IMAGE` ×1).
- **V4.3 — redimensionnement de fenêtre** : à chaque frame, la taille du framebuffer GLFW est comparée à celle de la swapchain ; en cas de changement, le device attend l'inactivité (`VulkanContext.waitIdle()`), le compositeur et la swapchain sont fermés puis recréés à la nouvelle taille (et le renderer actif reconstruit : compositeur ou triangle). Un test automatique (`-Dxalvulkan.resizeTest=true` / `XALVULKAN_RESIZETEST=true`) redimensionne la fenêtre à 1024×600 à la frame 300.
- **V5.0 — composition automatique et bascule à chaud (0.15.x)** : `-Dxalvulkan.compose=auto` n'active la composition que si `XALVULKAN_SCALE < 1` (upscale) — la composition 1:1 n'apporte rien à l'image et coûte 0,45–0,55 ms/frame, donc les shaderpacks Iris restent en **flip OpenGL natif** (0.15.3). `-Dxalvulkan.compose=auto-shaders` conserve l'ancien comportement (composition à chaud quand un shaderpack est actif). Sondage **basé sur le temps** (100 ms) avec temporisation de 500 ms après le dernier changement du fichier ; à la coupure, la swapchain + la surface Vulkan sont détruites pour rendre la fenêtre au flip OpenGL (recréées à la prochaine activation). Compteur `Rendu OpenGL natif : N FPS (X.XX ms/frame)` en flip natif.
- **Socle du backend Vulkan natif (`nativevk`, Phases 0–1, 0.15.x)** : `PipelineKey` (clé d'état fixe du cache PSO), `VertexLayout` (flux de sommets : stride, attributs, décalages), `GlslToSpirv` (réécriture `#version 450` + shaderc), `PipelineCacheStore` (cache disque SHA-256), `TransientArena` (allocateur linéaire aligné), `GlCoverage` (journal de couverture GL), `NativePipelines` (pipeline graphique depuis une `PipelineKey` + `VertexLayout`), `NativeResources` (buffers GPU + `write` mappé, images 2D + vue, sampler linéaire, choix du type mémoire), `NativeDescriptors` (layouts/pools/sets + écriture image-sampler), `NativeTrianglePresenter` (rendu natif d'un triangle : buffer de sommets → pipeline → `vkQueuePresentKHR`), `NativeTexturedQuadPresenter` (quad texturé natif : image 64×64 uploadée par staging + sampler + set `COMBINED_IMAGE_SAMPLER` + pipeline position/UV, présentation swapchain, **texture ré-uploadée par frame dans la même soumission que le draw** — `renderAndPresent(byte[])` : `SHADER_READ_ONLY → TRANSFER_DST → copie → SHADER_READ_ONLY`, damier défilant cadencé sur le **temps** (32 px/s, `patternPhase(nanos)`, 16 phases en cache), sémaphores de présentation par image et **aucun `vkQueueWaitIdle` par frame** (attente du fence de la soumission précédente, présentation non bloquante) ; **blit dynamique natif** avec `-Dxalvulkan.native.source=game` : texture à la taille de la swapchain alimentée par la frame du jeu lue en OpenGL (`FrameCompositor.Readback` PBO, `frame du jeu` stockée de bas en haut → `VERTICES_BOTTOM_UP`, lecture écrite **directement dans le staging mappé** du presenter puis `renderAndPresentStaged()` — une seule copie de frame) ; démo active sous `-Dxalvulkan.native=true -Dxalvulkan.frame=true`) ; test de fumée `-Dxalvulkan.native=true` (pipeline + buffer + image + sampler créés/détruits sur le GPU).
- **Backend Vulkan natif Blaze3D (Phases 2.0-2.1, 1.21.11)** : package `org.xaltar.xalvulkan.blaze` — `VkBlazeDevice` (`GpuDevice`) et `VkBlazeEncoder` (`CommandEncoder`), render passes `BlazePass`, pipelines compiles depuis `RenderPipeline` (patch GLSL vers SPIR-V, remap de profondeur), `BlazePresenter` (blit plein ecran vers la swapchain XalVulkan). Le device est installe par le mixin `RenderSystemInitMixin` a la fin de `RenderSystem.initRenderer` (avant toute ressource GPU) ; les buffers statiques de `RenderSystem`, `DynamicUniforms` et le `SamplerCache` sont re-heberges sur Vulkan. Activation : `-Dxalvulkan.blaze=vulkan` ; `-Dxalvulkan.blaze=auto` reste en OpenGL au demarrage si un shaderpack Iris est actif (changer exige un redemarrage) ; `-Dxalvulkan.blaze.flipv=false` / `zremap=false` pour desactiver les compensations. Toute erreur Vulkan declenche `Blaze.fail()` et un repli OpenGL immediat. Package et mixin exclus du build 26.1. Depuis 0.19.5, l'encodeur est serialise par un verrou (reload worker / render thread), les ressources GPU sont detruites de facon differee et les uploads/passes sont soumis frequemment pour eviter les TDR ; traces detaillees uniquement avec `XALVULKAN_BLAZE_TRACE=1`. Depuis 0.19.7, le rendu du menu est operationnel : buffers mappes en ordre natif (`ByteBuffer.duplicate()` repasse en BIG_ENDIAN, corrige dans `mapBuffer`), `zRemap` opt-in (`XALVULKAN_BLAZE_ZREMAP`), discard de `gui.fsh` retabli par defaut en 0.19.14 (`XALVULKAN_BLAZE_NODISCARD` pour le neutraliser), imports `#moj_import` resolus et blocs uniform des shaders ajoutes au layout. Depuis 0.19.12, le redimensionnement de fenetre est stable : l'encodeur est publie dans `Blaze.encoder(...)` (les destructions differees etaient des no-op -> fuite VRAM -> `DEVICE_LOST`), le clear de profondeur passe par le layout `GENERAL` (le layout `TRANSFER_DST` est interdit pour les formats depth/stencil), le suivi de layout repart d'`UNDEFINED` a chaque creation d'image (handles `VkImage` recycles par le driver), `BlazePresenter` gere `OUT_OF_DATE`/`SUBOPTIMAL` a l'acquire et au present, et `beforeSwapchainClose` libere les caches lies a la swapchain avant sa destruction ; test automatique `XALVULKAN_BLAZE_RESIZETEST`, journal circulaire `%TEMP%/xal-blaze-ring.txt` au premier echec. Depuis 0.19.13, l'entree dans le monde est debloquee : support des uniforms `TEXEL_BUFFER` (`VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER` + `VkBufferView` `R32_SINT`, ex. `CloudFaces` du pipeline `clouds`), renommage de l'identifiant GLSL `sampler` (mot-cle reserve en GLSL 450, utilise comme parametre dans `terrain.fsh`) en `xalSampler`, ajout automatique des samplers declares dans les shaders mais absents de la `RenderPipeline` (`Sampler1`/`Sampler2` de `entity.vsh`), stage flags `VERTEX | FRAGMENT` pour tout le set 0, et `flipFrame` ne court-circuite plus que `glfwSwapBuffers` (le reste du corps s'execute : `RenderBuffers.endFrame`, `DynamicUniforms.nextFrame`, FPS, `glfwPollEvents`). Depuis 0.19.14 : eclairage du monde corrige (`UV1`/`UV2` de type `SHORT` mappes en `R16G16_SINT` et non plus SNORM : les shaders les lisent en `ivec2`, la lightmap etait lue a (0,0) et les entites rendues noires), soumission par lots des render passes (`passDone`, 64 passes par soumission au lieu d'un `vkQueueWaitIdle` par passe), pool de descripteurs porte a 65536 sets (reprise par soumission forcee s'il est epuise), et `discard` GLSL retabli (crosshair). Depuis 0.19.15 : le buffer de copie des uniformes n'est plus ecrase quand il deborde (nouveau buffer de 16 Mo au lieu d'un retour a l'offset 0 qui corrompait les draws deja enregistres par le lotissement) et il est reutilise d'une frame a l'autre (aucune allocation par frame). Depuis 0.19.16 : les `#define` des `RenderPipeline` (`ShaderDefines.asSourceDirectives()` : `ALPHA_CUTOUT`, `EMISSIVE`, `NO_OVERLAY`, `APPLY_TEXTURE_MATRIX`...) sont injectes dans les shaders compiles (sans eux, pas de `discard` cutout sur l'herbe/les feuilles et `lightMapColor` noir sur les icones d'items du GUI). Depuis 0.19.17 : les locations inter-etapes du fragment sont deduites du vertex patche avec ses defines (corrige les entites invisibles avec `PER_FACE_LIGHTING`) et il n'y a plus d'ecriture de profondeur pour les pipelines sans depth test (le GUI ne masque plus les icones 3D de l'inventaire). Depuis 0.19.18 : les buffers reecrits par `writeToBuffer` pendant la frame (buffer "immediate" partage par toutes les entites/items) sont ombres dans l'arene de la frame et bindex avec offset (`setVertexBuffer`/`setIndexBuffer`), car le lotissement empechait de lire le bon contenu entre deux ecritures. Depuis 0.19.19 : le contournement qui forcait `texelFetch(Sampler2, UV2 / 16, 0)` a `vec4(1.0)` est desactive par defaut (la lightmap reelle est utilisee par les entites et les items ; `XALVULKAN_BLAZE_NOLIGHTMAP` pour le reactiver).
- **Présentation asynchrone (0.19.74)** : le backend Blaze3D Vulkan transfère `vkAcquireNextImageKHR`, le blit de présentation, `vkQueueSubmit` et `vkQueuePresentKHR` à un thread dédié `xalvulkan-present` (désactivable par `-Dxalvulkan.blaze.presentThread=false`) afin de retirer les ~175 µs/frame de présentation du thread de rendu ; `presentThreadUs` est publié dans `%TEMP%\xal-perf.txt`.
- **Correctifs 0.19.75** : laisses/leads des wandering traders (le qualificateur `flat` de `rendertype_leash.vsh` empechait le fragment de retrouver l'emplacement de `vertexColor`), icones GUI (clear de region en Y miroir), robustesse de la presentation asynchrone (fence des jobs non soumis, bascule en presentation synchrone au lieu du repli OpenGL) et ombres des buffers mappes GUI/items (seuil 512 Kio, un snapshot par ecriture CPU et par slot).
- **Correctifs 0.19.76** : plus de repli OpenGL en cours de partie (il causait `ClassCastException BlazeTextureView → GlTexture`) ; sur `VK_ERROR_DEVICE_LOST`, le backend recree le device logique Vulkan, re-lie textures/vues/buffers/samplers vivants, reconstruit la swapchain et relance un reload des ressources (3 recuperations max / 2 min, sinon arret propre sans crash) ; anneau de diagnostic structurel (512 entrees, sans spam textures) et crochet `-Dxalvulkan.blaze.fakelost=N` pour tester la recuperation.
- **Correctifs 0.19.77** : icones des items enchantes qui disparaissaient de l'inventaire/la hotbar lorsque le modele du joueur tient un objet enchante (le cache de descriptor sets ignorait le handle des buffers d'uniformes dynamiques : les buffers `Projection` de meme taille — monde, entite GUI, items atlas — partageaient le meme set et le bake `glint` de l'atlas heritait d'une mauvaise projection) ; la cle inclut le handle du buffer. Trace `XALVULKAN_BLAZE_GTRACE=1` pour le bake GUI/atlas.
- **Correctifs 0.19.78** : suppression du drain GPU en pleine frame (`PASS_BATCH` 64 → 512, car une frame de jeu en compte ~74 : chaque frame etait soumise en deux fois avec `vkQueueWaitIdle` au milieu) ; reglable par `-Dxalvulkan.blaze.passbatch=N` (ou `XALVULKAN_BLAZE_PASSBATCH`).
- **Correctifs 0.19.79** : CPU de la voie de commande (etat par buffer sans maps boxees, barriere de staging unique par frame au lieu d'une par copie, cache de descriptor sets a cle primitive, fast-paths render pass/framebuffer/attachments/labels, `dirty` evite si liaison inchangee) ; A/B `-Dxalvulkan.blaze.nostageuniform` (ecriture directe sans staging).
- **Correctifs 0.19.80** : fusion des render passes consecutives sur la meme cible sans clear (la VkRenderPass reste ouverte entre passes logiques, etat lie herite, scissor remis plein cadre) ; `writeToBuffer` ecrit par defaut directement dans la memoire + arene d'ombres du slot pour les buffers vertex/index (plus de `vkCmdCopyBuffer` de staging par draw) ; A/B `-Dxalvulkan.blaze.stageuniform` pour retrouver l'ancien chemin staging.
- **Correctifs 0.19.81** : cache de descriptor sets persistant entre frames (invalide sur destruction texture/buffer/sampler, reset differe du pool) ; cache de snapshots d'uniformes dans les passes fusionnees ; uploads d'index identiques sans nouvelle ombre/bind ; `nvkCmdBindVertexBuffers` brut.
- **Correctifs 0.19.82** : ombre d'index a capacite (reutilisation + extension en place sur prefixe identique, `idxReuse` dans `xal-shadowperf.txt`) pour sauter les binds d'index herites des passes fusionnees.
- **Correctifs 0.19.83** : dumps de trace par passe de `BlazePass` (hex 32 octets, binds, scissor, draw) conditionnes a `traceEnabled` (ils repartaient a zero a chaque passe et coutaient ~1 us par bind) ; diagnostic `-Dxalvulkan.blaze.bindtime` (`vbindPreUs`/`vbindNativeUs` dans `xal-perf.txt`).
- **Correctifs 0.19.84** : crash natif `amdvlk64.dll` au `vkCreateFramebuffer` pendant le bake des sprites animes des atlas (reload/join serveur) — `forget(image)` par image et ordonne (framebuffers -> vues d'attachment), destruction d'une texture en un seul bloc differe (framebuffers -> vues -> image -> memoire), cleanup/destructions uniquement sur le thread de rendu (`awaitUploadSafety` n'execute plus `cleanupSlot` sur les threads ouvriers Sodium), verrou de frame sur `beginReusablePass`/`invalidateDescriptors`/`forgetBuffer`/`cleanupSlot`, `BlazeSampler.close()` differe, layouts en `ConcurrentHashMap` ; diagnostic `-Dxalvulkan.blaze.handlecheck` (registres de handles vivants, refus propre avant le driver).
- **Correctifs 0.19.85** : crash natif `amdvlk64.dll` au `vkCmdEndRenderPass` (double fin d'une render pass fusionnee) — `deferredPass` et `lingeringPass` pouvaient designer la meme passe (Sodium reutilisable fusionne dans la passe Blaze3D differee) ; un upload differe executait `frame()` -> `finalizeDeferredPass()` et terminait une deuxieme fois la VkRenderPass. `BlazePass.markEnded()` + nettoyage des alias dans `endPassNow` avant les uploads differes, compteur `doubleEndSkip` dans `xal-perf.txt`.
- **Correctifs 0.19.86** : rendu des fissures de minage (`pipeline/crumbling`) — `BlazePipelines` ignorait le depth bias declare par `RenderPipeline` (`getDepthBiasScaleFactor`/`getDepthBiasConstant`, ex. -1/-10 pour `crumbling`, aussi `text_intensity`, `text_polygon_offset`, `world_border`), d'ou z-fighting des quads de crack avec la face du bloc ; `depthBiasEnable` + facteurs slope/constant sont desormais appliques a l'etat de rasterisation Vulkan. Diagnostic Sodium : `-Dxalvulkan.sodium.uplogtrace` (copies `copyBufferSubData` et passes de terrain dans `xal-sodium-uplog.txt`), compteurs `stageCopy`/`sodCopy` dans `xal-perf.txt` et `fills`/`reuses` dans `xal-sodiumperf.txt`.
- **Limites connues du backend Blaze3D (2.2)** : pas de bascule a chaud GL/Vulkan (redemarrage requis) ; `gl_FragCoord` garde l'origine Vulkan (haut-gauche) ; captures `copyTextureToBuffer` synchrones ; `VK_AMD_anti_lag` pas encore branche ; `USAGE_UNIFORM_TEXEL_BUFFER` supporte depuis 0.19.13 (vue `R32_SINT` unique en cache par buffer, pas encore de format configurable).
- **Règles d'activation du backend Blaze3D (0.19.57-0.19.59)** : `-Dxalvulkan.blaze=vulkan` (alias `true|on|1|force|always`) force le backend Vulkan (redémarrage requis) ; `-Dxalvulkan.blaze=auto` reste en OpenGL au démarrage si un shaderpack Iris est actif **ou** si un mod au renderer de terrain OpenGL-only est chargé (`sodium` 0.8.x, `voxy`) — Sodium 0.8.x et Voxy n'ont pas de renderer Vulkan en 1.21.x. `-Dxalvulkan.blaze.force=true` ignore ces garde-fous (tests). Pour tester le mode Vulkan : instance sans Sodium ni Voxy (rendu des chunks vanilla via Blaze3D).. Depuis 0.19.64, le module Sodium-Vulkan couvre aussi les staging buffers mappes de Sodium (`createImmutableBuffer`/`mapBuffer` en vue directe sur la memoire hote Vulkan) : `-Dxalvulkan.blaze=vulkan -Dxalvulkan.blaze.sodium` rend le terrain de Sodium en Vulkan natif (toujours en opt-in, `sodium` reste dans le garde-fou `auto`). Depuis 0.19.65, la vue mappee est remise en ordre natif (`ByteOrder.nativeOrder()`) : les indices u32 du `SharedQuadIndexBuffer` ne sont plus ecrits en gros-boutiste, les blocs SOLID/CUTOUT s'affichent. Depuis 0.19.67, les clears complets utilisent loadOp=CLEAR dans la render pass, les passes Sodium peuvent etre fusionnees quand la cible est identique, la swapchain demande minImageCount+2 images et `-Dxalvulkan.blaze.gputime=1` (ou `XALVULKAN_BLAZE_GPUTIME=1`) ecrit les temps GPU par render pass dans %TEMP%/xal-gputime.txt (xal-perf.txt gagne gpuUs, frameCpuUs, presentCallUs, sodiumMerge et les totaux par categorie). Depuis 0.19.66, le backend Blaze3D pipeline jusqu'a 2 frames en vol (2 command buffers, 2 fences, 2 pools de descripteurs, arenes staging/snapshot par slot ; la presentation ne bloque plus sur le fence GPU, attendu seulement a la reutilisation du slot), les barrieres d'images sont ciblees par stage/access au lieu d'ALL_COMMANDS, les destructions/recyclages de buffers sont differes par slot, les copies CPU Sodium n'attendent les frames en vol que lors d'un upload reel, et %TEMP%/xal-perf.txt rapporte msFrame a 2 decimales, msMax, slotWaitUs, sodiumUs et les compteurs waitCalls/waitCopy/waitPass/waitUp/waitPool. Depuis 0.19.69, 3 frames Vulkan sont en vol par defaut (`XALVULKAN_BLAZE_SLOTS` 2–4), la passe Sodium solid est compilee sans `discard` (early-Z, variantes par passe), le brouillard est precalcule en UBO (`FogParams`), `BlazePass` deduplique les binds vertex/index, `xal-sodiumperf.txt` donne regions/draws/indices Sodium par passe et `xal-perf.txt` inclut `slots`. Options JVM : `-Dxalvulkan.blaze.slots=2|3|4` (defaut 3), `-Dxalvulkan.sodium.flat=1`, `-Dxalvulkan.sodium.nofog=1`, `-Dxalvulkan.sodium.notex=1`. Depuis 0.19.71, les attentes CPU sont separees (`slotOpenWaitUs`, `uploadWaitUs`, `uploadWaits`), les copies Sodium passent par un `vkCmdCopyBuffer` staging ordonne (plus d'attente des slots), les buffers Sodium peuvent etre alloues en memoire device-local via `-Dxalvulkan.blaze.devicebuffers=1` (opt-in de test, `=0` par defaut), et le terrain Sodium utilise une matrice `MVP` precalculee (UBO 128 octets). `-Dxalvulkan.blaze.stagingcopy=0` desactive la copie GPU staging Sodium si besoin. Depuis 0.19.72, seuls les buffers de geometrie/index STATIC_DRAW sont device-local (staging/streaming en memoire hote), avec repli automatique memoire hote si l'allocation device-local echoue ; `-Dxalvulkan.blaze.images=1..4` et `-Dxalvulkan.present=immediate|mailbox|fifo` servent aux A/B swapchain/presentation. Depuis 0.19.73, la swapchain utilise par defaut minImageCount+3 images, Sodium reutilise des buffers directs persistants pour les binds/push constants, BlazePresenter reutilise ses structures Vulkan, et `xal-perf.txt` expose `lockWaitUs`/`lockWaits`.
- **Pont public `BlazeVulkanBridge` (0.19.58)** : expose le device (`instance/physicalDevice/device/graphicsQueue/graphicsQueueFamily`), `frameCommandBuffer()`, la cible courante (`target()` = VkImage/VkImageView/formats couleur + profondeur), les conversions `vkImage/vkImageView/vkFormat` des `BlazeTexture` et une **fenêtre de rendu externe** `beginExternal(label)`/`close()` (dynamic rendering, `VK_KHR_dynamic_rendering` activée si disponible) : un renderer tiers peut dessiner dans la frame XalVulkan entre deux render passes, sans second device ni interop GL. 0.19.60-0.19.61 : **module Sodium-Vulkan** (`SodiumVkCommandList` : buffers/CommandList de Sodium sur Vulkan ; `SodiumVkTerrains` : terrain Sodium rendu en Vulkan natif — pipeline par passe, atlas + lightmap, draws indirects, mixin `DefaultChunkRenderer`), actif seulement avec `-Dxalvulkan.blaze.sodium` (en cours de validation).
- **`ExtensionCatalog`** : extensions suivies (`VK_KHR_surface`, `VK_KHR_swapchain`, `VK_AMD_anti_lag`, `VK_NV_low_latency2`, `VK_EXT_hdr_metadata`, `VK_EXT_debug_utils`…), classées par rôle et par portée (instance/device).
- **`ProbeReport`** : résultat de la sonde, formatable (`chargeur Vulkan 1.4.359`, par adaptateur `[x] / [ ]` pour chaque extension suivie).
- Journal : `[XalVulkan] ...` via XalLib → SLF4J.

> Limites V4 :
> - la surface Vulkan n'est implémentée que pour **Windows** (`VK_KHR_win32_surface`) ; sous Linux/macOS la swapchain est ignorée avec un message explicite, sans impact sur le jeu ;
> - les modes qui présentent une image Vulkan (clear mauve, triangle, composition, upscale) recouvrent la fenêtre du jeu, qui partage le même HWND que le contexte OpenGL : ils sont désactivés par défaut (`XALVULKAN_DEMO`, `XALVULKAN_FRAME`, `XALVULKAN_COMPOSE` / `-Dxalvulkan.*`, plus `XALVULKAN_SCALE` pour le facteur) ; sans eux, la surface et la swapchain sont créées et journalisées mais rien n'est présenté ;
> - **qualité de l'upscale (`XALVULKAN_SCALE` < 1, expérimental)** : à 0,5 l'image est très dégradée, surtout le texte du GUI (427×240 → 854×480) ; l'upscaler est **maison** (Lanczos2 anisotrope + netteté) et non le vrai EASU/RCAS de FidelityFX ; et comme `glReadPixels` lit toujours la pleine résolution, **aucun FPS n'est gagné** — c'est une démonstration de la chaîne, pas une optimisation. La composition à 1,0 (défaut) est pixel-perfect. Un upscale utile suppose de réduire réellement le rendu du jeu (V5) avec un vrai FSR.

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

Composition OpenGL → Vulkan V3.2 (`XALVULKAN_COMPOSE=true`) :

```
[XalVulkan] Rendu V3.2 : compositeur 854x480, texture R8G8B8A8_UNORM 1639680 octets par frame
[XalVulkan] Rendu V3.2 : composition OpenGL → Vulkan active (flipFrame intercepté)
[XalVulkan] Rendu V3.2 : 600 frames composées (OpenGL → Vulkan)
[XalVulkan] Rendu V3.2 : 1200 frames composées (OpenGL → Vulkan)
[XalVulkan] Rendu V3.2 : 1800 frames composées (OpenGL → Vulkan)
```

L'image du jeu reste visuellement identique (blit 1:1), mais elle est désormais lue depuis OpenGL, copiée dans une texture Vulkan et présentée par la swapchain Vulkan (~60 fps) — c'est la base des post-traitements (upscaling FSR, filtres).

Upscaling V4 (`XALVULKAN_COMPOSE=true` + `XALVULKAN_SCALE=0.5`) :

```
[XalVulkan] Rendu V3.2 : compositeur 854x480, texture R8G8B8A8_UNORM 1639680 octets par frame, upscale 0.5 (rendu interne 427x240 → 854x480)
[XalVulkan] Rendu V3.2 : composition OpenGL → Vulkan active (flipFrame intercepté)
[XalVulkan] Rendu V3.2 : 600 frames composées (OpenGL → Vulkan)
[XalVulkan] Rendu V3.2 : 1200 frames composées (OpenGL → Vulkan)
[XalVulkan] Rendu V3.2 : 1800 frames composées (OpenGL → Vulkan)
```

La frame passe par une cible interne 427×240 puis est agrandie en 854×480 : l'image est visuellement adoucie, ce qui valide la chaîne réduction + reconstruction (structure d'un FSR spatial).

Passe compute EASU + RCAS V4.4 (`XALVULKAN_COMPOSE=true`, `XALVULKAN_SCALE=0.5`, `XALVULKAN_SHARPEN=0.8`) :

```
[XalVulkan] Rendu V3.2 : compositeur 854x480, …, upscale 0.5 (rendu interne 427x240 → 854x480, EASU compute + RCAS, netteté 0.8)
[XalVulkan] Rendu V3.2 : composition OpenGL → Vulkan active (flipFrame intercepté)
[XalVulkan] Rendu V3.2 : 600 frames composées (OpenGL → Vulkan)
…
[XalVulkan] Rendu V3.2 : 4200 frames composées (OpenGL → Vulkan)
```

L'upscale se fait désormais en compute (Lanczos2 anisotrope orienté contours) puis la netteté adaptative en graphique.

Notes :

- Les extensions de **surface** (`VK_KHR_surface`, `VK_KHR_win32_surface`…) et `VK_EXT_debug_utils` sont des extensions **d'instance** (`vkEnumerateInstanceExtensionProperties`) ; `VK_KHR_swapchain`, `VK_AMD_anti_lag`, `VK_NV_low_latency2`… sont des extensions **de device**.
- LWJGL initialise Vulkan automatiquement (`org.lwjgl.vulkan.explicitInit=false`) : la sonde tolère un `VK.create()` déjà effectué et ne détruit que ce qu'elle a créé.
- `lwjgl-vulkan` (version exacte de la cible : 3.3.3 pour 1.21.11, 3.4.1 pour 26.1) est embarqué en Jar-in-Jar, car Minecraft ne le charge jamais.

## Profil de performance mesuré (spark)

Profil Spark d'une session en jeu 1.21.11 (AMD Ryzen 7 9800X3D + RX 9070 XT, 1722×889 puis 3440×1440, Voxy + Sodium, V-Sync désactivé, **600–880 FPS** en flip OpenGL natif) — décodage du protobuf `spark_sampler.proto` (temps **self** et **total** sur le Render thread) :

| Poste | Part du Render thread | Propriétaire |
|---|---|---|
| `glfwSwapBuffers` (présentation + attente GPU) | **58,4 %** | OpenGL / pilote / DWM |
| `LevelRenderer.renderLevel` (enregistrement de la frame) | 25,0 % | vanilla + Sodium + Wurst + Litematica |
| ↳ terrain Sodium (`drawChunkLayer` → `DefaultChunkRenderer.render`) | 7,9 % | Sodium |
| ↳ `setupTerrain` → `OcclusionCuller.findVisible` | 4,1 % | Sodium |
| ↳ `Wurst MobEspHack.onRender` (`drawOutlinedBoxes`) | 4,4 % | Wurst (hack actif) |
| ↳ `SkyRenderer` (soleil/lune/étoiles/nuages) | 3,1 % | vanilla |
| ↳ overlays Litematica | 1,2 % | Litematica |
| `GuiRenderer` (HUD) + `Gui` + sous-titres | 8,1 % | vanilla |
| `DynamicUniforms` / `MappableRingBuffer` (fences GPU) | ~2,0 % | Blaze3D |
| **XalVulkan + XalOptimizer** | **< 0,1 %** (absents du top) | — |

Lecture : la frame (~1,13 ms à 880 FPS) se décompose en **~0,37 ms de CPU** (enregistrement des commandes) et **~0,76 ms d'attente GPU/présentation** sérialisées dans `SwapBuffers`. Conséquence : sans toucher au visuel (résolution, qualité, culling), le seul levier restant côté XalVulkan/XalOptimizer est de l'ordre de quelques pour cent ; les gros postes restants appartiennent au jeu, à Sodium/Wurst/Litematica et au chemin de présentation OpenGL.

Mesure du **blit natif** (`-Dxalvulkan.native=true -Dxalvulkan.frame=true -Dxalvulkan.native.source=game`) pour comparaison : lecture PBO + une seule copie vers le staging mappé + `vkCmdCopyBufferToImage` + draw + `vkQueuePresentKHR` = **0,15–0,25 ms/frame** de surcoût (`acquire` 0,02–0,10 ms, `présent` 0,06–0,33 ms), soit un coût total inférieur à celui du compositeur V3.2 (`FrameCompositor` : lecture 0,45 ms + Vulkan 0,16 ms).



| Étape | Contenu |
|---|---|
| **V0** | Sonde Vulkan (fait) |
| **V1** | Contexte Vulkan : instance, sélection du GPU, device logique, file de commandes, command pool (fait) |
| **V2** | Swapchain sur la fenêtre du jeu : surface Win32, images, sémaphores, clear + présentation (fait) |
| **V3** | Premier rendu Vulkan : render pass, shaders GLSL → SPIR-V, pipeline, triangle dessiné et présenté (fait) |
| **V3.1** | Boucle de présentation : `flipFrame` intercepté, frame Vulkan (triangle animé) présentée à chaque frame (fait) |
| **V3.2** | Composition OpenGL → Vulkan : frame du jeu lue (`glReadPixels`), copiée en texture Vulkan, affichée en plein écran (fait) |
| **V4** | Chaîne d'upscaling en deux passes : cible interne réduite (`XALVULKAN_SCALE`) puis upscale plein écran (fait) |
| **V4.2** | Upscale bicubique Catmull-Rom (16 taps) + netteté adaptative paramétrable (`XALVULKAN_SHARPEN`) (fait) |
| **V4.3** | Redimensionnement de fenêtre : recréation swapchain + compositeur (fait) |
| **V4.4** | Passe compute EASU (Lanczos2 anisotrope) + RCAS graphique (fait) |
| V4.5 | Portage du vrai EASU/RCAS de FidelityFX (MIT) puis FSR 3.1 / FSR 4.1.2 |
| **V5.0** | Composition automatique (`compose=auto`), bascule à chaud selon les shaderpacks Iris, socle `nativevk` (Phase 0) et premier pipeline natif (Phase 1, fait) |
| V5 | Couche GL → VK complète (remplacement progressif du rendu OpenGL) et réduction effective du rendu du jeu |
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
- `src/main/java/org/xaltar/xalvulkan/vk/FrameCompositor.java` : capture `glReadPixels`, staging buffer, texture Vulkan, descripteur, passe graphique (RCAS), `captureAndPresent()`.
- `src/main/java/org/xaltar/xalvulkan/vk/EasuStage.java` : passe compute EASU (image storage, pipeline compute, glossaire des barrières).
- `src/main/java/org/xaltar/xalvulkan/vk/AdapterChoice.java`, `SwapchainChoice.java` : logique pure de sélection.
- `src/test/java/org/xaltar/xalvulkan/` : tests JUnit 5 de la logique pure (17 tests/cible).
- `src/main/java/org/xaltar/xalvulkan/blaze/BlazeVulkanBridge.java` : pont public (device, frame command buffer, cible courante, fenêtre de rendu externe dynamic rendering).
