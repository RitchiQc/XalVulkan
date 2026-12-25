# Module Sodium-Vulkan (1.21.11) — notes de portage

Objectif : rendre le terrain de **Sodium 0.8.x** (seule version 1.21.11, GL-only) avec le backend Vulkan de XalVulkan,
sans forker Sodium (approche mixins, comme Polyfrost/Polydium). Reference de licence : Sodium = PolyForm Shield 1.0.0
(pas de copie de code, on reimplemente). Blueprint public : Polydium `vulkan/sodium/SodiumVulkan.java` (483 lignes) +
15 mixins `mixin/client/perf/sodium/vulkan/*`.

## Deja en place (0.19.65)
- `SodiumVkCommandList.mapBuffer` : la vue mappee est remise en `ByteOrder.nativeOrder()` apres `duplicate()`/`slice()` (qui repassent en BIG_ENDIAN). Sans cela, `SharedQuadIndexBuffer.IndexType.INTEGER.createIndexBuffer` ecrivait les indices u32 en gros-boutiste : blocs SOLID/CUTOUT invisibles, seuls les index locaux translucides (eau/lave, `NativeBuffer` en ordre natif) fonctionnaient.
## Deja en place (0.19.64)
- `SodiumVkCommandList` : `createImmutableBuffer` (buffer Vulkan hote attache au `GlImmutableBuffer`) et `mapBuffer` en **vue directe** sur la memoire hote coherente du buffer (`BlazeVulkanBridge.mappedView`, decoupee a `[offset, offset+longueur)`), sans `memAlloc`/`memFree` ; `unmap` detache seulement le mapping.
- Necessaire pour `MappedStagingBuffer` (16 Mo persistants, `mapBuffer` PERSISTENT|INVALIDATE_BUFFER|WRITE|EXPLICIT_FLUSH) et `GlBufferStreamer` (par region) de Sodium 0.8.12 : leur construction lancait `glOnly()` au `RenderRegionManager.<init>` -> crash a l'entree dans le monde.
- `copyBufferSubData` / `uploadData` / `uploadDataToOffset` : `MemoryUtil.memCopy` sur les adresses natives (pas de mutation de position des `ByteBuffer`, chevauchement gere) ; `allocateStorage` reutilise le buffer existant s'il est assez grand (staging de repli).
- `SodiumVkTerrains` : transitions de layout atlas/lightmap effectuees avant `beginCustomPass` (barriere d'image interdite dans une render pass).
- SodiumVkTerrains : remap de profondeur GL [-1,1] -> Vulkan [0,1] injecte dans 	errain.vsh quand BlazeFeatures.zRemap (defaut vrai).

## Deja en place (0.19.61)
- SodiumVkTerrains (package org.xaltar.xalvulkan.blaze) : renderer de terrain Vulkan complet (1.21.11, compileOnly Sodium) :
  - pipeline par (render pass, formats, RenderPipeline de la passe) — vertex input = CompactChunkVertex (stride 20 : R32G32_UINT @0, R8G8B8A8_UNORM @8, R16G16_UINT @12, R8G8B8A8_UINT @16), push constant 16 octets par region (origin - camera, w = cutout), VK_DYNAMIC_STATE_VIEWPORT/SCISSOR.
  - set 0 : UBO Globals (projection, modelview, FogColor, EnvironmentFog, RenderFog, TexCoordShrink, TexelSize) + sampler atlas (pass.getAtlas()) + sampler lightmap (Minecraft.gameRenderer.lightTexture()), ring de 64 sets indexes sur VkBlazeEncoder.frameSerial().
  - boucle de rendu identique a Sodium : list.iterator(pass.isTranslucent()), egion.getStorage/getCachedBatch (rempli une fois via illCommandBuffer expose par mixin), sharedIndexBuffer.ensureCapacity (opaques), kCmdDrawIndexedIndirect par region (commands builds depuis MultiDrawBatch dans un tampon hote de 262 144 commandes).
  - DefaultChunkRendererMixin (@Inject HEAD + cancel quand SodiumVk.active()), xalvulkan.sodium.mixins.json mis a jour.
- Shaders ssets/xalvulkan/shaders/sodium/terrain.vsh|fsh (GLSL 450) : decodage exact du format compact, lumiere xy/256, cutoff (material>>1)&3 (passe CUTOUT), brouillard cylindrique + spherique. Fondu de chunk (u_chunkFades) pas encore branche.

## Deja en place (0.19.60)
- `build.gradle.kts` : depot `https://api.modrinth.com/maven`, `modCompileOnly maven.modrinth:sodium:mc1.21.11-0.8.12-fabric` (1.21.11 seulement) ; sources `org.xaltar.xalvulkan.sodium.*` exclues des autres cibles.
- `xalvulkan.sodium.mixins.json` + `SodiumMixinPlugin` (mixins appliques seulement si `sodium` present).
- `org.xaltar.xalvulkan.sodium.SodiumVk.active()` : opt-in `-Dxalvulkan.blaze.sodium` + device Vulkan actif + sodium charge.
- `SodiumVkCommandList` : `CommandList` de Sodium sur nos `BlazeResources.BlazeBuffer` (allocation/upload/copie/map/fence no-op) ; `GlBufferMixin` (glGenBuffers -> 0, buffer Vulkan attache via `SodiumVkBuffer`) ; `GLRenderDeviceMixin` (`createCommandList` -> notre CommandList).
- `BlazeVulkanBridge` : `createBuffer(label,size,usage)`, `mappedView(GpuBuffer)`, `target()`, `beginExternal(label)`, `drawIndexedIndirect(commands, offset, drawCount)` (vkCmdDrawIndexedIndirect, `BlazeState.BUFFER_INDIRECT`).

## API Sodium 0.8.12 utile (branche 1.21.11/stable)
- `DefaultChunkRenderer.render(ChunkRenderMatrices matrices, CommandList commandList, ChunkRenderListIterable renderLists, TerrainRenderPass renderPass, CameraTransform camera, FogParameters parameters, boolean indexedRenderingEnabled, GpuSampler terrainSampler)`
  - par region : `region.getStorage(pass)`, `region.getResources()`, `region.getCachedBatch(pass)` (`MultiDrawBatch`), `fillCommandBuffer(batch, region, storage, renderList, camera, pass, useBlockFaceCulling, useIndexedTessellation)` (statique privee), `sharedIndexBuffer.ensureCapacity(commandList, batch.getIndexBufferSize())`, `resources.prepareChunkData(commandList)` (UBO `ChunkData` : `ivec4 u_chunkFades[64]`), puis `glMultiDrawElementsBaseVertex`.
- `MultiDrawBatch` : `long pElementPointer` (offsets OCTETS dans l index buffer, par commande), `long pElementCount`, `long pBaseVertex`, `int size`. -> `VkDrawIndexedIndirectCommand{ indexCount=count, instanceCount=1, firstIndex=elementPointer/4, vertexOffset=baseVertex, firstInstance=0 }`.
- `RenderRegion.DeviceResources` : `getGeometryBuffer()` (GlBuffer vertex), `getIndexBuffer()` (GlBuffer, translucide trie), `getTessellation()/getIndexedTessellation()` (GlTessellation : GL only, ignore en Vulkan), `prepareChunkData(CommandList)` -> GlBuffer (UBO ChunkData).
- `SharedQuadIndexBuffer.getBufferObject()` : GlBuffer des indices partages (quad 6 indices), `IndexType.INTEGER` (uint32).
- `TerrainRenderPass` : `isTranslucent()`, `getPipeline()` (RenderPipeline vanilla, pour blend/depth), `getTarget()` (RenderTarget couleur+profondeur), `getAtlas()` (GpuTextureView atlas blocs).
- Translucide : `useIndexedTessellation = pass.isTranslucent() && indexedRenderingEnabled` -> index buffer par region ; sinon index buffer partage (a lier une seule fois).

## Format de sommet `CompactChunkVertex` (stride 20, 5 x u32)
| offset | contenu |
|---|---|
| 0 | `uvec2 a_Position` : deux u32, positions x/y/z sur 20 bits chacune (hi=bits 10..19 de chaque coord, lo=bits 0..9) |
| 8 | `vec4 a_Color` : ARGB (couleur x AO) |
| 12 | `uvec2 a_TexCoord` : u (16 bits bas) + v (16 bits hauts) ; bit 15 de chaque = signe du biais de texel |
| 16 | `uvec4 a_LightAndData` : x/y = block/sky light (0..255), z = material, w = index de section locale (`_draw_id`, 0..127) |

Décodage position : `pos20 = (hi << 10) | lo` (x = bits 0..19, y = 10..29, z = 20..39), puis `vec3(pos20) * (32/2^20) - 8.0`.
Translation par section : `LocalSectionIndex` = x bits 0..4 (>>0 & 7), y = (>>0? cf. `_get_relative_chunk_coord` : `uvec3(pos) >> uvec3(5,0,2) & uvec3(7,3,7)`) * 16.0 ; + `u_RegionOffset` (regionOrigin - camera).
Texcoord : `tex = (u & 0x7FFF)/32768`, biais = `mix(-1, 1, bit15)` ; `uv = tex + biais * u_TexCoordShrink` (shrink = subTexelOffset - texel/2^precision, par axe).
Lumiere : `lightUV = a_LightAndData.xy / 256.0`.

## Uniformes / shaders attendus
- `u_Globals` (std140) : `mat4 Projection`, `mat4 ModelView`, `vec4 FogColor`, `vec2 EnvironmentFog(start,end)`, `vec2 RenderFog(start,end)`, `vec2 TexelSize` (1/atlas), `vec2 TexCoordShrink`, `float FadePeriodInv`, `int UseRGSS`.
- par region : `vec3 u_RegionOffset` (+ eventuelle UBO `ChunkData`).
- samplers : `u_BlockTex` (atlas blocs, sampler du terrain), `u_LightTex` (lightmap, clamp+linear).
- fragment : `color = texture(atlas, uv) * v_Color` ; cutout (`discard` si alpha < seuil du material : 0 / 0.01 / 0.5 / 1.0) pour la passe cutout ; fog lineaire (cylindrique + sphérique) avec `fadeFactor`.
- etat par passe : blend/opacite et depth depuis `TerrainRenderPass.getPipeline()` (SOLID/CUTOUT : depth test LEQUAL, ecriture ; TRANSLUCENT : blend SRC_ALPHA/ONE_MINUS_SRC_ALPHA, pas d ecriture profondeur).

## A faire (0.19.62+)
1. Valider en jeu (Sodium 0.8.12 + XalVulkan seuls, `-Dxalvulkan.blaze.sodium -Dxalvulkan.blaze.force`) : verifier que la passe Vulkan s ouvre bien hors render pass (`encoder.currentRenderPassHandle() == 0` attendu car `ChunkSectionsToRender.renderGroup` est annule avant l ouverture de la passe vanilla).
2. Fondu de chunk (`u_chunkFades` / `ChunkData` UBO) et echantillonnage `sampleNearest`/RGSS de Sodium si l atlas bave.
3. Tester avec Iris (shaders off, puis shaderpack : le chemin Iris + XalVulkan passe par la composition), puis retirer `sodium` de `blockingMods()` en mode `auto`.
4. Cedric : quand le rendu est valide, activer le module par defaut (retirer le drapeau) et mesurer les FPS vs Sodium OpenGL.
## Performance 0.19.66 (pipelining Vulkan 2 frames)

- `VkBlazeEncoder` utilise 2 slots de frame (CB, fence, pool de descripteurs, arenes staging/snapshot, ombres vertex, files de destruction). La frame N+1 est enregistree pendant l'execution GPU de la frame N ; le fence d'un slot n'est attendu qu'a sa reutilisation.
- `BlazePresenter` presente sans attendre le fence ; un semaphore `imageAvailable` par slot et les semaphores `renderFinished` par image evitent toute reuse trop tot.
- Les barrieres d'images utilisent des stages/access cibles par layout (graphics stages pour couleur/profondeur/shader-read, transfer pour les copies) ; dependance de sous-passe etendue aux ecritures couleur/profondeur precedentes.
- `SodiumVkTerrains` : tampon indirect en anneau par slot, `SodiumVkCommandList.copyBufferSubData` attend les autres slots uniquement lors d'un upload de chunk (`BlazeVulkanBridge.awaitUploadSafety()`), temps de rendu cumule dans `sodiumUs`.
- `%TEMP%\xal-perf.txt` : `msFrame` (%.2f), `msMax`, `slotWaitUs`, `sodiumUs xN`, `waitCalls`, `waitCopy`, `waitPass`, `waitUp`, `waitPool` pour diagnostiquer les `submitAndWait` restants.
## 0.19.67 (perf GPU : timestamps, CLEAR, fusion des passes Sodium)

- `XALVULKAN_BLAZE_GPUTIME=1` ou `-Dxalvulkan.blaze.gputime=1` : timestamps par render pass, resultat dans `%TEMP%\xal-gputime.txt` (total GPU/frame + top passes, marqueurs C/D).
- Render passes : variantes `loadOp=CLEAR` avec `pClearValues` (plus de `vkCmdClearAttachments` pour les clears complets).
- Presentation : `loadOp=DONT_CARE` ; swapchain a `minImageCount + 2` images ; verification de taille fenetre amortie (1/15 frames).
- Sodium : pass reutilisable entre SOLID/CUTOUT/TRANSLUCENT si meme cible (`sodiumMerge`) ; fermeture automatique avant toute commande hors render pass.
## 0.19.69 (perf Sodium : variantes early-Z, brouillard precalcule, 3 slots)

- `VkBlazeEncoder` : `SLOTS = 3` par defaut (`XALVULKAN_BLAZE_SLOTS` ou `-Dxalvulkan.blaze.slots=2|3|4`) ; `xal-perf.txt` indique `slots=`.
- Shaders Sodium : `terrain.fsh` recoit `Globals.FogParams` (`envScale/envBias/renderScale/renderBias`) calcule dans `writeGlobals` (UBO 192 octets) ; variantes de pipeline par passe : `solid` et `translucent` sans `discard` (early-Z), `cutout` avec `discard`. Etat `cull/depthTest/depthWrite/blend` journalise a la creation du pipeline.
- Diagnostic : `%TEMP%\xal-sodiumperf.txt` (regions, draws indirects, indices par frame pour solid/cutout/translucent) ; `-Dxalvulkan.sodium.flat=1`, `-Dxalvulkan.sodium.nofog=1`, `-Dxalvulkan.sodium.notex=1` (ou `XALVULKAN_SODIUM_*`).
- CPU : cache des binds vertex/index identiques dans `BlazePass` (render pass courante).

## 0.19.70 (options JVM pour les diagnostics perf)

- `-Dxalvulkan.blaze.slots=2|3|4` (ou `XALVULKAN_BLAZE_SLOTS`) pour A/B le nombre de frames Vulkan en vol (defaut 3).
- `-Dxalvulkan.sodium.flat=1`, `-Dxalvulkan.sodium.nofog=1`, `-Dxalvulkan.sodium.notex=1` (ou `XALVULKAN_SODIUM_*`) pour attribuer le cout GPU de la passe Sodium.
## 0.19.71 (test perf : attentes d'upload, copie GPU staging, buffers device-local opt-in, MVP)

- `xal-perf.txt` separe `slotOpenWaitUs` (fence de slot a l'ouverture de frame) et `uploadWaitUs`/`uploadWaits` (attentes d'upload Sodium) ; `deviceBuffers=0|1` indique l'option active.
- `SodiumVkCommandList.copyBufferSubData` utilise `BlazeVulkanBridge.copyBuffer` : snapshot dans le staging du slot courant + `vkCmdCopyBuffer`/barriere dans la frame courante, sans attendre les autres slots (repli `awaitUploadSafety` + memCopy si render pass ouverte, staging plein, ou `-Dxalvulkan.blaze.stagingcopy=0`).
- `-Dxalvulkan.blaze.devicebuffers=1` (ou `XALVULKAN_BLAZE_DEVICEBUFFERS=1`, defaut 0) alloue les buffers Sodium via un type `DEVICE_LOCAL|HOST_VISIBLE|HOST_COHERENT` s'il existe (log du type retenu), sinon repli memoire hote.
- Terrain Sodium : `Globals` ne porte plus que `mat4 MVP` (UBO 128 octets) calcule par JOML cote CPU, une seule multiplication matrice-vecteur par sommet dans `terrain.vsh`.
## 0.19.72 (garde-fous device-local + CPU)

- Classification des buffers Sodium : seuls les buffers de geometrie/index persistants (`GlBufferUsage.STATIC_DRAW`, arenes `GlBufferArena`) sont alloues device-local (`-Dxalvulkan.blaze.devicebuffers=1`) ; staging/streaming (`MappedStagingBuffer`, `GlBufferStreamer`, `STREAM_DRAW`) restent en memoire hote cachee.
- Fallback OOM : echec `vkAllocateMemory` device-local -> nouvelle tentative en memoire hote + log, sans repli OpenGL.
- `BlazePass` : `LongBuffer` directs persistants pour les binds vertex (plus de `MemoryStack` par bind) ; traces de render pass construites seulement si `XALVULKAN_BLAZE_TRACE`.
- A/B : `-Dxalvulkan.blaze.images=1..4` (images au-dela de minImageCount, defaut 2), `-Dxalvulkan.blaze.slots=2|3`, `-Dxalvulkan.present=immediate|mailbox|fifo`.
## 0.19.73 (perf CPU)

- Swapchain : `minImageCount + 3` images par defaut (`-Dxalvulkan.blaze.images=1..4` pour A/B).
- SodiumVkTerrains : buffers directs persistants pour binds vertex/index et push constants, cache du dernier vertex/index buffer lie.
- BlazePresenter : `VkRenderPassBeginInfo`, `VkViewport`, `VkRect2D` persistants liberes a la fermeture.
- `xal-perf.txt` : `lockWaitUs`/`lockWaits` mesurent la contention sur `frameLock`.