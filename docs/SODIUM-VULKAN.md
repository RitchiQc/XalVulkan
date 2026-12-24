# Module Sodium-Vulkan (1.21.11) — notes de portage

Objectif : rendre le terrain de **Sodium 0.8.x** (seule version 1.21.11, GL-only) avec le backend Vulkan de XalVulkan,
sans forker Sodium (approche mixins, comme Polyfrost/Polydium). Reference de licence : Sodium = PolyForm Shield 1.0.0
(pas de copie de code, on reimplemente). Blueprint public : Polydium `vulkan/sodium/SodiumVulkan.java` (483 lignes) +
15 mixins `mixin/client/perf/sodium/vulkan/*`.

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

## A faire (0.19.61+)
1. `SodiumVkPipelines` (dans `org.xaltar.xalvulkan.blaze` pour acceder aux internes) : creer un `VkPipeline` par passe depuis nos GLSL `assets/xalvulkan/shaders/sodium/terrain.vsh|fsh` (compiles par `BlazeShaders`/shaderc), layout = set 0 (Globals, Region, BlockTex, LightTex), vertex input = 4 attributs du format compact (R32G32_UINT, R32G32B32A32_UINT? cf. couleurs), etat blend/depth parametre.
2. `BlazeSodiumTerrain.render(...)` : ouvrir une passe sur `target.getColorTextureView()/getDepthTextureView()` (encoder `beginPass`), set pipeline + atlas + lightmap + Globals, boucler les regions : UBO region (offset dynamique), `setVertexBuffer(0, geometry)`, `setIndexBuffer(shared|region)`, remplir le buffer indirect (mappe) et `BlazeVulkanBridge.drawIndexedIndirect`.
3. `DefaultChunkRendererMixin` (`@Inject(method="render", at=HEAD, cancellable=true)`) + invoker pour `fillCommandBuffer` et accesseur `sharedIndexBuffer`.
4. Tester (Sodium 0.8.12 + XalVulkan seuls, `-Dxalvulkan.blaze.sodium -Dxalvulkan.blaze.force`), puis Iris (shaders off), puis retirer `sodium` de `blockingMods()` en `auto`.