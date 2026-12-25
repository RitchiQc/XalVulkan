# Changelog

## 0.19.86 (FIX rendu des fissures de minage : depth bias des pipelines Vulkan)
- **Cause** : le pipeline `minecraft:pipeline/crumbling` (overlay de fissures quand un bloc est miné) déclare un **depth bias** via `RenderPipeline.Builder.withDepthBias(-1.0f, -10.0f)` (de même que `text_intensity`, `text_polygon_offset` et `world_border`). `BlazePipelines.build` ne lisait jamais `getDepthBiasScaleFactor()`/`getDepthBiasConstant()` : l'état de rastérisation Vulkan restait sans `depthBiasEnable`, donc les quads de crack z-fightaient avec la face du bloc (fissures hachées/flicker/invisibles selon l'angle) au lieu d'être décalés vers la caméra comme avec `glPolygonOffset` en OpenGL.
- **Correctif** : `BlazePipelines.build` active `depthBiasEnable` et applique `depthBiasSlopeFactor = depthBiasScaleFactor`, `depthBiasConstantFactor = depthBiasConstant` dès que l'un des deux est non nul ; l'état (bias on/off + valeurs) est ajouté au dump `XALVULKAN_BLAZE_DUMPSTATE`.
- **Diagnostic Sodium-Vulkan (enquête ghost blocks, désactivé par défaut)** : `-Dxalvulkan.sodium.uplogtrace` (ou `XALVULKAN_SODIUM_UPLOGTRACE`) écrit `xal-sodium-uplog.txt` dans le tmpdir du jeu : chaque copie `copyBufferSubData` (STAGE/FALLBACK/DROP, taille buffer, offsets, octets, serial de frame, slot) et chaque passe de terrain (régions, draws, indices, fills/reuses). `xal-perf.txt` gagne `stageCopy=ok/refusPass/refusArene/refusBornes` et `sodCopy=stage/fallback/dropx appels` ; `xal-sodiumperf.txt` gagne `fills`/`reuses`.

## 0.19.85 (FIX crash natif amdvlk au vkCmdEndRenderPass : double fin d'une render pass fusionnee)

- **Cause** : `EXCEPTION_ACCESS_VIOLATION` dans `amdvlk64.dll` au `vkCmdEndRenderPass` (lecture de l'adresse 0) pendant le rendu du monde avec Sodium. Lorsqu'une passe Sodium reutilisable (`beginReusablePass` -> `beginCustomPass`) fusionnait dans la passe Blaze3D differee de meme cible, `deferredPass` et `lingeringPass` pointaient le **meme** objet `BlazePass`. Si des uploads differes etaient en attente (`deferredUploads`, ex. `writeToTexture`), `closePassDeferred` prenait la branche `endPassNow` (1er `vkCmdEndRenderPass`) puis `endRenderPass()` executait les uploads dont la lambda `frame()` -> `finalizeDeferredPass()` retrouvait encore la passe dans `deferredPass` -> **2e `vkCmdEndRenderPass`** sur un command buffer sans render pass active -> crash du driver. Meme chemin pour une passe fusionnee normale fermee avec des uploads differes.
- **Correctif** : `BlazePass.markEnded()`/`isEnded()` (une seule fin par VkRenderPass) ; `endPassNow` nettoie `deferredPass`/`lingeringPass` s'ils designent la passe **avant** d'executer les uploads differes, et ignore toute seconde fin (compteur `doubleEndSkip` dans `xal-perf.txt`, entree dans l'anneau) ; `closePassDeferred` ignore une passe deja terminee.
## 0.19.84 (FIX crash natif amdvlk au reload des atlas : cycle de vie/concurrence framebuffers et vues)

- **Cause identifiee** : `EXCEPTION_ACCESS_VIOLATION` dans `amdvlk64.dll` au `vkCreateFramebuffer`, pendant le bake des sprites animes de `SpriteAtlasTexture.upload` (reload de ressources / join serveur). Le driver recevait un handle detruit : le cleanup differe pouvait s'executer sur un thread ouvrier Sodium (`awaitUploadSafety` -> `cleanupSlot`), `forget()` vidait tout le cache framebuffers/vues et pouvait liberer l'image avant ses framebuffers/vues, `beginReusablePass` lisait le cache d'attachments sans le verrou de frame, `BlazeSampler.close()` detruisait le sampler et invalidait les caches sans verrou.
- **`forget(image)` par image** : ne retire et ne detruit que les vues d'attachment et framebuffers de l'image concernee (au lieu de vider tout le cache), dans l'ordre framebuffers -> vues ; suppression de la branche `vkDeviceWaitIdle` hors verrou de queue.
- **Destruction d'une texture en un seul bloc differe ordonne** : framebuffers -> vues d'attachment -> vues du jeu -> `vkDestroyImage` -> `vkFreeMemory` (l'image n'est plus liberee avant les objets qui la referencent). Fermeture de vue : invalidation des sets + destruction differee de la seule vue (plus de `forget(viewHandle)` qui vidait tout le cache).
- **Cleanup et destructions uniquement sur le thread de rendu** : `awaitUploadSafety` (threads ouvriers Sodium) n'attend plus que les fences des autres slots (plus de `cleanupSlot` ouvrier) ; `cleanupSlot`, `invalidateDescriptors`, `forgetBuffer`, `beginReusablePass` prennent le verrou de frame ; `layouts`/`layoutAspects` en `ConcurrentHashMap`.
- **`BlazeSampler.close()`** : destruction differee (attente GPU sous verrou de queue, invalidation des sets) au lieu d'un `waitIdle` + `vkDestroySampler` immediat.
- **Diagnostic** : `-Dxalvulkan.blaze.handlecheck` (ou `XALVULKAN_BLAZE_HANDLECHECK`) tient des registres de handles vivants (render passes, vues d'attachment, framebuffers) et refuse avant le driver tout handle detruit (journal + `Blaze.fail` propre au lieu d'un crash natif).
## 0.19.83 (perf : dumps de trace par passe coutaient ~1 us par bind)

- **Cause du cout `vbind` (~216 us/frame serveur)** : les blocs de trace de `BlazePass` (`vdump++ < 3` avec 32 `String.format("%02x")` + `StringBuilder`/duplicate, `bindTrace++ < 6` vertex/index, `scissorTrace++ < 12`, `drawTrace++ < 8`) n'etaient pas conditionnes par `Blaze.traceEnabled()` et leurs compteurs repartent a zero a chaque `BlazePass` (donc a chaque passe logique, meme fusionnee). Mesure avec `-Dxalvulkan.blaze.bindtime` : `vbindPreUs=0 vbindNativeUs=0` (preparation + appel Vulkan natif negligeables) alors que `vbindTotUs` valait 40 us en local. Apres garde `TRACE_ON = Blaze.traceEnabled()` : `vbindTotUs` 40 -> **6 us** et `msFrame` 0,36 -> **0,26 ms** en local.
- **Diagnostic** : `-Dxalvulkan.blaze.bindtime` (ou `XALVULKAN_BLAZE_BINDTIME`) ajoute `vbindPreUs`, `vbindNativeUs`, `vbindDiagN` dans `xal-perf.txt` ; sans le flag, aucun surcout.
## 0.19.82 (perf : reutilisation d'ombre d'index a capacite)

- **Ombre d'index a capacite (allocation multiple de 1 Kio)** : le test d'egalite stricte de 0.19.81 ne couvrait pas les tailles variables (0 hit local). Desormais un buffer d'index (<= 64 Kio) alloue une capacite arrondie au Kio dans l'arene ; toute ecriture ulterieure dont la taille tient dans cette capacite et dont le prefixe (`ByteBuffer.mismatch`) est identique reutilise la meme ombre/offset, en etendant en place les octets supplementaires (ombre + copie hote). Le bind d'index herite d'une passe fusionnee est alors saute.
- **Compteurs de diagnostic** dans `xal-shadowperf.txt` : `idxCalls`, `idxReuse`, `idxBucketMiss`, `idxPrefixMiss` pour mesurer les hits/misses.
## 0.19.81 (perf CPU : descripteurs persistants, snapshots d'uniformes et binds indexes economises)

- **Cache de descriptor sets persistant par slot entre frames** : le pool de descripteurs n'est plus reinitialise a chaque frame ; les sets en cache sont conserves et reutilises tant que leurs ressources vivent (`sets/frame` 70 -> ~0 apres warm-up, `xal-shadowperf` : `sets=0 updDesc=0`). Invalidation explicite des caches + reset differe du pool sur destruction d'une image/vue (`forget`), d'un buffer (`forgetBuffer`/vue texel) ou d'un sampler (`Blaze.invalidateDescriptors`) ; reset aussi au-dela de 16384 sets alloues par slot.
- **Allocation placeholder supprimee** : `pipelineStep` n'alloue plus un descriptor set via `descriptorSet()` avant le premier flush (`set=0`, le set vient de `cachedSet`).
- **Cache de snapshot d'uniformes dans la chaine de passes fusionnees** : la liaison d'uniform garde generation/offset/taille du dernier snapshot (`long[6]`) ; si le meme buffer/tranche/generation est relu (Projection, Fog, Lighting... par draw), le snapshot et le rebind sont sautes (`changed=false`).
- **Uploads d'index identiques** : si un buffer d'index (<= 64 Kio) recoit exactement les memes octets que l'ecriture precedente de la frame, l'ombre et l'offset existants sont reutilises (`ByteBuffer.mismatch`) : le `vkCmdBindIndexBuffer` est saute quand l'etat est herite d'une passe fusionnee.
- **`vkCmdBindVertexBuffers`** passe par `nvkCmdBindVertexBuffers` avec une zone native statique (plus de wrapper `LongBuffer` par bind).
## 0.19.80 (perf : fusion des render passes consecutives + ecriture directe ombree des buffers)

- **Fusion des render passes consecutives** : `BlazePass.close()` laisse la VkRenderPass ouverte (`VkBlazeEncoder.deferredPass`) ; la `createRenderPass` suivante sur la **meme cible** (memes image/vues couleur et profondeur, formats, dimensions, sans clear) est fusionnee dans la meme instance Vulkan (etat lie herite : pipeline, descriptor sets, vertex/index, viewport ; scissor remis plein cadre). La passe n'est reellement terminee (`vkCmdEndRenderPass`, `gpuEndPass`, `endRenderPass`/uploads differes) qu'a la premiere commande incompatible, commande hors passe (`frame()`), clear, rendu externe, fin de frame/present/soumission. Une frame de lobby charge (85 passes logiques dont 29 `entity_translucent`) passe a ~1 instance par groupe cible : GPU `entity_translucent` 201 us -> quelques us, `passTotUs` en forte baisse, moins de transitions/barrieres.
- **`writeToBuffer` direct ombre par defaut** : pour les buffers geometriques (vertex/index) ecrits a l'offset 0 (<= 1 Mo), les octets sont copies dans l'arene d'ombres du slot (bind ulterieur sur l'ombre, comme `mapBuffer`) et dans la memoire du buffer, sans `vkCmdCopyBuffer` de staging ni barriere par ecriture : les passes consecutives ne sont plus coupees par des commandes GPU. Les uniformes gardent le snapshot paresseux au `setUniform` ; l'ecriture indirecte garde le staging.
- **A/B** : `-Dxalvulkan.blaze.stageuniform` (ou `XALVULKAN_BLAZE_STAGEUNIFORM`) force l'ancien chemin staging (et donc sans fusion quand des copies s'intercalent) ; `-Dxalvulkan.blaze.nostageuniform` n'a plus d'effet (ecriture directe par defaut).
## 0.19.79 (perf CPU : voie de commande allegee)

- **Etat CPU par buffer (fini les maps boxees)** : `BlazeResources.BlazeBuffer` porte `everMapped`, l'epoque d'ecriture CPU et les ombres par slot (handle/offset/generation/epoque) ; `VkBlazeEncoder` n'utilise plus de `HashSet` synchronise ni de `HashMap<Long,...>` pour `mappedBuffers`/`cpuWritten`/`vertexShadow*` (~200 lookups boxes par frame en moins sur `setVertexBuffer`/`setIndexBuffer`/`mapBuffer`).
- **Une seule barriere pour les copies de staging** : `writeToBuffer` n'emet plus un `vkCmdPipelineBarrier` par copie (~107/frame) ; une `VkMemoryBarrier` unique est emise avant le prochain consommateur (render pass / rendu externe / fin de frame). `stageBufferCopy` (pont `BlazeVulkanBridge.uploadBuffer`) garde sa barriere immediate.
- **Cache de descriptor sets a cle primitive** : plus de `StringBuilder`/`String` ni de boxing par `cachedSet` (~100/frame) ; signature `long[]` + table ouverte (`DescCache`) par slot ; la cle inclut toujours handle de buffer + taille.
- **Fast-paths de passes** : dernier render pass / framebuffer / vues d'attachment en cache direct sans boxing ; label GPU construit uniquement si `GPU_TIME` ; `bindTexture` ne recalcule plus les libelles de trace ni ne marque `dirty` si vue/sampler inchanges ; `setUniform` ne marque plus `dirty` si la liaison est identique.
- **A/B** : `-Dxalvulkan.blaze.nostageuniform` (ou `XALVULKAN_BLAZE_NOSTAGEUNIFORM`) ecrit `writeToBuffer` directement en memoire hote + ombres/snapshots (sans copie de staging en CB).
## 0.19.78 (perf CPU : plus de drain GPU en pleine frame)

- **Soumission/attente synchrone `vkQueueWaitIdle` en pleine frame supprimee en jeu normal** : `passDone()` declenchait `submitAndWait()` des que `PASS_BATCH` (64) passes etaient atteintes dans la frame. Or une frame de jeu sur serveur charge (joueurs translucides, GUI, atlas, entites, Sodium) depasse 64 passes (~74) : chaque frame etait coupee en deux soumissions avec attente GPU complete au milieu (`waitIdleUs=366`, `cleanupUs=176`, `submits=2`, `waitPass=1/frame`) et le GPU restait inactif ensuite. `PASS_BATCH` par defaut porte a **512** ; le garde-fou reste actif pour les frames pathologiques de bake d'atlas (milliers de passes).
- **Argument JVM** : `-Dxalvulkan.blaze.passbatch=N` (prioritaire) ou `XALVULKAN_BLAZE_PASSBATCH` (repli) pour ajuster le seuil ; le launcher n'a pas a definir de variable d'environnement.
## 0.19.77 (FIX icones des items enchantes dans l'inventaire ouvert, un objet enchante en main)

- **Icones d'items enchantes invisibles** (inventaire ouvert + objet enchante tenu en main : les icones des items enchantes — inventaire, hotbar et liste d'items — disparaissaient) : cause dans le cache de descriptor sets de `VkBlazeEncoder`. Pour les UBO dynamiques, la cle du set (`cachedSet0`) ne contenait que la **taille** du binding, pas le **handle du buffer** : les buffers `Projection` (rendu monde / entite GUI du modele joueur / projection "items" du bake d'atlas) ont tous la meme taille, donc la passe `glint` (et `item_entity_translucent_cull`) de l'entite GUI dessinee par l'inventaire — qui tient l'item enchante — etait mise en cache puis reutilisee pour le bake de l'atlas avec le mauvais buffer `Projection` ; l'icone partait hors de sa cellule et la cellule restait vide. La cle inclut desormais `u[0]` (handle du buffer) en plus de `u[2]` (taille).
- **Diagnostic** : trace ciblee du bake GUI/atlas (passes, pipelines, scissor, `clearRegion`) active par `XALVULKAN_BLAZE_GTRACE=1` (desactivee par defaut, tres verbeuse).
## 0.19.76 (FIX crash en cours de partie : plus de repli OpenGL, recuperation du device Vulkan)

- **Plus aucun repli OpenGL en cours de partie** : `Blaze.fail()` ne remet plus `GlDevice` dans `RenderSystem` une fois le backend actif. C'etait la cause du crash `ClassCastException: BlazeTextureView cannot be cast to net.minecraft.class_11391` (le jeu et les mods tenaient des cibles/textures creees sur le device Vulkan). Le repli OpenGL historique reste reserve aux echecs **avant activation** (installation au demarrage).
- **Recuperation du device Vulkan (`VK_ERROR_DEVICE_LOST`)** : `BlazeResources.DeviceLostException` (VkResult -4 classe sur acquire/submit/present/waitIdle/fences) puis `Blaze.recoverVulkanDevice()` : arret du thread de presentation, fermeture de la swapchain sur l'ancien device (evite `VK_ERROR_NATIVE_WINDOW_IN_USE_KHR`), `VulkanContext.recreateDevice()` (nouveau VkDevice + file + pool sur le meme adaptateur ; instance et surface conservees), `VkBlazeEncoder.resetForNewDevice()` (caches purges, slots realloues), `BlazePipelines.clear()`, `SodiumVkTerrains.resetForDeviceLost()`, `BlazeTextures.recreateAll()`, `BlazeResources.recreateAll()`, `BlazeSampler.recreateAll()` (memes objets Java re-lies aux nouveaux handles, contenu perdu), reconstruction de la swapchain, `reloadResourcePacks()` + reconstruction des cibles.
- **Garde-fou anti-boucle** : 3 recuperations maximum par 2 minutes ; au-dela arret propre (`System.exit(1)` apres diagnostics) — jamais de `ClassCastException` ni de crash-report.
- **Diagnostics** : anneau structurel toujours actif (512 entrees) et debarrasse du bruit par-texture (`create/close texture`, `texture #`, `vue`) ; entrees acquire/submit/present par job ; avertissement `acquire TIMEOUT x20` (swapchain decrite) ; crochet de test `-Dxalvulkan.blaze.fakelost=N` / `XALVULKAN_BLAZE_FAKELOST` pour simuler une perte de device a la frame N.
- **Limite connue** : apres une vraie perte de device, les textures chargees a la demande (entites, atlas de sprites) et les maillages Sodium peuvent rester noirs tant qu'un reload/reconnexion n'a pas tout re-uploadé ; le client ne crashe plus et reste en Vulkan. La cause premiere du VkResult -4 observe a la connexion serveur n'a pas pu etre reproduite ici ; `xal-blaze-ring.txt`/`xal-fail.txt` sont prets pour la localiser.
## 0.19.75 (FIX laisses, icones GUI, robustesse presentation asynchrone)

- **Laisses (Wandering Trader → lamas) corrigees** : `BlazeShaders.patchedOutputLocations` ignorait les qualificateurs d'interpolation ; `rendertype_leash.vsh` est le seul shader du jeu a declarer `flat out vec4 vertexColor` (et `flat in` cote fragment). La sortie etait absente de la table des locations et le fragment heritait d'un emplacement `64+n` (varying indefini → corde jaune/cyan/rose). Le motif accepte desormais `flat|smooth|noperspective` → l'emplacement reel est reutilise et la laisse retrouve sa couleur brune d'origine.
- **Icones GUI (rangees de 32 items manquantes au-dela de 512 items cuits/frame)** : le clear de region utilisait la formule Y de VulkanMod (`texH - height - y`) alors que le backend rend avec viewport positif (`presentFlipV=true`) → c'etait la cellule miroir qui etait effacee ; `yVk = clamp(y)`. `clearDepthTexture` est null-safe.
- **Presentation asynchrone — course de soumission** : `FrameSlot.submitted` + `markSlotSubmitted()` ; `cleanupAllSlotsAfterIdle()` et `awaitOtherSlotsForUpload()` ne reinitialisent plus le fence de jobs pas encore soumis par `xalvulkan-present` ; `resetSlotsAfterFailure()`.
- **Echec de la presentation asynchrone** : `asyncFailed` + `recoverAsync()` arrete le thread worker, reinitialise les slots et bascule definitivement en presentation synchrone, au lieu de `Blaze.fail()` (qui provoquait `ClassCastException BlazeTexture → GlTexture` au repli OpenGL).
- **Ombres des buffers mappes (GUI/items)** : seuil `BlazePass` porte de 16 Kio a 512 Kio (couvre les buffers de cuisson GUI/items 68 544 / 100 224 / 273 504 o) ; `vertexShadowGen` + `BlazeBuffer.cpuGeneration` (incremente dans `revive()`) : `shadowNow()` ne fait qu'un snapshot par ecriture CPU et par slot ; les submits de debug passent sous `QUEUE_LOCK`.

## 0.19.74 (perf CPU : présentation asynchrone sur thread dédié)

- **Thread de présentation `xalvulkan-present`** : l'acquisition d'image, l'enregistrement du blit de présentation, `vkQueueSubmit` et `vkQueuePresentKHR` sortent du thread de rendu. Le thread de rendu clôture son CB de scène (transition de la sortie vers `SHADER_READ_ONLY_OPTIMAL` incluse) puis transmet un `PresentTicket` (slot, CB, fence) ; le thread de présentation acquiert l'image, enregistre un CB de blit dédié (pool de commandes propre), soumet `[CB scène, CB blit]` (fence = fence du slot) et présente. Objectif : retirer du thread critique les ~175 µs/frame de `presentCallUs` (`acquire 54 + submit 35 + khr 78`).
- **Synchronisation** : `QUEUE_LOCK` sérialise tous les accès hôte à la queue (soumissions du jeu, `vkQueueWaitIdle`, `vkDeviceWaitIdle`, soumissions/présent du thread de présentation) ; fence par slot inchangé (le thread de rendu n'attend un slot qu'à sa réutilisation) ; sémaphores `imageAvailable` par slot et `renderFinished` par image de swapchain ; échec d'un job -> soumission vide avec le fence du slot pour ne jamais bloquer le thread de rendu.
- **Redimensionnement / arrêt** : le thread de rendu reste seul à interroger GLFW et à reconstruire la swapchain (`quiesceWorker()` vide la file avant de détruire les caches) ; `OUT_OF_DATE`/`SUBOPTIMAL` détectés par le thread de présentation déclenchent la reconstruction au présent suivant ; `Blaze.fail` arrête le thread (`abortWorker`) avant le retour OpenGL.
- **Diagnostic** : `presentThreadUs` dans `xal-perf.txt` (temps du thread de présentation par frame) en plus de `presentCallUs` (désormais coût de la passation, quelques µs) ; `acquireUs`/`submitUs`/`khrUs` accumulés depuis le thread de présentation.
- **Opt-out** : `-Dxalvulkan.blaze.presentThread=false` (ou `XALVULKAN_BLAZE_PRESENTTHREAD=false`) revient à la présentation synchrone.
- **Attentes de fence robustes** : `vkWaitForFences` boucle sur `VK_TIMEOUT` avec un timeout fini (500 ms) au lieu d'`UINT64_MAX` — le pilote AMD Windows renvoie `VK_TIMEOUT` immédiat quand le fence n'est pas encore soumis (cas nouveau en présentation asynchrone, où le thread de rendu peut attendre un slot que le worker n'a pas encore soumis) ; `vkAcquireNextImageKHR` est traité de la même façon.
- **Anneau de diagnostic** : les chaînes de `ring(...)` (transitions, passes, soumission) ne sont plus construites par frame sauf si `XALVULKAN_BLAZE_RING` ou `XALVULKAN_BLAZE_TRACE` est défini.

## 0.19.73 (perf CPU : images swapchain 3, binds/push constants Sodium persistants, structures present reutilisees, lockWaitUs)

- **Swapchain** : nombre d'images par defaut porte a `minImageCount + 3` (au lieu de +2), apres mesure `images=3` -> `msFrame=0.67` contre `0.69` (`acquireUs` 104 -> 84) ; toujours surchargeable via `-Dxalvulkan.blaze.images=1..4`.
- **SodiumVkTerrains** : `LongBuffer`/`ByteBuffer` directs persistants pour les binds vertex/index et les push constants par region, avec cache du dernier buffer lie (l'index partage n'est plus relie a chaque region).
- **BlazePresenter** : `VkRenderPassBeginInfo`, `VkViewport` et `VkRect2D` persistants (plus de `calloc` par frame), liberes a la fermeture.
- **Diagnostic** : `lockWaitUs` et `lockWaits` dans `xal-perf.txt` (temps d'attente reel sur `frameLock` via `tryLock`, contention uploads/render).


## 0.19.72 (garde-fous device-local + CPU : classification geometry/staging, fallback OOM, binds sans stack, images swapchain)

- **Classification des buffers Sodium** : seuls les buffers de geometrie/index persistants (`GlBufferUsage.STATIC_DRAW`, arenes `GlBufferArena`) sont alloues en device-local ; les buffers de staging/streaming (`createImmutableBuffer` de `MappedStagingBuffer`/`GlBufferStreamer`, `allocateStorage` `STREAM_DRAW`) restent en memoire hote cachee. Objectif : conserver le gain GPU de `devicebuffers=1` sans le surcout CPU des ecritures/lectures BAR.
- **Fallback OOM** : si `vkAllocateMemory` echoue sur un buffer device-local, XalVulkan reessaie automatiquement en memoire hote et journalise l'evenement, sans `Blaze.fail()` ni retour OpenGL.
- **CPU binds** : `BlazePass` reutilise des `LongBuffer` directs persistants pour `vkCmdBindVertexBuffers` (plus de `MemoryStack` par bind) et les traces de render pass ne construisent plus de chaines quand `XALVULKAN_BLAZE_TRACE` est inactif.
- **Test swapchain** : `-Dxalvulkan.blaze.images=1..4` (ou `XALVULKAN_BLAZE_IMAGES`) règle le nombre d'images au-dela de `minImageCount` (defaut 2) pour diagnostiquer `acquireUs`/`khrUs`.
- **Tests A/B** : `-Dxalvulkan.blaze.slots=2|3` et `-Dxalvulkan.present=immediate|mailbox|fifo` restent disponibles pour choisir le pipeline CPU/present.


## 0.19.71 (test perf : attentes d'upload, copie GPU staging, buffers device-local opt-in, MVP)

- **Attentes CPU separees** : `xal-perf.txt` distingue `slotOpenWaitUs` (fence de slot a l'ouverture de frame) et `uploadWaitUs`/`uploadWaits` (attentes d'upload Sodium) ; `deviceBuffers=0|1` indique l'option active.
- **Copie GPU ordonnee Sodium** : `SodiumVkCommandList.copyBufferSubData` passe par `BlazeVulkanBridge.copyBuffer` -> snapshot dans le staging du slot courant + `vkCmdCopyBuffer`/barriere dans le command buffer courant, sans attendre les autres slots (repli `awaitUploadSafety` + memCopy si render pass ouverte ou staging plein ; `-Dxalvulkan.blaze.stagingcopy=0` desactive la copie GPU).
- **Buffers device-local (opt-in test)** : `-Dxalvulkan.blaze.devicebuffers=1` (ou `XALVULKAN_BLAZE_DEVICEBUFFERS=1`, defaut 0) alloue les buffers Sodium via un type `DEVICE_LOCAL|HOST_VISIBLE|HOST_COHERENT` s'il existe (log du type choisi), sinon repli memoire hote ; `=0` conserve le comportement 0.19.70.
- **Matrice MVP precalculee** : `Globals` Sodium ne porte plus `Projection` + `ModelView` mais un seul `mat4 MVP` calcule par JOML (UBO 128 octets), le vertex shader fait une seule multiplication matrice-vecteur par sommet.


## 0.19.70 (options JVM pour les diagnostics perf)

- `-Dxalvulkan.blaze.slots=2|3|4` (ou `XALVULKAN_BLAZE_SLOTS`) pour A/B le nombre de frames Vulkan en vol (defaut 3).
- `-Dxalvulkan.sodium.flat=1`, `-Dxalvulkan.sodium.nofog=1`, `-Dxalvulkan.sodium.notex=1` (ou variables `XALVULKAN_SODIUM_*`) pour attribuer le cout GPU de la passe Sodium depuis les Arguments JVM du launcher.


## 0.19.69 (perf : 3 frames en vol, passe Sodium solid sans discard, brouillard precalcule, cache de binds)

- **3 frames en vol par defaut** : `VkBlazeEncoder.SLOTS = 3` (`XALVULKAN_BLAZE_SLOTS` accepte 2 a 4 pour A/B), afin de masquer la latence GPU/presentation (`slotWaitUs`) ; `slots=` ajoute a `xal-perf.txt`. Cout memoire : +1 slot (~32 Mo d'arenes snapshot/staging).
- **Sodium-Vulkan, variantes de shader par passe** : `solid` et `translucent` sont compiles sans branche `discard` (early-Z possible sur le terrain opaque), `cutout` conserve le seuil alpha. Les pipelines sont mis en cache par variante et l'etat cull/depth/blend est journalise a la creation.
- **Brouillard precalcule** : `Globals.FogParams` (scale/bias environnement et render) est calcule cote CPU, supprimant les divisions par fragment ; UBO `Globals` porte a 192 octets.
- **Diagnostic Sodium** : nouveau `%TEMP%\xal-sodiumperf.txt` (moyennes/frame de regions, draws indirects et indices par passe solid/cutout/translucent) ; options de debug `XALVULKAN_SODIUM_FLAT`, `XALVULKAN_SODIUM_NOFOG`, `XALVULKAN_SODIUM_NOTEX`.
- **Cache de binds** : `BlazePass` ignore les `vkCmdBindVertexBuffers`/`vkCmdBindIndexBuffer` identiques dans une meme render pass.


## 0.19.68 (diagnostic GPU : option JVM `-Dxalvulkan.blaze.gputime=1`)

- **Timestamps GPU activables par argument JVM** : en plus de `XALVULKAN_BLAZE_GPUTIME=1`, `-Dxalvulkan.blaze.gputime=1` (ou `=true`, ou propriété présente) active les timestamps Vulkan par render pass déjà ajoutés en 0.19.67 ; `=0`/`false`/`off`/`no` les désactivent. Pratique pour ajouter l'option dans les « Arguments JVM » d'une instance XalLauncher sans variable d'environnement. Sortie inchangée : `%TEMP%\xal-gputime.txt`.

## 0.19.67 (perf GPU/Sodium : timestamps GPU, render passes CLEAR, passes Sodium fusionnees, swapchain)

- **Diagnostic GPU** : nouveaux timestamps Vulkan par render pass (actives par `XALVULKAN_BLAZE_GPUTIME=1`, ecrits dans `%TEMP%\xal-gputime.txt` : total GPU/frame + top passes avec dimensions, marqueurs `C`=clear couleur, `D`=clear profondeur). Ajout dans `xal-perf.txt` de `gpuUs`, `frameCpuUs`, `presentCallUs`, `sodiumMerge` et des totaux µs/frame par categorie (`shadowTotUs`, `uniformTotUs`, `setTotUs`, `dynTotUs`, `bindTotUs`, `setUniTotUs`, `vbindTotUs`, `drawTotUs`, `writeTotUs`, `passTotUs`).
- **Render passes avec `loadOp=CLEAR`** : le cache de render passes est indexe par `(colorFormat, depthFormat, clearColor, clearDepth)` ; les clears couleur/profondeur complets passent par `VkRenderPassBeginInfo.pClearValues` au lieu de charger l'ancien contenu puis `vkCmdClearAttachments` (moins de bande passante GPU).
- **Presentation** : le pass de presentation utilise `loadOp = DONT_CARE` (le quad plein ecran couvre toute l'image), et la verification de taille de fenetre dans `BlazePresenter.ensureSwapchain()` n'interroge GLFW que toutes les 15 frames (les cas `OUT_OF_DATE`/`SUBOPTIMAL` forcent toujours la reconstruction).
- **Swapchain** : nombre d'images porte a `minImageCount + 2` (borne par `maxImageCount`) pour reduire les attentes de `vkAcquireNextImageKHR`.
- **Sodium-Vulkan** : les render passes Sodium peuvent rester ouvertes entre deux appels de rendu quand la cible (vues couleur/profondeur, dimensions) est identique — `sodiumMerge` compte les fusions SOLID/CUTOUT/TRANSLUCENT ; la pass est fermee automatiquement avant toute autre commande hors render pass (transition/barriere, nouvelle pass, submit, resize, close, presentation).

## 0.19.66 (perf Blaze3D/Sodium-Vulkan : pipelining 2 frames, barrieres ciblees, instrumentation)

- **Pipelining 2 frames (CPU/GPU)** : `VkBlazeEncoder` gere desormais `SLOTS = 2` slots independants (command buffer, fence, pool de descripteurs, arenes staging/snapshot 16 Mo, ombres vertex, listes de destruction differee). `BlazePresenter` soumet et presente sans `vkWaitForFences` ; le fence d'un slot n'est attendu qu'a sa reutilisation (`openFrameLocked`), ce qui permet d'enregistrer la frame N+1 pendant que le GPU execute la frame N. Semapere `imageAvailable` par slot, semaphores `renderFinished` par image conserves, `markPresentedFrame` libere le slot apres soumission.
- **Ressources differees par slot** : graveyard et destructions (`destroyOrDefer`, `forget`, fermeture de buffers/textures) sont rattaches au slot de la frame qui peut encore les referencer ; le recyclage dans le pool passe par `Blaze.destroyLater` (plus de retour au pool avant le fence de la frame concernee). `cleanupAllSlotsAfterIdle()` solde tout apres `vkQueueWaitIdle`/`vkDeviceWaitIdle` (resize, `beforeSwapchainClose`, `close`).
- **Barrieres d'images ciblees** : `VkBlazeEncoder.barrier()` n'utilise plus `ALL_COMMANDS` en source/destination mais des paires stage/access par layout (couleur/profondeur/shader-read -> `GRAPHICS_STAGES`, transfert -> `TRANSFER`, `UNDEFINED` -> `TOP_OF_PIPE`), avec dependance de sous-passe et access masks de rendu etendus pour couvrir les frames precedentes.
- **Sodium-Vulkan** : le tampon indirect est double (un anneau par slot d'encodage, aligne sur `currentSlot()`), les copies CPU de `copyBufferSubData` attendent les autres slots uniquement quand un upload a lieu (`BlazeVulkanBridge.awaitUploadSafety()`), et `SodiumVkTerrains.render` cumule son temps (`sodiumUs`). Les uploads de textures hors render pass ne forcent plus de `submitAndWait` (`BATCH_LIMIT` par defaut 256 au lieu de 1 ; `XALVULKAN_BLAZE_BATCH=1` reste disponible).
- **Instrumentation `%TEMP%\xal-perf.txt`** : `msFrame` a 2 decimales + `msMax`, `slotWaitUs`, `sodiumUs xN`, compteurs `waitCalls`, `waitCopy` (copyTextureToBuffer), `waitPass` (lots de passes), `waitUp` (uploads), `waitPool` (pool de descripteurs epuise).
- **Divers** : `BlazePresenter` ne met a jour le set de presentation que si la vue change ; `BlazeResources.BlazeBuffer.close()` recycle via la file differee du slot.

## 0.19.65 (FIX blocs invisibles : ordre des octets du mapping Sodium)

- **Symptome** : terrain charge, seuls l'eau et la lave (passes translucides) s'affichent ; tous les blocs SOLID/CUTOUT sont invisibles, sans erreur ni repli OpenGL.
- **Cause** : `SodiumVkCommandList.mapBuffer` renvoyait `view.slice()` (ou `duplicate()`), or `ByteBuffer.duplicate()`/`slice()` creent toujours un buffer en `BIG_ENDIAN` (spec Java). `SharedQuadIndexBuffer.IndexType.INTEGER.createIndexBuffer` ecrit alors les indices u32 en gros-boutiste via `asIntBuffer()` -> le GPU lit des indices corrompus (0x04000000, 0x05000000, ...) -> triangles degeneres -> blocs invisibles. Les sections translucides triees (eau/lave) utilisent un index local construit depuis un `NativeBuffer` LWJGL (ordre natif) : elles restaient correctes.
- **Correctif** : la vue mappee est remise en `ByteOrder.nativeOrder()` avant d'etre exposee (`SodiumVkCommandList.mapBuffer`), comme le fait deja `VkBlazeEncoder.mapBuffer`.
- Concerne aussi les sections translucides non triees qui utilisent l'index partage (elles s'afficheront desormais correctement).
## 0.19.64 (FIX crash a l'entree dans le monde : staging buffers mappes de Sodium sur Vulkan)

- **Cause** : Sodium 0.8.12 cree ses buffers de transfert via `MappedStagingBuffer` (`CommandList.createImmutableBuffer` + `mapBuffer` avec flags persistants) et `GlBufferStreamer` (memes appels) ; notre `SodiumVkCommandList` jetait `Appel OpenGL-only de Sodium atteint sur le backend Vulkan` des le `RenderRegionManager.<init>` -> crash a la connexion au monde.
- **`createImmutableBuffer`** : alloue un buffer Vulkan hote (usage vertex/index/uniform/copie) et l'attache au `GlImmutableBuffer` via `SodiumVkBuffer`.
- **`mapBuffer` / `unmap`** : le mapping est desormais une **vue directe** (zero copie) sur la memoire hote coherente du buffer Vulkan (`BlazeVulkanBridge.mappedView`), decoupee a `[offset, offset+longueur)`. Plus d'allocation `memAlloc`/`memFree` par mapping ; `unmap` ne fait que detacher le mapping.
- **Copies et uploads** : `copyBufferSubData`, `uploadData`, `uploadDataToOffset` passent par `MemoryUtil.memCopy` sur les adresses natives (rapide, sans toucher aux positions des `ByteBuffer`) ; `allocateStorage` reutilise le buffer Vulkan existant si sa taille suffit (evite de recreer un buffer a chaque upload du staging de repli).
- **Rendu terrain** : les transitions de layout de l'atlas et de la lightmap sont faites **avant** `beginCustomPass` (une transition d'image est interdite a l'interieur d'une render pass Vulkan).
- Toujours en opt-in : `-Dxalvulkan.blaze=vulkan -Dxalvulkan.blaze.sodium` (ou `-Dxalvulkan.blaze=force`).
- **Profondeur** : le shader de terrain applique le remap de profondeur OpenGL [-1,1] -> Vulkan [0,1] (gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5, comme BlazeShaders pour les pipelines vanilla, conditionne a BlazeFeatures.zRemap).

## 0.19.63 (FIX : `-Dxalvulkan.blaze=force` etait ignore, le jeu restait en OpenGL)

- **Cause** : `Blaze.detectMode()` n acceptait que `auto`, `true|on|1` et `vulkan` ; la valeur `force` retombait sur `null` -> `REQUESTED=false` -> aucun backend Vulkan installe, `-Dxalvulkan.blaze.sodium` restait donc sans effet (jeu en OpenGL, ~1350 FPS).
- **Correctif** : `force`, `forced` et `always` sont acceptes comme alias de `vulkan`. Documentation inchangee : `-Dxalvulkan.blaze=vulkan -Dxalvulkan.blaze.sodium` reste la forme recommandee (le module Sodium reste en opt-in).
- **Diagnostic** : `SodiumVk.active()` journalise une seule fois pourquoi le module est inactif (`backend Vulkan inactif`, drapeau manquant, mod `sodium` absent) et `Blaze.lastStep()` est expose.
## 0.19.62 (Sodium-Vulkan : fidelite de la passe et options Sodium)

- **Passe indexee** : comme Sodium, l index par region (tessellation indexee) n est utilise que pour le translucide (`pass.isTranslucent() && indexed`) ; les passes SOLID/CUTOUT utilisent l index partage (`SharedQuadIndexBuffer`) avec `ensureCapacity`.
- **Culling des faces** : `useBlockFaceCulling` est lu depuis `SodiumClientMod.options().performance` (au lieu d un `true` fixe) pour remplir les batches exactement comme Sodium.
- **Docs** : `docs/SODIUM-VULKAN.md` (etat 0.19.61, reste a faire) et README mis a jour.
## 0.19.61 (Sodium-Vulkan : terrain de Sodium rendu en Vulkan natif — pipeline, uniforms, draws indirects, mixin `DefaultChunkRenderer`)

- **Renderer de terrain Vulkan** (`SodiumVkTerrains`, package `org.xaltar.xalvulkan.blaze`) : le `DefaultChunkRenderer` de Sodium 0.8.x est remplace (mixin `DefaultChunkRendererMixin`, `@Inject HEAD + cancel`) par un rendu Vulkan dans la frame XalVulkan, toujours derriere `-Dxalvulkan.blaze.sodium`.
- **Pipelines** : un `VkPipeline` par passe (SOLID / CUTOUT / TRANSLUCENT, etats cull/depth/blend repris du `RenderPipeline` vanilla de la passe), vertex input du format `CompactChunkVertex` (stride 20 : `uvec2` position, `RGBA8` couleur normalisee, `u16x2` texcoord, `u8x4` lumiere/materiau/index de section), push constant par region (`origin - camera` + cutout), `VK_DYNAMIC_STATE_VIEWPORT/SCISSOR`.
- **Descriptors** : set 0 = UBO `Globals` (projection, modelview, brouillard, shrink texcoord, taille de texel), atlas de blocs (sampler de la passe) et lightmap (`LightTexture` + sampler clamp/linear) ; ring de 64 sets/buffers indexe sur le numero de frame Vulkan (`VkBlazeEncoder.frameSerial()`), aucune reecriture d'un set encore en vol.
- **Draws indirects** : les `MultiDrawBatch` de Sodium (pointeurs par commande) sont traduits en `VkDrawIndexedIndirectCommand` dans un tampon hote dedie (262 144 commandes), `vkCmdDrawIndexedIndirect` par region ; index partage pour les passes opaques, index par region pour le translucide indexe.
- **Shaders** (`assets/xalvulkan/shaders/sodium/terrain.vsh|fsh`, GLSL 450) : decodage exact du format compact (position 20 bits deinterleavee, section locale `_draw_id`, lumiere `xy/256`, cutoff `(material >> 1) & 3`), brouillard cylindrique + spherique (environmental + render), atlas + lightmap. Le fondu de chunk (`u_chunkFades`) n'est pas encore reproduit (cutout actif par push constant).
- **Divers** : `VkBlazeEncoder.frameSerial()` (compteur de frame), `xalvulkan.sodium.mixins.json` + `DefaultChunkRendererMixin`. Aucun changement pour les joueurs tant que `-Dxalvulkan.blaze.sodium` n'est pas passe.

## 0.19.60 (socle du module Sodium-Vulkan : buffers et CommandList de Sodium sur Vulkan, dormant)

- **Objectif** : faire tourner le renderer de terrain OpenGL de Sodium 0.8.x sur le backend Vulkan de XalVulkan (approche mixins, comme Polydium). Ce socle ne change rien au jeu tant que le renderer de terrain n est pas branche : tout est derriere `-Dxalvulkan.blaze.sodium`.
- **Build** : dependance `compileOnly` Sodium (`maven.modrinth:sodium:mc1.21.11-0.8.12-fabric`, depot Modrinth), sources `org.xaltar.xalvulkan.sodium.*` exclues des cibles non 1.21.11, config mixin `xalvulkan.sodium.mixins.json` + plugin `SodiumMixinPlugin` (mixins appliques seulement si le mod `sodium` est present).
- **`BlazeVulkanBridge`** : `createBuffer(label, taille, usage)` (buffer Vulkan hote mappe) et `mappedView(GpuBuffer)` pour les modules externes.
- **`SodiumVkCommandList`** : implemente le `CommandList` de Sodium sur nos buffers Vulkan (allocation, upload, copie, mapping, fence no-op) -> plus aucune allocation ni upload GL pour Sodium.
- **Mixins** : `GlBufferMixin` (plus de `glGenBuffers` quand le module est actif, buffer Vulkan attache) et `GLRenderDeviceMixin` (`createCommandList` renvoie notre CommandList).
- Prochaine etape : `SodiumVkRenderer` (pipeline + shader de chunk maison, draws indirects, uniforms par region) et `DefaultChunkRendererMixin`, puis reactivation de Sodium en mode `auto`.

## 0.19.59 (compat Sodium : garde-fou + logs pipelines)

- **Cause du crash a l entree dans le monde (sans Voxy)** : Sodium 0.8.12 (seule version 1.21.11) est **OpenGL-only pour le terrain** : `ShaderChunkRenderer.begin` caste la texture couleur du `RenderTarget` en `GlTexture` (`class_10868`) pour fabriquer un FBO GL (`GlTexture.getFbo`), puis passe par l encodeur GL de MC (`GlCommandEncoderAccessor`, mixin Sodium) et ses propres programmes GL (`GlProgram`, `GlBuffer`, MDI GL46). En mode device Vulkan, `BlazeTexture` n est pas une `GlTexture` -> `ClassCastException`.
- **Garde-fou etendu** (`Blaze.beginInstall`) : en mode `auto`, rester en OpenGL si un mod au renderer de terrain OpenGL-only est charge (`sodium`, `voxy`) ; en mode force, avertissement explicite. `-Dxalvulkan.blaze.force=true` ignore les garde-fous (tests).
- **Logs pipelines** : le log "pipeline ... compile en N ms" n est plus emis a chaque changement de pipeline dans chaque passe (des centaines de lignes/s en menu) mais une seule fois, a la vraie creation du pipeline (`BlazePipelines.pipeline`).
- Note : Sodium sur Vulkan demande un renderer Vulkan dedie (module en cours, 0.19.60+).

## 0.19.58 (pont BlazeVulkanBridge + dynamic rendering : le backend Vulkan s'ouvre aux renderers tiers, socle d'un Voxy-Vulkan)

- **`BlazeVulkanBridge`** (package `org.xaltar.xalvulkan.blaze`, API publique) : device Vulkan de XalVulkan (instance, physical device, device, file graphique, famille de file), `frameCommandBuffer()` (command buffer de la frame en cours), **cible courante** (`target()` : `VkImage`, `VkImageView` d'attachement, formats Vulkan, dimensions), conversions `vkImage(GpuTexture)` / `vkImageView(GpuTextureView)` / `vkFormat(GpuTexture)` pour les textures Blaze3D, et `dynamicRendering()`.
- **Fenetre de rendu externe** : `beginExternal(label)` verrouille la frame, demarre le command buffer si besoin et transitionne la cible en `COLOR_ATTACHMENT_OPTIMAL` / `DEPTH_STENCIL_ATTACHMENT_OPTIMAL` ; un renderer tiers (fork de Voxy) enregistre alors son propre `vkCmdBeginRendering ... vkCmdEndRendering` (dynamic rendering) **dans la frame XalVulkan**, sans second device ni interop GL ; `close()` (try-with-resources) remet les layouts suivis et deverrouille.
- **`VK_KHR_dynamic_rendering`** activee en option a la creation du device (`VulkanContext.dynamicRendering()`), en plus de `VK_KHR_swapchain`.
- Aucun changement de rendu ni de comportement par defaut.

## 0.19.57 (compat Voxy : garde-fou en mode auto)

- **Constat** : Voxy (id `voxy`, inchange dans les forks type Voxyrium) n'a **aucun renderer Vulkan en 1.21.x** : seul le renderer OpenGL existe (`MDICSectionRenderer`, appels GL directs) et `SoftwareModelTextureBakery.setupTexture` caste la texture d'atlas en `GlTexture` (`ClassCastException` au chargement du monde). Leur renderer Vulkan n'existe que pour 26.2+ (PR MCRcortex/voxy#614, non fusionne) et **adopte** le device Vulkan natif de Minecraft 26.2 via `IVkHost`.
- **`Blaze.beginInstall`** : en mode `auto`, si le mod `voxy` est charge -> rester en OpenGL au demarrage (log explicite) au lieu d'installer le device Vulkan (qui crashait a l'entree dans le monde). En mode force `vulkan`, installation inchangee + avertissement (Voxy crashera).
- Pour utiliser le mode Vulkan avec Voxy installe : desactiver Voxy (`mods-disabled`).
## 0.19.56 (FIX compat Iris : AssertionError "Why." de GpuTexture.iris$getGlId lors du chargement des textures)

- **Cause reelle du crash du pack (XalVulkan + XalOptimizer + Iris + ...)** revelee par les mixins 0.19.55 : `java.lang.AssertionError: Why.` dans `com.mojang.blaze3d.textures.GpuTexture.iris$getGlId` appele par le mixin Iris `MixinAbstractTexture.afterGenerateId` (`TextureTracker.trackTexture`). Le mixin Iris `MixinGpuTexture2` sur la classe de base `GpuTexture` jette cette erreur pour toute texture qui n'est pas une `GlTexture` ; seule `GlTexture` (mixin `MixinGpuTexture`) fournit une vraie implementation.
- **Correctif** : `BlazeTextures.BlazeTexture` implemente desormais `public int iris$getGlId()` (id factice stable derive de l'image) et `public void iris$markMipmapNonLinear()` (no-op) -> les surcharges JVM remplacent l'implementation de base d'Iris, `TextureTracker` peut enregistrer nos textures et le chargement continue. Les shaders Iris restent sur OpenGL en mode `auto` (un shaderpack actif = pas de backend Vulkan).
- Consequence : les crash-reports redeviennent lisibles (mixins 0.19.55) et le jeu n'est plus arrete au chargement par Iris.
## 0.19.55 (FIX diagnostic : l'exception d'origine etait masquee par une NPE du generateur de crash vanilla)

- **Cause de l'arret silencieux identifiee** (grace aux diagnostics 0.19.54) : apres `vue minecraft:missing/0 mip 0+1`, une exception est levee ; Minecraft tente d'ecrire son rapport de crash et **plante a son tour** dans `CrashReportCategory.validateStackTrace` (`StackTraceElement.getFileName()` vaut `null` pour une frame issue d'une classe sans attribut `SourceFile` -> `NullPointerException: Cannot invoke "String.equals(Object)"`). Cette NPE masque l'erreur reelle : aucun `crash-*.txt`, aucun `hs_err`, et le JVM s'arrete proprement (hooks executes).
- **`CrashReportSectionSafeMixin`** : `@Redirect` sur `StackTraceElement.getFileName()` dans `validateStackTrace` (null -> "") -> le generateur de rapport termine, **le crash-report est ecrit** et le jeu affiche la vraie erreur.
- **`CrashReportSourceMixin`** : a la construction d'un `CrashReport`, l'exception d'origine (message + classes/chaines completes, avec `file=<null>` signale) est ecrite dans `%TEMP%\xal-crash-source.txt` -> la cause reelle est disponible meme si le rapport echoue.
- Les deux mixins sont declares dans `xalvulkan.blaze.mixins.json` (client).

## 0.19.54 (diagnostic : arret sans crash report — journal d'etapes, piles de threads, echecs du device)

- Constat sur un pack (199 mods, AMD RX 9070 XT) : le jeu s'arrete juste apres `vue minecraft:missing/0 mip 0+1` (1024x1024 RGBA8), **sans** rapport de crash Java, **sans** `hs_err`, **sans** `Blaze.fail` — seul le hook d'arret s'execute.
- **Arret trace** : le hook d'arret ecrit `%TEMP%\xal-shutdown.txt` = derniere etape, anneau des 80 dernieres etapes horodatees, et **piles de tous les threads**.
- **Exceptions non attrapees** : `Thread.setDefaultUncaughtExceptionHandler` ecrit `%TEMP%\xal-uncaught-<thread>.txt` (thread, etape courante, pile complete).
- **Echecs du device captures** : `createTexture`, `createTextureView`, `createSampler` journalisent toute `Throwable` (avec dimensions/format/mips/couches/etat) dans `%TEMP%\xal-fail.txt` et sur stderr avant de la relancer.
- Aucun changement de comportement de rendu.

## 0.19.53 (perf : memoire hote CACHEE, pooling des buffers, uploads textures en arene, plus d'attentes par ressource)

- **Memoire hote CACHEE** : `BlazeResources.memoryType` prend d'abord un type `HOST_VISIBLE|HOST_COHERENT|HOST_CACHED` (0xE) au lieu du type coherent simple (0x6, non cache) -> lectures/ecritures CPU des buffers ~10x plus rapides (snapshot d'uniforme 1,0 µs -> ~0,3 µs, shadow 25 µs -> 1 µs). Le `PIPEDUMP`/`xal-perf.txt` liste les types de memoire (`mem=`).
- **Pool de buffers** (`BlazeResources.POOL`) : un buffer ferme est recycle par (usage, taille) apres la frame (jamais detruit/realloue a chaque image) -> `vkCreateBuffer`/`vkAllocateMemory`/`vkMapMemory`/`vkFreeMemory` supprimes en regime etabli (monde : ~56 creations/destructions par frame -> 0).
- **`destroyOrDefer` sans attente** : plus de `vkQueueWaitIdle` + `cleanup()` par ressource detruite ; tout est differe au `cleanup()` de fin de frame (apres attente GPU). `drainRecycle()` y remet les buffers au pool.
- **Uploads de textures par arene de staging** : `uploadLocked` reserve un offset dans l'arene de staging de la frame (16 Mo) et enregistre `vkCmdCopyBufferToImage` -> plus de buffer dedie alloue libere a chaque upload, plus de `submitAndWait` par upload (le `graveyard` reste vide donc pas de soumission forcee). Repli ancien chemin si l'arene est pleine ou si une render pass est ouverte.
- **Bind d'uniformes direct** : si le buffer d'uniforme n'a pas ete ecrit par CPU depuis la frame precedente (`cpuWritten`), on lie le buffer du jeu avec son offset (zero copie) ; sinon snapshot comme avant.
- **Divers CPU** : `BlazeFence.awaitCompletion` repond immediatement (comme VulkanMod) au lieu de `submitIfIdle` + `vkDeviceWaitIdle` (~250 µs x 7 par frame) ; cache des noms de bindings et des localisations de pipeline (`BlazePipelines.bindingNames/location`) ; `dynamicOffsets` sur tableau reutilise ; reads des uniformes pour les dumps uniquement si diagnostic ; `PIPEDUMP`/`QUAD_TRACE` gardes par `DETAIL`.
- **Profilage** : `xal-perf.txt` (par section, toutes les 200 frames) + echantillonneur de pile `XALVULKAN_BLAZE_SAMPLES=1` -> `xal-samples.txt`.
- **Mesure** : monde (896 draws, 17 passes) 11,7 ms -> **3 ms** par frame (~85 -> ~330 fps).

## 0.19.52 (perf : writeToBuffer en staging GPU (approche VulkanMod) + profilage par section)

- **`writeToBuffer` facon VulkanMod** : les octets sont copies dans une arene de staging (16 Mo, memoire hote) puis **`vkCmdCopyBuffer` + barriere** sont enregistres dans le command buffer de la frame. L'ordre copie/draw est garanti par le GPU -> **plus de copie CPU dans le buffer cible ni de shadow (`snapshotBuffer`) pour ces ecritures** (le buffer est lie directement). Repli automatique sur l'ancien chemin (copie CPU + shadow) si un render pass est ouvert, si l'arene est pleine ou si l'offset/taille n'est pas multiple de 4.
- **Profilage leger** : temps cumules par section (shadow, snapshot uniforme, set de descripteurs, offsets dynamiques, bind texture/uniformes/vertex, draw, writeToBuffer + nb de copies staging, submit, waitIdle, cleanup, acquire, waitFence, presentKHR, release) -> `%TEMP%\xal-perf.txt` toutes les 200 frames (moyennes par frame en µs), remis a zero ensuite.
- Le log FPS 200 frames indique aussi `perfFrames`.

## 0.19.51 (FIX pool : type UNIFORM_BUFFER_DYNAMIC + trace xal-fail.txt)

- **Fix du crash 0.19.50** : `vkAllocateDescriptorSets` echouait (`VK_ERROR_OUT_OF_POOL_MEMORY`) parce que le `VkDescriptorPool` ne declarait pas `VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC` (ajoute, 393216 entrees).
- **Resultat mesure** (ecran titre, 200 frames) : `sets` 31221 → **1017** (÷31), `updDesc` 31221 → **1017**, `binds` inchange (1 par draw), `snaps` ~53k, `submits` 172.
- `Blaze.fail` ecrit desormais la stacktrace dans `%TEMP%\xal-fail.txt` (le log XalLog n'etait pas capte).

## 0.19.50 (perf : UBO en dynamic offsets + cache de descriptor sets par frame)

- **Mesure 0.19.49** (ecran titre, ~156 draws/frame) : `sets=31221` et `updDesc=31221` par 200 frames → **1 set alloue + 1 reecriture complete des descripteurs par draw**, plus `binds=31221`.
- **Optimisation** : les UBO sont declares en `VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC` (les unites sont deja copiees dans l'arene des snapshots) → l'offset est passe au `vkCmdBindDescriptorSets`. Le set est mis en cache dans la frame par etat (pipeline + vues/samplers des textures + texels + tailles des UBO) ; deux draws qui ne different que par les offsets d'uniformes (cas du monde entier par ex.) reutilisent **le meme set**. Le cache est vide a chaque frame (le pool de descripteurs est reset).
- `dynamicOffsets()` construit le tableau d'offsets (int[], ordre croissant des bindings) ; `BlazePass.flush()` utilise `cachedSet` + bind avec offsets.

## 0.19.49 (mesure perf : compteurs draws/sets/updateDesc/snapshots/submits/binds)

- **Bugs inventaire resolus** (clear de region 0.19.48) : « cr » et scroll Search Items affichent toutes les icones.
- **Mesure perf** : `%TEMP%\xal-shadowperf.txt` (toutes les 200 frames) ajoute `draws`, `sets` (freshDescriptorSet), `updDesc` (updateDescriptors), `snaps` (snapshots UBO/vertex), `submits`, `binds` pour cibler les optimisations FPS.
- Mesure existante : `shadowCalls=8004` pour 81000 frames → la copie de shadow n'est plus un cout.

## 0.19.48 (FIX inventaire : clear de REGION de l'atlas (variante avec x,y,w,h))

- **Cause des deux bugs d'inventaire (« cr » et scroll Search Items apres Bamboo Fence Gate)** : quand le jeu **reattribue un slot** de l'atlas (`drawToSlot(slotX, slotY, clear=true, item)`) il appelle `clearColorAndDepthTextures(color, 0, depth, 1.0, slotX, slotY, 32, 32)` — la surcharge **avec region**. Notre implementation ignorait la region et faisait un clear **global** des deux textures → a chaque slot reattribue, tout l'atlas etait efface → seules les dernieres icones bakees restaient visibles. Les reattributions commencent au 1er scroll et lors d'une recherche (les 45 slots precedents sont reutilises).
- **Correctif** (equivalent VulkanMod) : la surcharge avec region fait un vrai clear partiel — mini render pass sur la texture cible (loadOp LOAD, finalLayout SHADER_READ) + `vkCmdClearAttachments` avec un `VkClearRect` a la position du slot, **Y inverse** (`yVk = hauteur - h - y`, le jeu donne y depuis le bas). Scissor remis plein cadre avant (vkCmdClearAttachments y est soumis). Clear global conserve quand la region couvre toute la texture.
- `attachmentViewFor(BlazeTexture)` : variante de `attachmentView` sans vue (cache partage, cle `image*31`).
- Reference : VulkanMod `VkCommandEncoder.clearColorAndDepthTextures(..., x0,y0,w,h)` (`y0 = framebufferHeight - height - y0` + `clearAttachments`) et `GuiRendererMixin` (`submitBlitFromItemAtlas` flip V + sampler REPEAT/NEAREST).

## 0.19.47 (perf : seuil shadow a 16 Ko + compteur leger)
- Le re-snapshot des buffers mappes est restreint aux buffers <= 16 Ko (seul le buffer immediat GUI de 9 Ko en a besoin) ; compteur `%TEMP%\xal-shadowperf.txt` toutes les 200 frames. Retour a ~80 fps.

## 0.19.46 (perf : shadow a la demande limite aux petits buffers)

- **7-8 fps depuis 0.19.40** : le re-snapshot systematique des buffers mappes a chaque `setVertexBuffer`/`setIndexBuffer` recopiait **tout** le buffer (y compris de gros buffers mappes) a chaque bind.
- **Correctif** : `shadowNow` n'est appele que pour les buffers de **<= 64 Ko** (le buffer immediat GUI fait 9 Ko) ; les plus gros buffers gardent le comportement precedent (shadow uniquement via `writeToBuffer`). Les snapshots sur changement d'atlas sont desactives par defaut (inactifs sans `XALVULKAN_BLAZE_DUMPATLAS`).

## 0.19.45 (FIX destruction differee des framebuffers/vues + dump sur changement d'image d'atlas)

- **Piste retenue pour « scroll Search Items apres Bamboo Fence Gate »** : quand le jeu invalide/recree `UI items atlas` (`invalidateItemAtlas` -> `close()` de l'ancienne texture + nouvelle texture, meme label 512x512), notre `VkBlazeEncoder.forget(handle)` detruisait **immediatement** tous les framebuffers et image views du cache (`vkDeviceWaitIdle` + `vkDestroyFramebuffer` / `vkDestroyImageView`) — y compris ceux references par la command buffer **en cours d'enregistrement** -> rendu de la frame et etat suivant corrompus (icones qui disparaissent).
- **Correctif** : `forget()` **differe** la destruction (`pendingDestroy`, executee dans `cleanup()` apres le `vkQueueWaitIdle` du submit) quand une frame est ouverte (`frameOpen || currentRenderPass != 0`).
- **Diagnostic** : le dump se declenche sur **changement d'image de l'atlas** (cle label+dims+handle d'image, plus seulement label+dims) et replanifie une 2e capture 30 frames plus tard (soit avant / apres la bascule).

## 0.19.44 (retrait du dump periodique - ecran noir)

- **Regression 0.19.43** : le dump periodique (toutes les 20 frames, `debugDumpTexture` sur l'atlas ET sur la texture de frame) terminait et soumettait deux fois la command buffer en cours par frame de dump (`vkEndCommandBuffer` + submit + `vkQueueWaitIdle` + `frameOpen = false`) → ecran **completement noir**.
- **Retrait** : les readbacks de l'atlas/op de la frame ne se declenchent plus que sur drapeau (`wantAtlasDump`, changement d'atlas) et restent desactives par defaut (sans `XALVULKAN_BLAZE_DUMPATLAS`). La 0.19.42 (dump sur changement d'atlas) redevient le comportement de diagnostic.

## 0.19.43 (Phase 2.2 - diagnostic inventaire : captures periodiques pendant le scroll)

- **Resultat du dump 0.19.42** (scenario : onglet Search Items, scroll jusqu'a Bamboo Fence Gate) :
  - l'atlas **n'a jamais grandi** (seul `xal-atlas-512.raw` ; label toujours `UI items atlas 512x512`) ;
  - les UV du dernier draw `n=276` (46 quads = 1 onglet + 45 slots) pointent vers les rangees **10, 11, 12, 13, 14** de l'atlas (v = 0.6875 / 0.75 / 0.8125 / 0.875 / 0.9375) → le jeu continue d'allouer des slots dans le meme atlas apres le scroll ;
  - les passes de bake dumpes (limite 6 par pipeline) ne couvrent que la rangee 15 (debut) → l'etat apres scroll n'a pas encore ete vu.
- **Diagnostic** :
  - captures **periodiques** : une paire `xal-atlas-<w>_<slot>.raw` / `xal-frame-<w>_<slot>.raw` toutes les 20 frames (ring de 8 slots) en plus des declenchements par changement d'atlas → on obtient l'image de la frame cassee ;
  - `guisprite` jusqu'a 200 draws ; `atlas:` (passes de bake) jusqu'a 60 par pipeline.

## 0.19.42 (Phase 2.2 - diagnostic inventaire : capture au changement de taille d'atlas)

- **Symptome rapporte par l'utilisateur** (onglet Search Items, sans recherche) : tout s'affiche jusqu'a la ligne commencant par « Bamboo Fence Gate », puis presque tout disparait et le panneau devient quasiment vide. Declencheur probable : le scroll ajoute ~9 nouveaux slots par ligne et depasse les 58 cellules deja bakees → le jeu **invalide/recree l'atlas** (agrandissement) → les icones disparaissent.
- **Diagnostic** :
  - `bindTexture` (Sampler0 = `UI items atlas`) : si le label + dimensions changent, `wantAtlasDump = true` → dump declenche a chaque changement de taille d'atlas (et pas seulement aux 2 premieres frames).
  - `BlazePresenter` : jusqu'a 8 readbacks ; fichiers nommes avec la largeur : `xal-atlas-<w>.raw` / `xal-frame-<w>.raw`.
  - `guisprite` : jusqu'a 40 draws `gui_textured*` dumpes (au lieu de 3) ; en-tete `PIPEDUMP` : ajoute `tex0=` (label de Sampler0).

## 0.19.41 (Phase 2.2 - diagnostic inventaire : indices lus depuis le shadow index)

- **Retour utilisateur 0.19.40** : toujours 2 icones visibles apres « cr ». Le dump 0.19.39 montrait deja le bon shadow vertex (36 quads) → reste a verifier le **shadow de l'index buffer**, que `INDICES` n'a jamais lu (il lisait la source).
- **Diagnostic** : `dumpPipe` lit desormais les indices depuis le shadow de l'index buffer (`idBase`), ligne `STATES ... indexShadow=true/false`, et `INDICES` etendu a `indexCount <= 300` (couvre le draw n=216).

## 0.19.40 (Phase 2.2 - FIX inventaire creatif : re-snapshot des buffers mappes a chaque bind)

- **Resultat du dump 0.19.39** : `shadow=true` sur les draws GUI et les `QUADS` lus depuis le shadow sont les bons (36 quads, UV correctes) — mais la frame montre toujours 2 icones. Explication : le jeu obtient **une seule fois** la vue mappee (`mapBuffer`) puis **ecrit directement dedans** pour tous les lots suivants, sans rappeler `mapBuffer` → mon invalidation ne se declenchait qu'au 1er map → le **shadow de l'index buffer** restait fige sur son etat du 1er bind (~12 indices ecrits = 2 quads), les quads suivants lisant des indices nuls.
- **Correctif** : `VkBlazeEncoder.mappedBuffers` retient les buffers deja passes par `mapBuffer` ; `BlazePass.setVertexBuffer` / `setIndexBuffer` re-snapshottent **systematiquement** (`enc.shadowNow`) tout buffer mappe avant de binder — le shadow reflete donc le contenu exact au moment du draw. Cout : copie de `size()` (~9 Ko pour le buffer immediat GUI) par bind, negligeable ; les gros buffers de chunks (jamais mappes) ne sont pas concernes.

## 0.19.39 (Phase 2.2 - FIX inventaire creatif : shadow des buffers ecrits par mapping)

- **Cause racine de l'inventaire** : le dump 0.19.38 montre `shadow=false` pour les draws `gui_textured_premultiplied_alpha` (les icones), alors que les passes de l'atlas ont `shadow=true`. Le buffer immediat du GUI est ecrit par **mapping** (`mapBuffer`), pas par `writeToBuffer` → aucun snapshot n'etait pris → le GPU lisait le contenu **relu plus tard dans la frame** (le meme buffer est reecrit pour les sprites suivants) → seuls ~2 quads sur 36 correspondaient (slot 0 et 1 visibles, slots 2..8 vides dans `xal-frame.raw`).
- **Correctif** :
  - `BlazePass.setVertexBuffer` / `setIndexBuffer` : si le buffer n'a pas de shadow, `enc.shadowNow(blaze)` prend un snapshot immediat de son contenu avant de binder (comme pour les buffers ecrits par `writeToBuffer`).
  - `VkBlazeEncoder.mapBuffer` et `copyToBuffer` : invalident le shadow du buffer (son contenu va changer) → le prochain `setVertexBuffer`/`setIndexBuffer` en reprend un.
  - `shadowNow` : point d'entree package-private vers `snapshotBuffer`.

## 0.19.38 (Phase 2.2 - diagnostic inventaire : dump du shadow reellement lie au GPU)

- **Resultat du dump 0.19.37** (`xal-frame.raw`, 854x480) : la projection GUI du jeu couvre 427x240 (GUI scale 2) → les quads a (125..269, 70..142) sont a l'ecran en x 250..538, y 140..284 (dans le panneau). Zoom ASCII des slots de la grille : **slot 0 et slot 1 = icones nettes, slots 2..8 = vides** → le draw `n=216` ne rend que ~2 quads sur 36 alors que la source contient les 36 UV correctes.
- **Diagnostic** : `PIPEDUMP` lit desormais le **shadow de l'arene** (le buffer/offset reellement lies au GPU via `enc.vertexShadow` + nouvelle `vertexShadowView`) au lieu du buffer source ; ligne `STATES ... shadow=true/false` ajoutee. Permet de voir si les 34 quads manquants sont presents/corrompus dans le shadow.

## 0.19.37 (Phase 2.2 - diagnostic inventaire : contenu brut de la frame finale)

- **Resultat du dump 0.19.36** (`xal-atlas.raw`, 512x512) : l'atlas est **correct** — grille 16x16 : rangees 12..15 remplies ; les cellules (13,15)/(14,15)/(15,15) contiennent des icones de blocs 3D (moyenne RGB 85/67/40 = gris « cracked_... » rechauffe par le lightmap chaud, coherent avec la sequence alphabetique de « cr »), les onglets rouges sont en (3,15) (8,15) (10,15) (11,15). Donc atlas, UV, etats, sampler et liaison sont tous corrects : l'anomalie est dans l'image produite.
- **Diagnostic ajoute** : au present qui suit le draw des icones, `debugDumpTexture` dumpe aussi la **texture de frame `Main`** -> `%TEMP%\xal-frame.raw` (854x480 RGBA) en plus de `xal-atlas.raw`, pour lire directement la zone de la grille du creatif dans l'image finale.

## 0.19.36 (Phase 2.2 - diagnostic inventaire : contenu brut de l'atlas en fichier)

- **Resultat du dump 0.19.35** : les etats du pipeline des icones sont corrects (`gui_textured_premultiplied_alpha` : `depthTest=NO_DEPTH_TEST`, `blend=(ONE, ONE_MINUS_SRC_ALPHA)`, `cull=true` equivalent GL, `writeDepth` non applique car depthTest off), `ColorModulator=(1,1,1,1)`, et les **36 UV** des quads « cr » lisent exactement les cellules remplies de l'atlas (3 en rangee 15 : 13..15, 16 en rangee 14, 16 en rangee 13, 1 en rangee 12 = 36 ; `CELLS` 0.19.33 : rangees 12..15 remplies, 58 cellules).
- **Diagnostic** : `debugDumpTexture` ecrit aussi le contenu brut de la texture (RGBA 512x512) dans `%TEMP%\xal-atlas.raw` quand le label contient `UI items atlas` — permet de verifier cellule par cellule ce que contient reellement l'atlas.

## 0.19.35 (Phase 2.2 - diagnostic inventaire : etats de pipeline + ColorModulator + UV des 36 quads)

- **Confirme par l'utilisateur** : le contour de bloc est fonctionnel et parfait (0.19.34, stride 24 via `VertexFormatAlignMixin`). Le pipeline `lines` a desormais un stride de 24 (48 vertices x 24 = 1152 octets).
- **Resultat du dump 0.19.34** : tout est coherent cote donnees pour la recherche « cr » — 36 icones en grille 9x4 (`n=216`, `bv=132`), UV de chaque quad dans une cellule remplie de l'atlas (1er quad : u 0.8125→0.875 = cellule 13, v 0.9375→1.0 = rangee 15, pixels x 416..448 y 480..512 ; `CELLS` 0.19.33 : 58 cellules remplies, rangees 12..15). Le draw `n=72` (12 quads) est en fait celui des icones d'onglets (y=33 et y=191).
- **Diagnostic ajoute au `PIPEDUMP`** : ligne `STATES` (depthTest, writeDepth, wantsDepth, blend, cull du RenderPipeline) + `MOD` (ColorModulator, dynDump[16..20]) ; `QUADS` etendu aux draws <= 600 indices (les 36 quads des items au lieu de 12).

## 0.19.34 (Phase 2.2 - FIX contour de bloc : alignement du stride 23 -> 24)

- **Cause du contour « a l'infini »** : en Vulkan, le `stride` d'un vertex binding doit etre un **multiple de 4** (`VUID-VkVertexInputBindingDescription-stride`). Le format `POSITION_COLOR_NORMAL_LINE_WIDTH` du jeu a `LineWidth` (R32_SFLOAT) a l'**offset 19** → stride **23** → lecture des vertices de travers (positions aberrantes) → lignes infinies. Le dump du shader `lines` patché (0.19.33) confirme que le shader est sain (`lineOffset = vec2(0.0)`, z-remap ok, attributs 0/1/2 = Position/Color/Normal).
- **Correctif** : nouveau mixin `VertexFormatAlignMixin` (`VertexFormat.Builder.add`) qui aligne `LineWidth` sur 4 octets avant de l'ajouter : offset 19 → **20**, stride 23 → **24** (conforme Vulkan). Exactement le correctif du backport Vulkan de Mojang repris par Polydium (`MixinVulkanBackendListVertexAlign`). Le format étant partagé entre l'écriture CPU (BufferBuilder) et le pipeline, tout le backend suit automatiquement (stride et offsets depuis `VertexFormat`).
- **Resultat du run 0.19.33** : `UI items atlas` est **correctement rempli** — `DUMPTEX` nonNoirs 28918 (11,03%), alpha255 28934, `CELLS` **58/256 cellules** remplies (rangées y=12..15 = pixels y 384..512, la ou le jeu rend les icones). L'atlas n'est donc ni vide ni partiel.
- **Diagnostic en plus** : `PIPEDUMP` ajoute `QUADS [q pos(x,y) uv(u,v)] ...` (1 ligne par quad, format stride 24, ≤ 96 indices) pour verifier les UV des 12/18 quads d'icones.

## 0.19.33 (Phase 2.2 - diagnostic : readback de l'atlas par la vue liee + dump shaders)

- **Resultat du run 0.19.32** (recherche « cr » faite, fermeture propre, 0 `FAIL`) :
  - contour : `topo 1` = `VK_PRIMITIVE_TOPOLOGY_LINE_LIST`, indices `0,1,2,3,2,1, 4,5,6,7,6,5, ...` (4 vertices + 6 indices = 3 lignes par arete), positions = cube de ~0.75, Normal = (0,0,1), LineWidth = 2.5 dans le buffer. Les lignes partent **du bloc vise** (crosshair) → c'est bien le pipeline `lines`.
  - `DUMPTEX`/`CELLS` absents : `BlazeTextures` n'insere pas dans `BY_LABEL` les textures dont le label contient « atlas » (`if (!label.contains("atlas"))`) → `BY_LABEL.get("UI items atlas")` etait `null` → `debugDumpTexture` sortait silencieusement.
- **Correctif** : la texture de l'atlas est memorisee depuis la vue liee a `Sampler0` (`BlazePass.atlasTexture`, label contenant `UI items atlas`) et utilisee par le readback du presentateur.

## 0.19.32 (Phase 2.2 - diagnostic inventaire creatif : readback du contenu de l'atlas + indices)

- **Resultat du dump 0.19.31** : les UV des sprites GUI qui lisent l'atlas sont **coherentes** — quad `gui_textured_premultiplied_alpha` (stride 24, format `[Position, UV0, Color]`) : `v[0] pos(148,33,0) uv(0,1)`, `v[1] pos(148,49,0) uv(0,0.9375)`, `v[2] pos(164,49,0) uv(0.0625,0.9375)` → u=0.0625=32/512, v=0.9375=480/512 → la zone [0..32]x[480..512] exactement la ou la 1re icone est rendue (`scissor 0,480 32x32`). Ordre U/V bon, pas d'inversion.
- **Topologie `lines`** : `BlazeState.primitiveTopology("LINES")` → `VK_PRIMITIVE_TOPOLOGY_LINE_LIST` (6 indices = 3 lignes par arete, pas 2 triangles).
- **Nouveau diagnostic** :
  - `XALVULKAN_BLAZE_DUMPATLAS` : au premier draw `gui_textured*` dont `Sampler0` est `UI items atlas`, readback complet de la texture au moment du present (`debugDumpTexture`) → lignes `DUMPTEX` (non noirs, %), `bbox`, `moyenne`, `alpha0/255`, top couleurs) et `CELLS` (grille de cellules 32x32 : position + nombre de pixels non noirs par cellule).
  - `PIPEDUMP` : ajoute `topo` et la liste complete des indices (`INDICES ...`) quand `indexCount <= 200` (verification des 72 indices du contour).

## 0.19.31 (Phase 2.2 - diagnostic inventaire creatif : dump des sprites GUI qui lisent l'atlas)

- **Resultat du dump 0.19.30** : les draws rendus dans `UI items atlas` sont coherents — PROJ ortho atlas (1/256, translation -1/+1), positions x dans [0..32] pour scissor (0,480), [32..62] pour (32,480), [64..96] pour (64,480)... (grille 16 colonnes de 32px), LIGHT/MV/GLOBALS normaux, aucun NaN. L'atlas est donc dessine correctement en apparence.
- **Nouveau diagnostic** (sous `XALVULKAN_BLAZE_DUMPPIPE` + `XALVULKAN_BLAZE_TRACE`) : les 3 premiers draws `gui_textured` dont `Sampler0` est `UI items atlas` (les 18 quads des icones) sont dumps dans `%TEMP%\xal-quads.txt` (positions + octets bruts couleur/UV) pour verifier les UV qui lisent l'atlas.

## 0.19.30 (Phase 2.2 - diagnostic inventaire creatif : dump des draws rendus dans l'atlas)

- **Resultat du run trace 0.19.29** (0 `FAIL`, fermeture propre) : le GUI lie bien l'atlas des icones — `gui_textured tex0=UI items atlas 512x512 ... n=72 target=Main / Color pass 854x480` (18 quads). La frame contient 60 passes `render pass 512x512 -> UI items atlas` (scissor 32x32 en grille de 16 colonnes, `entity_cutout` / `item_entity_translucent_cull`, drawIndexed 36..540), 1 `clear color/depth UI items atlas`, puis le GUI. Tout est emis correctement : le probleme est dans le contenu rendu dans l'atlas ou sa lecture.
- **`XALVULKAN_BLAZE_DUMPPIPE`** : les draws dont la cible est `UI items atlas` sont desormais aussi dumps dans `%TEMP%\xal-quads.txt` (6 max, cle distincte `atlas:<pipeline>`) : PROJ / MV / LIGHT / FOG / GLOBALS, positions, octets bruts (couleur/UV), EXTREMES. Le dump inclut maintenant `scissor x,y WxH` et la taille du `pass`.

## 0.19.29 (Phase 2.2 - diagnostic inventaire creatif : trace des textures du GUI)

- **Analyse du run trace** (0 `FAIL`, fermeture propre) : la recherche « cr » est bien emise. Le jeu rend chaque icone d'item dans une texture hors-ecran `512x512 -> UI items atlas` (44 passes `item_entity_translucent_cull` / `entity_cutout` avec `scissor 32x32` chacune, `drawIndexed ~492`), puis le GUI dessine 18 quads (`gui_textured`, `drawIndexed 72`) qui lisent cet atlas. `clear color/depth UI items atlas` une fois avant les passes. Le backend ne trace pas quel label de texture est lie a `Sampler0` pour `gui_textured` (seuls les labels contenant « default » etaient traces).
- **Nouveau diagnostic** (sous `XALVULKAN_BLAZE_TRACE`) : pour `gui_textured`, une ligne `gui_textured tex0=<label Sampler0> n=<indices> target=<...> pass <WxH> tex=<derniere texture>` par label de texture distinct (max 16) — permet de verifier si le draw des icones lit bien `UI items atlas`.

## 0.19.28 (Phase 2.2 - retour au shader du jeu pour le contour + trace bufferisee)

- **Contour de bloc** : retour au shader `lines` du jeu patche (celui de 0.19.24, qui fonctionnait) : suppression du shader minimal de 0.19.25, qui etait la seule difference avec 0.19.24 cote rendu. On conserve les correctifs de conformite (usage `VERTEX|INDEX` de l'arene des shadows, `LineWidth` exclu des attributs du pipeline, `lineOffset` neutralise, `LineWidth` remplace par une constante). Trace : frames avec `pipeline lie minecraft:pipeline/lines` + `bind vertex slot 0 stride-size 1104` + `drawIndexed 72 instances 1` (sain).
- **`vertexLocations`** : mappe les noms d'attributs via la location reelle de chaque `VertexInput` (robuste si un element du format est exclu).
- **`XALVULKAN_BLAZE_TRACE`** : journal bufferise (flush toutes les 128 lignes, sur `FAIL` et a l'arret) au lieu d'une ecriture fichier par ligne — le jeu restait a ~6 fps pendant un run trace.
- **Inventaire creatif (« cr »)** : 0 `FAIL` dans le run trace ; l'inventaire n'a pas ete affiche avant la fermeture (le jeu etant ralenti par le trace), a refaire sur un run trace fluide.

## 0.19.27 (Phase 2.2 - attribut LineWidth retire des pipelines)

- **Contour de bloc (ligne a l'infini persistante)** : seul element restant non conforme du pipeline `lines` : l'attribut `LineWidth` est un `R32_SFLOAT` a l'**offset 19 d'un stride de 23** (non aligne sur 4). Vulkan impose que l'offset d'un attribut soit un multiple de la taille de ses composantes (`VUID-VkVertexInputAttributeDescription-offset`) ; plus aucun shader ne lit `LineWidth` (le pipeline `lines` utilise notre shader minimal depuis 0.19.25), donc `BlazeState.vertexInputs` **exclut l'element `VertexFormatElement.LINE_WIDTH`** des attributs du pipeline (Position/Color/Normal restent aux locations 0/1/2, offsets 0/12/16).
- **Inventaire creatif (« cr »)** : pas de `FAIL` dans le journal apres la recherche (aucune exception backend) ; a poursuivre avec un run trace.

## 0.19.26 (Phase 2.2 - usage vulkan de l'arene des shadows : vertex + index)

- **Cotour de bloc « ligne a l'infini » (cause reelle)** : le shader minimal (0.19.25) ne change rien, et le buffer est sain au dump -> le probleme est dans ce que le **GPU** lit. L'arene des copies par frame (`uniformSnapshot`, qui sert aussi aux shadows de vertex/index) etait creee avec `BUFFER_UNIFORM | BUFFER_MAP_WRITE` seulement : son `VkBuffer` n'avait **ni `VK_BUFFER_USAGE_VERTEX_BUFFER_BIT` ni `VK_BUFFER_USAGE_INDEX_BUFFER_BIT`** alors qu'on la lie via `vkCmdBindVertexBuffers(..., arena, offset)` / `vkCmdBindIndexBuffer(...)` : **usage non declare = comportement indefini** (le driver tolere par intermittence -> lignes/stares erratiques selon la position). L'arene est desormais creee avec `BUFFER_UNIFORM | BUFFER_MAP_WRITE | BUFFER_VERTEX | BUFFER_INDEX` (+ `TRANSFER_DST`).
- **Inventaire creatif (« cr »)** : le journal ne contient **aucun `FAIL`** apres la recherche -> aucune exception backend ; les icones 3D du creatif passant par le shadow (arene), ce correctif peut aussi les retablir ; sinon run trace (`XALVULKAN_BLAZE_DUMPPIPE=item_entity`) a prevoir.

## 0.19.25 (Phase 2.2 - contour de bloc : shader `lines` minimal)

- **Le pipeline `lines` est bien la source de la ligne a l'infini** : avec `XALVULKAN_BLAZE_NOLINES` (draws `lines` sautes) la ligne disparait. Le buffer etant verifie sain (0.19.24), le shader `rendertype_lines.vsh` du jeu est remplace pour ce pipeline par un **shader minimal** (`gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0)`, couleur du sommet * `ColorModulator`, sans epaississement par offset perpendiculaire, sans `gl_VertexIndex % 2`, sans `ScreenSize`). Le contour doit devenir un cube filaire 1 px. Si c'est le cas, le fautif etait dans le shader du jeu / les patchs appliques dessus ; sinon l'etat du pipeline (`cull`/blend/depth) reste a examiner.
- Rappel `XALVULKAN_BLAZE_NOLINES` : saute les draws `lines` / `lines_translucent`.

## 0.19.24 (Phase 2.2 - diagnostic contour de bloc : extremes du buffer + flag NOLINES)

- **Contour de bloc** : le dump verifie desormais tous les sommets references par les indices : `idxMax=47`, `vertices=48`, `horsGamme=[]`, extremes `x[2.75..3.75] y[-3.62..-2.62] z[-0.13..0.87]` (cube 1 bloc en repere camera) -> le buffer, les indices et les positions sont **entierement sains**. Nouveau flag `XALVULKAN_BLAZE_NOLINES` : les draws des pipelines `lines` / `lines_translucent` sont sautes, pour determiner si la ligne a l'infini vient bien d'eux ou d'un autre draw.

## 0.19.23 (Phase 2.2 - contour de bloc : epaississement neutralise)

- **Contour de bloc (ligne a l'infini, toujours present malgre 0.19.21/0.19.22)** : le pipeline `lines` utilise le mode `LINES` (`VertexFormat$b.a` = LINES -> `LINE_LIST`, correct) et `rendertype_lines.vsh` epaissit chaque trait en decalant ses deux sommets : `lineOffset = vec2(-dir.y, dir.x) * LineWidth / ScreenSize` puis `gl_Position = (ndc1 +/- vec3(lineOffset, 0)) * w`. Les donnees du draw sont saines (dump : `Position/Color/Normal/LineWidth`, `stride=23`, `Normal=(0,0,127)`, `Globals.ScreenSize=(854,480)`, cube 1 bloc, `ModelViewMat` = rotation caméra, `72` indices) et la simulation du shader ne montre pas de NaN sur le cas dumpé : l'epaississement est donc **neutralise** (`lineOffset = vec2(0.0)` dans le patch GLSL). Les paires (start+offset, start-offset) deviennent degenerees et il reste la ligne `(2,1)` = l'arete : contour filaire 1 px. Si le contour redevient correct, le fautif est le calcul d'offset (LineWidth/ScreenSize/`gl_VertexIndex % 2`).
- **Inventaire creatif** : disparitions liees a un item **crimson** (taper "cr" dans la recherche fait disparaitre des icones) : piste d'une exception pendant le rendu d'un item precis (a tracer au prochain run : `XALVULKAN_BLAZE_TRACE=1` + recherche "cr").

## 0.19.22 (Phase 2.2 - largeur de ligne du contour de bloc)

- **Contour de bloc** : les donnees du draw `lines` ont ete verifiees saines par dump (`elements=[Position, Color, Normal, LineWidth]`, `stride=23`, `Normal=(0,0,127)`, `LineWidth=2.5`, `Globals.ScreenSize=(854,480)`, positions cube 1 bloc en repere camera, `ModelViewMat` = rotation camera, 72 indices = 12 quads). Seul point restant suspect : l'attribut `LineWidth` est un `float` a l'**offset 19 d'un stride de 23** (non aligne sur 4) ; un attribut flottant non aligne peut etre mal lu par le driver, et `rendertype_lines.vsh` s'en sert dans `lineOffset = vec2(-dir.y, dir.x) * LineWidth / ScreenSize` (une valeur aberrante etire le quad a l'infini). Le patch GLSL supprime desormais l'attribut `in float LineWidth;` et remplace le token `LineWidth` par la constante `2.0` (largeur du jeu = 2,5 px).
- **Dump enrichi** (`XALVULKAN_BLAZE_DUMPPIPE`) : ajoute `Globals` (dont `ScreenSize`), les elements du `VertexFormat` et les octets bruts des attributs (couleur, normale, largeur) de chaque sommet.

## 0.19.21 (Phase 2.2 - attributs 3 composantes (Normal) : contour de bloc et luminosite des items)

- **Contour de bloc « ligne a l'infini »** : le shader `rendertype_lines.vsh` dessine les lignes comme des quads imposteurs : `linePosEnd = ... * vec4(Position + Normal, 1.0)` puis `normalize((ndc2.xy - ndc1.xy) * ScreenSize)`. `BlazeState.elementFormat` mappait **`BYTE` count 3 en `VK_FORMAT_R8_SNORM` (1 composante)** : `in vec3 Normal` recevait `(nx, 0, 0)`. Pour l'outline (`Normal = (0, 0, 127)`) le vecteur devenait nul -> `normalize(0)` = NaN -> `gl_Position` NaN -> **segment a l'infini**. Le mapping gere maintenant toutes les tailles 1/2/3/4 : `BYTE` 3 -> `VK_FORMAT_R8G8B8_SNORM` (idem UBYTE, USHORT, SHORT, UINT, INT).
- **Items / entites trop sombres** : meme bug. `entity.vsh` calcule `vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color)` ; avec un `Normal` reduit a sa composante X, `dot(light, normal)` ~ 0 et `lightAccum = 0.4` : tout le rendu 3D etait a 40 % de luminosite (tres visible sur les icones d'items du GUI). Le `Normal` complet retablit l'eclairage directionnel.
- **Diagnostic** : `XALVULKAN_BLAZE_DUMPPIPE=lines,item_entity` ecrit dans `%TEMP%/xal-quads.txt` les vertices (positions), `Lighting`, `Projection`, `ModelViewMat`, `Fog`, la liste des samplers/uniformes et le format de sommets du draw (c'est ce dump qui a montre `stride=23`, `elements=[Position, Color, Normal, LineWidth]` et des positions saines, ecartant le buffer).

## 0.19.20 (Phase 2.2 - remap de profondeur actif par defaut : icones 3D du GUI)

- **Icones 3D de l'inventaire coupees (blocs partiels)** : le jeu genere ses projections avec la convention OpenGL (`z_ndc` dans [-1, 1]) alors que Vulkan clippe a [0, 1]. Verifie sur la matrice ortho du GUI (`ProjMat` : `m10=-0.0002`, `m14=-1.2`, quad GUI a `z_ndc=+1`) : pour les icones 3D dessinees en ortho, une partie du modele passe sous `z_ndc=0` et est **clippee** -> blocs « partiels ». Le remap `gl_Position.z = z * 0.5 + w * 0.5` existait (`BlazeFeatures.zRemap`, defaut true) mais exigeait en plus la variable d'environnement `XALVULKAN_BLAZE_ZREMAP` -> jamais actif. Il est desormais applique **par defaut** ; `XALVULKAN_BLAZE_NOZREMAP` ou `-Dxalvulkan.blaze.zremap=false` pour revenir en arriere.
- **Trace** : les passes loggent leur cible (`render pass WxH -> <label>`), pour identifier les passes qui remplissent les atlas (`items`, `gui`, ...).
- **Contour de bloc (pipeline `lines`)** : verifie sain dans les traces (buffer 48 vertices, `drawIndexed 72`, couleur noire alpha 0x66, topologie `LINE_LIST`) ; a re-tester avec le remap de profondeur actif.

## 0.19.19 (Phase 2.2 - lightmap retablie sur les entites)

- **Entites trop lumineuses la nuit** : le contournement de 0.19.11 remplacait `texelFetch(Sampler2, UV2 / 16, 0)` par `vec4(1.0)` dans les vertex shaders (pleine lumiere constante) parce que `UV2` arrivait a (0,0) a l'epoque. `UV2` etant corrige depuis 0.19.14 (`R16G16_SINT`) et la lightmap bien liee a `Sampler2` (`Light Texture`, RGBA8 16x16), le contournement est **desactive par defaut** : les entites et les items utilisent la vraie lightmap. `XALVULKAN_BLAZE_NOLIGHTMAP` restaure l'ancien forcage a `vec4(1.0)`.
- **Inventaire** : la trace d'un inventaire ouvert montre qu'aucun `item_entity_translucent_cull` n'est lie et que `gui_textured` ne fait que 2 quads (cases via `gui`, textes via `gui_text`) : le jeu n'emet aucun draw d'icone dans cette session ; a reverifier avec le fix lightmap et un inventaire contenant des items.

## 0.19.18 (Phase 2.2 - ombre des buffers reecrits dans la frame : mobs, inventaire, items au sol)

- **Cause racine des mobs invisibles ~90 % du temps, de l'inventaire casse et des items au sol deformes** : le jeu dessine les entites et les icones d'items via `VertexFormat.uploadImmediateVertexBuffer`, qui reutilise **un seul buffer par VertexFormat** et le reecrit avec `CommandEncoder.writeToBuffer(slice, data)` **pour chaque entite/item de la frame**. Depuis le lotissement (0.19.14), toute la frame est enregistree avant d'etre soumise : tous les draws lisaient donc les vertices du **dernier** upload (seule la derniere entite / le dernier item etait correct, les autres etaient degeneres ou hors champ). Avant le lotissement, chaque passe etait executee (waitIdle) avant la reecriture suivante, d'ou le masquage du probleme.
- **Correctif** : `VkBlazeEncoder.writeToBuffer` copie l'etat du buffer dans l'**arene de la frame** (meme tampon que les uniforms, 16 Mo, aligne 256 ; buffers <= 8 Mo) et memorise (buffer -> arene, offset) dans `vertexShadow`. `BlazePass.setVertexBuffer` et `setIndexBuffer` bindex l'ombre (`vkCmdBindVertexBuffers` avec offset / `vkCmdBindIndexBuffer` avec offset) au lieu du buffer partage. Les draws deja enregistres gardent leurs vertices ; les buffers plus gros (pools de chunks) et les ecritures `mapBuffer` restent inchanges. Meme principe que les allocateurs "par frame" des backends Vulkan (VulkanMod) pour les buffers streaming.
- **Perf constatee** : 160-180 FPS en jeu (contre 60-90 avant 0.19.14) grace au lotissement des passes.

## 0.19.17 (Phase 2.2 - locations inter-etapes coherentes, profondeur du GUI)

- **Mobs invisibles / couleurs fausses (`PER_FACE_LIGHTING`)** : les locations des sorties du vertex sont desormais calculees sur le **vertex patche et defines** (`BlazeShaders.patchedOutputLocations`) et le fragment retrouve chaque `in` **par son nom**. Avant, `outputLocations` scanait le source brut : pour `entity_translucent` / `entity_cutout_no_cull` (define `PER_FACE_LIGHTING`), le fragment assignait `vertexPerFaceColorBack` a la location 0 (collision avec `sphericalVertexDistance`), puis tout etait decale -> `vertexColor`/`texCoord0` lisaient les mauvaises sorties -> entites invisibles ou delavees. Les `in` sans correspondance recoivent une location hors collision (64+).
- **Atlas remplis d'une couleur unie (regression intermediaire corrigee)** : une premiere tentative assignait les locations du fragment par ordre de declaration ; `animate_sprite_blit.fsh` ne declare pas `fAnimationProgress` (sortie du vertex en location 0) -> `texCoord0` tombait en location 0 et les blits d'atlas echantillonnaient avec un float de progression. Verifie par scan des shaders dumpes : **0 mismatch** sur 31 paires.
- **Inventaire : icones masquees par le depth du GUI** : en Vulkan, `depthTestEnable=false` + `depthWriteEnable=true` **ecrit** la profondeur (en GL, sans `GL_DEPTH_TEST`, `glDepthMask` n'a aucun effet). Les pipelines GUI declarent `writeDepth=true` par defaut (`gui_textured`...) : leurs quads 2D ecrivaient le depth (z ~ 0) et masquaient les icones 3D des items. `depthWriteEnable` exige maintenant `depthTestEnable`.
- **Diagnostic** : dumps de shaders (`XALVULKAN_BLAZE_DUMPSHADERS=1`) + scan automatique des couples vertex/fragment, traces `etats <pipeline>` (`XALVULKAN_BLAZE_DUMPSTATE=1`), `pipeline <label> defines : ...`, `bindTexture Sampler1/2`, `sampler DUMMY`.

## 0.19.16 (Phase 2.2 - defines des pipelines injectes : transparence cutout et icones d'inventaire)

- **Cause racine des blocs/items a transparence buggues (Short Grass, feuilles, fleurs...) et de l'inventaire vide** : les `#define` du `RenderPipeline` (`RenderPipeline.getShaderDefines().asSourceDirectives()` : `ALPHA_CUTOUT`, `EMISSIVE`, `NO_OVERLAY`, `APPLY_TEXTURE_MATRIX`, `PER_FACE_LIGHTING`, `NO_CARDINAL_LIGHTING`...) n'etaient **jamais injectes** dans nos shaders (le jeu le fait dans `GlslCompiler` pour OpenGL, nous lisions le source brut).
  - Sans `#define ALPHA_CUTOUT`, le `#ifdef ALPHA_CUTOUT { if (color.a < ALPHA_CUTOUT) discard; }` de `terrain.fsh` / `entity.fsh` etait compile hors : les pixels transparents de l'herbe courte, des feuilles, des fleurs et des items cutout etaient dessines (cubes/carres opaques au lieu d'une decoupe).
  - Sans `#define EMISSIVE`, `entity.vsh` gardait `lightMapColor = texelFetch(Sampler2, UV2 / 16, 0)`. Les icones d'items rendues dans le GUI n'ont pas de lightmap liee (Sampler2 = texture dummy 1x1 noire) -> `color *= lightMapColor` = `(0,0,0,0)` -> **icones d'inventaire invisibles / transparentes**.
- `BlazeShaders.compile` prend desormais les directives (`injectDefines`, inserees juste apres la ligne `#version`) et `BlazePipelines` passe `source.getShaderDefines().asSourceDirectives()` au vertex et au fragment ; trace `pipeline <label> defines : ...`.

## 0.19.15 (Phase 2.2 - regeneration : uniformes ecrases par le lotissement)

- **Textures melangees, icones d'inventaire invisibles, parties d'entites manquantes, surfaces visibles selon l'angle** : regression introduite par le lotissement de 0.19.14. Le buffer de copie des uniformes (`snapshotUniform`, 16 Mo par frame) **repartait a l'offset 0 quand il etait plein** et **ecrasait les uniformes des draws deja enregistres** dans le meme command buffer (une frame entiere etant desormais enregistree avant d'etre soumise, le volume depassait 16 Mo dans le monde). Desormais, au debordement, un **nouveau buffer de snapshot** est alloue et l'ancien reste intact jusqu'a la soumission (puis libere par le cimetiere). Plus aucune donnee d'uniform n'est ecrasee.
- **Allocation par frame** : la premiere version du correctif liberait le buffer de snapshot a chaque debut de frame -> une allocation `vkAllocateMemory` de 16 Mo par frame (menu a ~1 image/s, render thread bloque dans `vkAllocateMemory`). Le buffer est reutilise d'une frame a l'autre (curseur remis a 0 au debut de frame ; le present attend le fence, donc le GPU est inactif) et n'est remplace qu'en cas de debordement.
- **Compteur** `snapshots` ajoute au log FPS (`N FPS (present #, ms/frame, passes, draws, sets, snapshots)`).
- **Verifie** : entree directe dans le monde par `--args=--quickPlaySingleplayer "New World"`, monde charge, aucun `FAIL`.

## 0.19.14 (Phase 2.2 - eclairage du monde, perf et crosshair)

- **Mobs noirs / eclairage du monde** : `UV1` et `UV2` sont de type `SHORT` dans `VertexFormatElement` et les shaders les lisent en `ivec2` (`in ivec2 UV2`). `BlazeState.elementFormat` les mappait en `R16G16_SNORM` (flottants normalises) -> l'attribut arrivait a (0,0) et `texelFetch(Sampler2, UV2 / 16, 0)` lisait le coin sombre de la lightmap -> `color *= lightMapColor` = **noir** pour toutes les entites. Mapping corrige en `R16G16_SINT` (et `R16G16B16A16_SINT` / `R16_SINT`). Verifie en jeu : la main du joueur passe du noir au gris eclaire.
- **Performances** : la fin de chaque render pass appelait `submitAndWait()` (`vkQueueSubmit` + **`vkQueueWaitIdle`**) ; le monde enchaine des centaines de passes par frame. `BlazePass.close()` passe désormais par `passDone()` (soumission par lots, 64 passes par soumission par defaut, `XALVULKAN_BLAZE_PASSBATCH` pour regler) : une frame typique tient dans un seul command buffer soumis au moment de la presentation.
- **Pool de descripteurs** : avec le lotissement, une frame entiere allouait plus de 4096 sets (`VK_ERROR_OUT_OF_POOL_MEMORY`). Pool porte a 65536 sets (262144 samplers, 393216 UBO, 16384 texel buffers) et reprise robuste : si le pool est epuise hors render pass, soumission forcee puis nouvelle allocation.
- **Crosshair et transparence GUI** : le patch GLSL qui remplacait `if (color.a == 0.0) discard;` par `if (false)` dans **tous** les fragment shaders (contournement 0.19.7 pour le menu) est desactive par defaut. Avec `BlendFunction.INVERT` (pipeline `crosshair`), les pixels transparents du sprite n'etaient plus elimines -> le crosshair s'affichait en **carre inverse** au lieu d'une croix. `XALVULKAN_BLAZE_NODISCARD` restaure l'ancien contournement.
- **Instrumentation** : traces des liaisons `Sampler1`/`Sampler2` (`bindTexture`), des samplers restes en dummy (aucune vue liee), et log periodique `N FPS (present #, ms/frame, passes, draws, sets)` tous les 200 presents.
- **Verifie en jeu** : monde charge, main du joueur eclairee (fix lightmap), aucun `FAIL` ; UBO `Chunk Sections` / `Dynamic Transforms` bornes (fin de la croissance 64 -> 524288).

## 0.19.13 (Phase 2.2 - entree dans le monde : TEXEL_BUFFER, nuages et shaders d'entites)

- **`UNIFORM_TEXEL_BUFFER` supporte** : les uniforms de type `UniformType.TEXEL_BUFFER` (ex. `minecraft:pipeline/clouds` / `CloudFaces`, declare `uniform isamplerBuffer` dans `rendertype_clouds.vsh` avec `texelFetch`) ne levent plus d'exception. Descripteur `VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER` + `VkBufferView` `R32_SINT` sur tout le buffer fourni par le jeu (vue en cache par buffer, detruite avec lui via `Blaze.forgetBuffer`), pool de descripteurs etendu, `BlazePass.setUniform` ne copie plus ces buffers dans le snapshot d'uniformes.
- **`sampler` n'est plus un identifiant valide en GLSL 450** : `terrain.fsh` (utilise par `solid_terrain` et variantes) declare `vec4 sampleNearest(sampler2D sampler, ...)`. Le mot-cle `sampler` (type opaque GLSL 4.2+) cassait la compilation SPIR-V (`unexpected SAMPLER`). Le patch GLSL renomme l'identifiant `sampler` en `xalSampler` (les types `sampler2D`, `isamplerBuffer`, `Sampler0`... ne sont pas touches).
- **`flipFrame` : seul `glfwSwapBuffers` est court-circuite** (redirection de l'appel au lieu d'annuler tout le corps de `RenderSystem.flipFrame`). Le reste s'execute desormais : `RenderBuffers.endFrame()`, `DynamicUniforms.nextFrame()`, compteurs FPS et `glfwPollEvents()`. Sans cela, les anneaux d'uniformes du jeu (`Dynamic Transforms UBO`, `Chunk Sections UBO`) grandissaient sans fin (64 -> 524288) car leur compteur de frame n'etait jamais remis a zero.
- **Samplers manquants ajoutes automatiquement** : les samplers declares dans les shaders mais absents de la `RenderPipeline` (ex. `Sampler1` / `Sampler2` de `entity.vsh` utilises par `minecraft:pipeline/eyes`) recoivent un binding dedie (`COMBINED_IMAGE_SAMPLER`, ou `UNIFORM_TEXEL_BUFFER` pour les `*samplerBuffer`). Tous les bindings de set 0 sont declares `VERTEX | FRAGMENT`. Les capacites des tableaux `VkDescriptorImageInfo` / `VkDescriptorBufferInfo` sont calculees sur les types de descripteurs reels (corrige un `IndexOutOfBoundsException` dans `updateDescriptors`).
- **Instrumentation** : traces `initRenderer` (passage et remplacement du device), `restoreGl` et `fail` (y compris quand le backend etait deja en echec) pour identifier toute bascule OpenGL imprevue.

## 0.19.12 (Phase 2.1 - redimensionnement de fenetre enfin stable)

- **Cause racine du `VK_ERROR_DEVICE_LOST` (au redimensionnement ET pendant le chargement)** : `VkBlazeDevice` creait son `VkBlazeEncoder` dans un champ d'instance mais **n'appelait jamais `Blaze.encoder(encoder)`** ; le champ statique restait `null`, donc `Blaze.destroyLater()`, `Blaze.forget()`, `Blaze.resetLayout()` et `Blaze.ring()` etaient des **no-op silencieux**. Consequences : aucune image ni buffer Vulkan n'etait jamais detruit (fuite VRAM massive a chaque texture rechargee / a chaque resize -> epuisement -> device lost), et les caches de framebuffers/vues d'attachement n'etaient jamais purges. `VkBlazeDevice` publie desormais l'encodeur dans `Blaze.encoder(...)`.
- **Barriere de layout invalide sur le depth** (`VkBlazeEncoder.clearDepthTextureLocked`) : `vkCmdClearDepthStencilImage` etait appele en `VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL`, layout **interdit pour les formats depth/stencil** -> erreur GPU differee -> device lost. Le clear passe par `VK_IMAGE_LAYOUT_GENERAL`, puis revient en `DEPTH_STENCIL_READ_ONLY_OPTIMAL` si la texture est aussi echantillonnee.
- **Suivi de layout corrompu par recyclage de handle** : le driver reattribue les handles `VkImage` detruits ; apres un resize, le nouveau color/depth heritait du layout memori de l'ancienne image (ex. `SHADER_READ_ONLY` sur un depth) -> barriere invalide. `resetLayout()` est appele a chaque creation d'image et `transition()` force `oldLayout = UNDEFINED` si l'aspect memorise differe de l'aspect demande (color <-> depth).
- **`BlazePresenter` durci** : `VK_ERROR_OUT_OF_DATE_KHR` a l'acquire comme au present et `VK_SUBOPTIMAL_KHR` declenchent une reconstruction propre (attente GPU, destruction de nos caches lies a la swapchain, rebuild a la taille **courante** de GLFW, jamais en 0x0) ; plus de reconstruction avec la taille perimee ni d'exception sur `vkQueuePresentKHR`.
- **Hook `beforeSwapchainClose`** : quand `XalVulkan.recreateForSize()` detruit la swapchain (chemin externe), le backend Blaze3D soumet la frame ouverte, attend le GPU et libere ses framebuffers/vues/semaphores lies a la swapchain avant la destruction. `rebuildSwapchain` ignore les tailles nulles.
- **`cleanup()` reentrant** : une action de destruction differee pouvait rappeler `cleanup()` pendant l'iteration du graveyard (`ConcurrentModificationException`). Le nettoyage est desormais garde contre la reentrance et itere sur des copies ; `destroyOrDefer` attend la file avant de detruire hors frame.
- **Diagnostic** : anneau des 300 dernieres commandes structurelles du backend (transitions, passes avec framebuffer/vues/images, creations/fermetures de textures, soumissions) ecrit dans `%TEMP%/xal-blaze-ring.txt` et journalise au premier `FAIL` ; compteur d'images vivantes / octets estimes ; test automatique de resize `XALVULKAN_BLAZE_RESIZETEST` (5 tailles, toutes les 60 images).
- **Verifie en direct** : 13 redimensionnements consecutifs (1024x600, 1400x800, 870x519, 640x400, 1200x700, 500x300, 960x540, 1600x900, 1100x650, 800x450, 1280x720, 640x360, 1024x600) sans `FAIL`, menu principal complet et correctement rendu a chaque taille.

## 0.19.11 (Phase 2.1 - menu principal entierement rendu : logo, boutons, icones et textes)

- **Cause racine des textures melangees** (logo remplace par "JAVA EDITION", boutons vides) : **un seul descriptor set par pipeline**, reecrit par `vkUpdateDescriptorSets` a chaque changement de binding -> toutes les commandes deja enregistrees dans la pass voyaient le **dernier** bind de texture (le quad du logo echantillonnait la texture du draw suivant). `BlazePass` alloue desormais un **descriptor set neuf** a chaque etat de bindings (`VkBlazeEncoder.freshDescriptorSet`) ; le pool passe a 8192 sets / 16384 samplers / 40960 UBO.
- **Attributs USHORT -> UINT** (`BlazeState.elementFormat`) : l'element `UV2` (lightmap) est declare `in ivec2` dans les shaders ; `VK_FORMAT_R16G16_UNORM` ne correspondait pas -> `VK_FORMAT_R16G16_UINT`.
- **Texte (`gui_text`) invisible** : le vertex shader `rendertype_text` fait `vertexColor = Color * texelFetch(Sampler2, UV2 / 16, 0)` (lightmap) et ce `texelFetch` dans le vertex shader faisait abandonner le draw (aucun fragment, meme avec un fragment de debug). Contournement par defaut : le patch GLSL remplace `texelFetch(Sampler2, UV2/16, 0)` par `vec4(1.0)` (pleine lumiere) ; `XALVULKAN_BLAZE_KEEPLIGHTMAP` restaure le shader d'origine. A investiguer proprement (le lightmap est plein blanc d'apres le dump, le probleme est le fetch lui-meme).
- **Atlas remplis** : grace aux descriptors sets neufs, les blits `animate_sprite_*` remplissent enfin les atlas (gui 31 %, blocks 62 %) — les 9-slice et icones des boutons s'affichent.
- **Outils** : `XALVULKAN_BLAZE_QUADTRACE` (quads + matrices + sequence + present dans `%TEMP%/xal-quads.txt`), dumps textures (lightmap, title/minecraft.png, edition.png...), flags de debug `DEBUGVERTGUITEXT*`, `DEBUGTEXGUI`.
- **Verifie en direct** : menu principal complet (logo, JAVA EDITION, textes des boutons, icones, pied de page) ; 0 FAIL.

## 0.19.10 (Phase 2.1 - rendu du menu stabilise : synchro GpuFence)

- **Cause racine du rendu chaotique d'un lancement a l'autre** (logo remplace par un "JAVA EDITION" geant, puis menu presque vide) : `BlazeFence.awaitCompletion` repondait `true` apres `vkDeviceWaitIdle` **sans soumettre les commandes encore enregistrees dans le command buffer ouvert**. Le jeu (ring `DynamicUniforms`, pools de buffers) en concluait que le GPU avait fini et reecrivait les buffers que nos draws non soumis referencaient -> vertices/index/UV d'un autre draw ("JAVA EDITION" a la place du logo) ou buffers zeroes.
  - `BlazeFence.awaitCompletion` appelle desormais `VkBlazeEncoder.submitIfIdle()` : si aucune render pass n'est ouverte, le travail enregistre est soumis et attendu avant de repondre.
- **Outils de diagnostic** : trace `XALVULKAN_BLAZE_QUADTRACE` (quads `gui_textured` : positions, UV, couleur, matrices Projection/ModelView dans `%TEMP%/xal-quads.txt`) ; dumps textures en `%TEMP%/xal-quads.txt` (utiliser `XALVULKAN_BLAZE_NODESTROY=1` pour dumper des textures deja fermees).
- **Verifie** : le menu principal s'affiche de facon stable (logo MINECRAFT, boutons et textes) ; projecteur GUI verifie : `ProjMat` ortho(0..427, 240..0) + `ModelViewMat` z=-11000 -> `z_ndc = 1.0` (convention Vulkan), UV des sprites conformes (ex. logo : uv 0..0.6875 sur `title/minecraft.png` 1024x256).

## 0.19.9 (Phase 2.1 - textes et textures GUI operationnels)

- **Cause racine des textes/boutons sans texture : mipmapping du sampler** : en GL (Blaze3D), `FilterMode.NEAREST`/`LINEAR` = `GL_NEAREST`/`GL_LINEAR` = **mip 0 uniquement**. En Vulkan, `minFilter=NEAREST` + `mipmapMode=LINEAR` + `maxLod=VK_LOD_CLAMP_NONE` **utilise quand meme les mips** : les textures de police (`minecraft:default/0`, seuls les mips 0 sont ecrits par le jeu) et les sprites sans mips echantillonnaient des mips vides -> alpha 0 -> invisibles (blend `SRC_ALPHA`). `BlazeSampler` utilise desormais `maxLod = 0` par defaut (le jeu precise `maxLod` quand il veut les mips).
- **Snapshot des uniforms** : les slices du ring `DynamicUniforms` du jeu peuvent etre reecrits avant l'execution du draw (le jeu recycle des que `GpuFence.awaitCompletion` repond) ; `BlazePass.setUniform` copie desormais les octets dans un buffer interne par frame (`VkBlazeEncoder.snapshotUniform`, 16 Mo, aligne 256) -> plus de matrices ecrasees.
- **Architecture officielle du backend** : viewport positif standard, `frontFace = CLOCKWISE`, `presentFlipV = true` (flip Y au blit final), conforme au backend Vulkan officiel de Minecraft.
- **Outils de diagnostic** : dump texture sensible (comptage exact, bbox, top couleurs, alpha0/alpha255), index `BY_LABEL` des textures, traces ciblees (descripteurs, binds, uploads).
- **Verifie en direct** : le menu principal s'affiche avec le logo, les boutons et **le texte des boutons** (4832 px clairs dans la zone boutons contre 0 avant) ; 0 TDR.

## 0.19.8 (intermediaire - orientation + fences)
- `presentFlipV` par defaut `false` (le rendu etait deja a l'endroit avec le viewport negatif de l'epoque) ; `BlazeFence.awaitCompletion` force `vkDeviceWaitIdle` et retourne `true` (les ring buffers `DynamicUniforms` n'etaient jamais recycles -> 310k+ slices) ; retrait des tableaux `const` GLSL.
- Note : l'architecture a ete basculee vers la convention officielle en 0.19.9 (viewport positif + flip final).

## 0.19.7 (Phase 2.1 - rendu du menu Blaze3D Vulkan operationnel)

- **Cause racine de l'ecran noir : ordre des octets** : `ByteBuffer.duplicate()` (java.nio) remet l'ordre a BIG_ENDIAN (l'ordre n'est pas copie). Les buffers mappes (`BlazeBuffer.view`) exposes aux `MappedView` du jeu via `mapBuffer` ecrivaient donc les floats en gros-boutiste (`Std140Builder.putFloat`) : `DynamicTransforms`/`ModelViewMat` lues a l'envers par le GPU -> positions degeneres -> aucun triangle visible. `view.order(ByteOrder.nativeOrder())` sur `BlazeBuffer` **et sur le duplicate de `mapBuffer`** (plus `dumpUbo`).
- **zRemap desactive par defaut** : les matrices Blaze3D 1.21.11 sortent deja en convention Vulkan (`z_ndc = 1.0` pour le GUI) ; `z*0.5 + w*0.5` poussait z a 1.5 -> clippe par le far plane. Desormais opt-in (`XALVULKAN_BLAZE_ZREMAP`).
- **Discard neutralise par defaut** (`gui.fsh` : `if (color.a == 0.0) discard;` -> `if (false)`) : `vertexColor.a` est lu a 0 pour les quads GUI, le discard effacait tout l'ecran ; contournement (`XALVULKAN_BLAZE_KEEPDISCARD` pour revenir au comportement d'origine). A raffiner.
- **frontFace revient a COUNTER_CLOCKWISE** : avec le viewport a hauteur negative, `CLOCKWISE` faisait eliminer tous les quads par le cull BACK.
- **Imports GLSL resolves** (`#moj_import <minecraft:...>` -> `assets/<ns>/shaders/include/<fichier>`, ligne `#version` retiree) et **blocs uniform detectes dans les shaders** (`Globals`, `Projection`, `DynamicTransforms`...) ajoutes au layout de descripteurs (fini l'echec `binding` du shader `minecraft:blur/0`).
- **Verifie en direct** : le menu principal s'affiche (panorama, logo, boutons) via Vulkan ; 0 TDR, 0 `VK_ERROR_DEVICE_LOST`.

## 0.19.6 (intermediaire - imports + blocs uniform + frontFace)
## 0.19.5 (Phase 2.1 - correctifs TDR / device perdu)

- **Serialisation de l'encodeur** : `VkBlazeEncoder` protege enregistrement, soumission et presentation par un `ReentrantLock` (le reload des ressources tourne sur des threads workers pendant que le render thread presente l'ecran de chargement) ; un upload demande pendant une render pass est differe a la fin de la pass.
- **Semaphores de presentation par image** : `BlazePresenter` utilise un semaphore `renderFinished` par image de swapchain (fin de la reutilisation prematuree du meme semaphore).
- **Destruction sure des ressources** : `VkImage`/`VkImageView`/`VkBuffer` ne sont plus detruits tant qu'un command buffer peut les referencer (`Blaze.destroyLater` -> `VkBlazeEncoder.destroyOrDefer`) ; les vues restantes sont detruites avant leur image ; plus de `vkDeviceWaitIdle` par fermeture de texture.
- **Soumission frequente** : chaque upload et chaque render pass sont soumis des que possible (`XALVULKAN_BLAZE_BATCH` par defaut = 1) pour eviter les command buffers mixtes passes+copies qui provoquaient un timeout pilote AMD (TDR, `VK_ERROR_DEVICE_LOST` sur `vkQueueSubmit`).
- **Traces opt-in** : `xalvulkan-blaze.log` n'est plus ecrit que si `XALVULKAN_BLAZE_TRACE` est defini (les echecs `FAIL` restent journalises) ; drapeaux de diagnostic : `XALVULKAN_BLAZE_BATCH`, `NODRAW`, `NOPASS`, `NOLOAD`, `NODESTROY`, `KEEPIMG`, `KEEPVIEW`, `SUBMIT_EACH`.
- **Interface vertex -> fragment par nom** : les locations des sorties vertex sont reutilisees pour les entrees fragment (corrige le decalage `fAnimationProgress` / `texCoord0`).
- Connu : la compilation GLSL du shader post-traitement `minecraft:blur/0` echoue (bloc uniform sans `binding`) -> repli OpenGL propre, sans crash.

## 0.19.4 (Phase 2.1 - traces denses + derniere etape)

- Traces denses : chaque texture (label, taille, format, mips, usage) jusqu'a 60 puis 1 sur 50, chaque vue, chaque buffer, chaque upload (taille, mip, cible, bpp).
- Crochet d'arret : imprime `[XalVulkan] Blaze3D derniere etape avant arret : ...` sur la sortie standard pour connaitre la derniere operation en cas de sortie brutale sans `hs_err`.
## 0.19.3 (Phase 2.1 - suppression des mipmaps auto + traces upload)

- **Mipmaps automatiques supprimes** : vanilla n'appelle jamais `glGenerateMipmap` (verifie dans `GlCommandEncoder`) et upload chaque niveau elle-meme (`TextureAtlas` boucle sur `uploadFirstFrame(texture, mip)`). La generation par `vkCmdBlitImage` au premier sprite etait inutile et provoquait un crash natif pendant le chargement des ressources.
- **Traces fines** dans `upload()` (etapes 1/6 a 6/6, 3 premiers uploads), creation de texture (3 premieres + format/mips/usage) et compilation de pipeline (etapes SPIR-V / VkPipeline).
## 0.19.2 (Phase 2.1 - correctif upload des sprites)

- **Offsets de `NativeImage.Format` en bits** : `writeToTexture(NativeImage)` lisait les canaux avec des offsets pris pour des octets (`IndexOutOfBoundsException` au premier sprite, declenchant un repli OpenGL puis un crash de mix de ressources). L'extraction se fait desormais via `NativeImage.getPixel(x, y)` (sans copie de l'image entiere) ; `convertPixels` (variante ByteBuffer) applique `>> 3`.
- **Repli OpenGL plus propre** : apres `Blaze.fail()`, l'etat GPU statique de `RenderSystem` (UBO + `DynamicUniforms` + `SamplerCache`) est re-heberge sur le device GL restaure, evitant le crash `ClassCastException` de `GlCommandEncoder`.
- Nouveau test `BlazePixelsTest` (2 tests).
## 0.19.1 (Phase 2.1 - correctifs chargement)

- **Uploads de textures** : `writeToTexture(GpuTexture, NativeImage, ...)` lit desormais directement la memoire native (`NativeImage.getPointer()`) au lieu de copier l'image entiere via `getPixels()` a chaque sienne (l'atlas etait recopie entierement pour chaque sprite).
- **Recyclage des buffers de staging** : le lot d'uploads est soumis et libere tous les 64 envois (hors render pass), pour ne pas accumuler des milliers d'allocations Vulkan pendant le chargement initial.
- **Traces de diagnostic** : premiere texture, uploads, compilation de pipeline (nom + duree), premiere render pass, premiere presentation.
## 0.19.0 (Phase 2.1 - installation dans initRenderer + gardes anti-crash)

- **Installation au bon moment** : mixin `RenderSystemInitMixin` (config `xalvulkan.blaze.mixins.json`, chargee uniquement en 1.21.11) injecte a la fin de `RenderSystem.initRenderer`. Le `VkBlazeDevice` remplace `DEVICE` avant la creation de toute ressource GPU, et les buffers statiques de `RenderSystem` (`GpuBufferSlice`), `DynamicUniforms` ainsi que le `SamplerCache` sont re-heberges sur le device Vulkan (recherche par type, independante du mapping). Corrige le crash `buffer etranger au backend Vulkan`.
- **`-Dxalvulkan.blaze=auto`** : decision au demarrage uniquement (OpenGL si un shaderpack Iris est actif) ; bascule a chaud retiree (melangeait des ressources des deux backends).
- **Gardes anti-crash** : `writeToBuffer`, `mapBuffer`, `copyToBuffer`, `copyTextureToBuffer`, `copyTextureToTexture`, `createTextureView` et les liaisons de `RenderPass` ne levent plus d'exception sur une ressource d'un autre backend : `Blaze.fail()` puis repli OpenGL.
- Gradle : entree mixin conditionnelle `${blaze_mixins}` dans `fabric.mod.json`, json mixin exclu du build 26.1.
## 0.18.2 (Phase 2.1 — vues cubemap + limites documentées)

- **Vues cubemap** : BlazeTextureView crée une vue VK_IMAGE_VIEW_TYPE_CUBE (6 couches) pour les textures USAGE_CUBEMAP_COMPATIBLE à 6 couches.
- **Limites connues documentées** dans le README (gl_FragCoord, #moj_import, TEXEL_BUFFER, anti-lag).

## 0.18.1 (Phase 2.1 — correctif profondeur)

- **Remap Z OpenGL → Vulkan** : les shaders de sommets reçoivent gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5 (les projections Blaze3D sont en [-1, 1], Vulkan clippe en [0, 1]) — désactivable via -Dxalvulkan.blaze.zremap=false. Test BlazeShadersTest (5 tests).

## 0.18.0 (Phase 2.1 — encodeur Vulkan complet et présentation)

- **CommandEncoder Vulkan complet** : un command buffer primaire par frame, pool de descripteurs réinitialisé par frame, suivi des layouts par image, cache des render passes / framebuffers / sets, clear*, writeToBuffer, mapBuffer, copyToBuffer, writeToTexture (NativeImage + ByteBuffer, conversion RGBA8/RED8) avec staging et **génération de mipmaps**, copyTextureToBuffer (captures), copyTextureToTexture, fences, requêtes timer (stub).
- **RenderPass Vulkan** (BlazePass) : viewport plein cadre à hauteur négative (convention OpenGL), scissor haut-gauche, pipelines compilés depuis RenderPipeline (patch GLSL → SPIR-V via shaderc : layout(set = 0, binding = n) sur samplers/UBO, layout(location = i) sur les entrées de sommets), états blend/depth/cull/topologie, descripteurs mis à jour avant chaque draw, draw, drawIndexed et drawMultipleIndexed.
- **Présentation** (BlazePresenter) : blit shader plein écran (triangle) de la texture de frame vers la swapchain de XalVulkan, kQueuePresentKHR, inversion V compensée (-Dxalvulkan.blaze.flipv=false pour désactiver), recréation automatique au redimensionnement, flip OpenGL annulé quand Vulkan a présenté.
- **Bascule à chaud** (-Dxalvulkan.blaze=auto) : retour OpenGL quand un shaderpack Iris est actif, réactivation quand il est coupé, reconstruction des cibles via MinecraftMixin.
- **Filet anti-crash** : toute erreur (shader, pipeline, swapchain, upload) est capturée et déclenche Blaze.fail() → retour immédiat au GlDevice, sans exception dans Minecraft. Tests BlazeShadersTest (4) + BlazeStateTest (3) verts.

## 0.17.0 (Phase 2.0 — device Vulkan natif + ressources)

- **GpuDevice Vulkan natif** (org.xaltar.xalvulkan.blaze) : VkBlazeDevice implémente l'abstraction GPU de Blaze3D 1.21.11 et crée textures, vues, samplers, buffers (hôte visibles/mappés) et fences sur le VulkanContext existant de XalVulkan.
- **Activation** : -Dxalvulkan.blaze=vulkan ou variable d'environnement XALVULKAN_BLAZE=vulkan (désactivé par défaut). Installation par réflexion sur le champ statique GpuDevice de RenderSystem (indépendant du mapping), pont BlazeBridge sans dépendance de compilation pour le build 26.1.
- **Repli GL automatique** : toute opération de rendu pas encore implémentée (render passes, uploads d'images, copies, présentation = Phase 2.1) déclenche Blaze.fail() → retour immédiat au GlDevice + reconstruction des cibles, sans crash. writeToBuffer et les fences fonctionnent déjà.
- Le package laze est exclu du build 26.1 (API Blaze3D divergente : DepthTestFunction retirée) via uild.gradle.kts. BlazeStateTest (3 tests) vert.

## 0.16.0 (Phase 2 — socle, en cours)

- **Phase 2.0 (partiel) — tables de conversion Blaze3D → Vulkan** : package org.xaltar.xalvulkan.blaze, BlazeState (formats texture, usages images/buffers, profondeur, cull/polygon/index/topologie, samplers). Tables sans type Minecraft -> compilent 1.21.11 et 26.1 ; BlazeStateTest 3 tests.
- **Reste a ecrire pour la Phase 2 complete** : VkBlazeDevice (GpuDevice), VkBlazeEncoder (CommandEncoder + RenderPass + presentTexture), uploads/copies, MDI terrain, bascule a chaud Iris (-Dxalvulkan.blaze). Signatures verifiees dans le jar 1.21.11 (GpuDevice 20 methodes, CommandEncoder 20, RenderPass 13, RenderPipeline complet). Aucun changement en jeu dans cette version.

## 0.15.21

- **Hook de présentation allégé (aucun changement visuel)** :
  - les options JVM (`-Dxalvulkan.native`, `frame`, `demoSwapchain`, `resizeTest`) sont lues **une seule fois** en `static final` — `flag()` faisait `System.getProperty` + `System.getenv` (appel natif) à chaque frame dans `maybeRetryNativeSwapchain()` ;
  - le sondage de redimensionnement (`GLFW.glfwGetFramebufferSize`, appel JNI + pile LWJGL) n'a lieu qu'une frame sur 16 (`RESIZE_POLL_FRAMES`) au lieu de chaque frame.
- Piste écartée : remplacer `WindowMixin` (`@Inject` à `RETURN` sur `getScreenWidth/Height`, qui alloue un `CallbackInfoReturnable` par appel) par un `@Redirect` sur `getfield width/height` — le jar ne contient pas de refmap et Fabric remappe les cibles à l'exécution ; un `@At(target = "Lcom/mojang/…;width:I")` non remappé aurait cassé le chargement de `Window`. Gain estimé (~3 µs/frame) jugé trop faible pour ce risque.
- Rappel : à 800+ FPS en flip OpenGL natif, le coût restant est le rendu du jeu et la présentation OpenGL/DWM, pas XalVulkan (hook désormais en quelques centaines de nanosecondes).

## 0.15.20

- **Correctif de course sur le staging mappé** : en mode `game`, la lecture OpenGL écrivait dans le staging mappé **avant** l'attente de la soumission précédente — le `vkCmdCopyBufferToImage` de la frame N-1 pouvait donc lire des pixels déjà réécrits. `NativeTexturedQuadPresenter.awaitPreviousSubmit()` (publique, idempotente via `fenceWaited`) est appelée par `XalVulkan` juste avant `readNativeFrame` ; `present` la réutilise au lieu de refaire l'attente.
- Résultats mesurés du run 0.15.19 (fenêtre 1722×889 au démarrage, comme attendu) : **`frame` 0,15–0,25 ms** contre 0,4–0,7 ms avant 0.15.16 (une seule copie de frame), `acquire` 0,02–0,10 ms, `présent` 0,06–0,33 ms ; **324–508 FPS en 3440×1440** et **568–580 FPS en 1722×889** en jeu, 60 FPS au menu (limiteur du jeu).

## 0.15.19

- **Diagnostic du blocage `VK_ERROR_NATIVE_WINDOW_IN_USE_KHR`** : le log 0.15.18 montre les **20 reprises sur 20 s toutes en échec**, même en jeu → la fenêtre n'est pas « occupée passagèrement » mais **détenue en permanence par le plein écran exclusif OpenGL** (Minecraft démarré en plein écran : le contexte GL possède le HWND, aucune swapchain DXGI n'est possible). Quand le jeu démarre en fenêtré (1722×889), la création réussit et la bascule plein écran ultérieure ne gêne plus.
  - Message ajouté au démarrage : `Swapchain V2 : la fenêtre est déjà détenue par une autre API (plein écran exclusif OpenGL ou swapchain DXGI précédente) — la démo native redémarre d'elle-même une fois la fenêtre libérée (passer en mode fenêtré, Alt+Entrée, si le blocage persiste)`.
  - Fin des reprises : `Swapchain V2 : reprises épuisées (20 sur 20 s) — … relancer le jeu en mode fenêtré pour activer la démo native`.
  - Journal des reprises réduit aux essais 1 et 10 (au lieu de 1, 5, 10, 15, 20).

## 0.15.18

- **Reprise paresseuse de la démo native quand la fenêtre est occupée** : le log 0.15.17 montrait `VK_ERROR_NATIVE_WINDOW_IN_USE_KHR` toujours présent après les 6 essais (600 ms) — le jeu est passé en plein écran exclusif OpenGL avant notre création, la fenêtre restant détenue côté DXGI. `XalVulkan` retente désormais **une fois par seconde pendant 20 s** en début de frame (`maybeRetryNativeSwapchain`, appelée par `presentFrame`) : la démo démarre dès que la fenêtre se libère (retour fenêtré, fin de la bascule plein écran). Log : `Swapchain V2 (reprise N/20) : …` en cas de succès, avertissement aux essais 1, 5, 10, 15, 20 sinon.
- Retry interne de `Swapchain.create` ramené à **2 essais × 50 ms** (100 ms max) pour ne pas figer la frame : la cadence longue est gérée par l'appelant.
- Contexte : sur le même PC, la démo `native.source=game` en 0.15.15 atteignait 590–691 FPS (`frame 0,4–0,7 ms`) quand la fenêtre était en 1722×889, et le flip OpenGL natif de référence mesure 800–880 FPS (`1,13–1,40 ms/frame`).

## 0.15.17

- **Reprise sur `VK_ERROR_NATIVE_WINDOW_IN_USE_KHR`** : `vkCreateSwapchainKHR` échouait au démarrage (`VkResult -1000000001`, fenêtre portant encore la swapchain DXGI d'une session précédente ou d'une recréation GL en cours — cf. `Previous session ended unexpectedly`) et la démo native était sautée pour toute la session. `Swapchain.create` réessaie désormais jusqu'à **6 fois à 100 ms** sur `VK_ERROR_NATIVE_WINDOW_IN_USE_KHR` et `VK_ERROR_SURFACE_LOST_KHR` (les autres erreurs échouent immédiatement).
- **Messages VkResult lisibles** : `Swapchain.check` affiche le nom du résultat (`VK_ERROR_NATIVE_WINDOW_IN_USE_KHR / VkResult -1000000001`, `VK_ERROR_SURFACE_LOST_KHR`, `VK_ERROR_OUT_OF_DATE_KHR`, `VK_ERROR_DEVICE_LOST`, …). Test `namesCommonVkResults`.

## 0.15.16

- **Blit natif sans copie intermédiaire (une seule copie de frame au lieu de deux)** : `NativeTexturedQuadPresenter.stagingView()` expose le staging **mappé en permanence** (mémoire hôte cohérente) ; la lecture OpenGL écrit directement dedans (`FrameCompositor.Readback` PBO ou repli `glReadPixels`) et `renderAndPresentStaged()` enchaîne barrières + `vkCmdCopyBufferToImage` + draw **sans recopier** la frame. Fini le buffer hôte `memAlloc` de 6 Mo et son `memcpy` par frame.
  - écritures `byte[]`/`ByteBuffer` et `updateTexture` redirigées vers le mapping s'il existe (pas de double `vkMapMemory` sur la même plage, interdit par la spec) ; `vkUnmapMemory` dans `close()`.
- **Log allégé en mode `game`** : plus de `phase`/`phases des 4 dernières frames` (démo damier uniquement) — `…, source frame du jeu` tout court.
- Constat du test 0.15.15 (RTX 9070 XT, 1722×889) : **590–691 FPS** en jeu avec `acquire 0,04 ms`, `présent 0,06 ms`, `frame 0,4–0,7 ms` ; `VK_EXT_full_screen_exclusive` est **présent** sur ce pilote.

## 0.15.15

- **Correctif orientation du blit natif (image du jeu à l'envers)** : en Vulkan, `NDC y = -1` est le **haut** de l'image (origine en haut à gauche). Les sommets du quad historiques (`v = 1` en haut) convenaient donc déjà à une source `glReadPixels` (lignes de bas en haut) ; le `VERTICES_FLIPPED` introduit en 0.15.14 inversait V pour rien et affichait la frame du jeu à l'envers. Le damier ne l'avait jamais révélé (motif symétrique verticalement).
  - `VERTICES_BOTTOM_UP` (v = 1 en haut) → `createGameFrame` (`-Dxalvulkan.native.source=game`) ;
  - `VERTICES_TOP_DOWN` (v = 0 en haut) → `create` (damier généré, désormais lui aussi dans le bon sens) ;
  - `vertexBytes(boolean bottomUpSource)` explicite ; test renommé `quad_vertices_cover_both_row_orders` (v = 1 sur le sommet `y = -1` pour la source bas→haut, v = 0 pour haut→bas).

## 0.15.14

- **Phase 1 — blit dynamique natif de la frame du jeu (`-Dxalvulkan.native.source=game`)** : le presenter natif n'affiche plus le damier mais la **vraie frame Minecraft**, en pleine résolution.
  - `NativeTexturedQuadPresenter.createGameFrame` : texture `largeur×hauteur` de la swapchain, UV **inversés** (`vertexBytes(true)` — `glReadPixels` rend les lignes de bas en haut), staging et image dimensionnés dynamiquement (`copyRegion(stack, w, h)`).
  - `renderAndPresent(ByteBuffer)` : upload direct depuis le buffer hôte de la frame (aucune copie Java supplémentaire) ; `NativeResources.Buffer.write(VkDevice, ByteBuffer)` mappe et copie via `memCopy`.
  - `XalVulkan` : buffer direct (`MemoryUtil.memAlloc`) + anneau PBO (`FrameCompositor.Readback.create`) recréés au redimensionnement, libérés à la fermeture ; lecture PBO avec repli `glReadPixels` synchrone (`FrameCompositor.readFrame`).
  - Log : `quad texturé 1722x889 (frame du jeu), …` et dans la cadence `source frame du jeu`.
- **Réutilisation GL** : `FrameCompositor.Readback`, `FrameCompositor.PackState` (publics) et `FrameCompositor.readFrame(destination, w, h)` factorisent la lecture d'image OpenGL (état pack sauvegardé/restauré) pour le compositeur et le presenter natif.
- Tests : `flipped_quad_vertices_invert_v` (UV inversés, positions/UV U inchangés).

## 0.15.13

- **Correctif CI (0.15.12 n'a pas été publiée)** : le test `glsl_compilation_is_cached_by_source` appelait shaderc ; les natives `lwjgl-shaderc` du projet sont Windows-only, d'où un `UnsatisfiedLinkError` sur le runner Linux. Le cache est maintenant testé sans natives : `GlslToSpirv.memoize(clé, supplier)` et `GlslToSpirv.cacheKey(nom, vertex, source)` (compteur d'appels, copies défensives, échec de compilation non mis en cache).

## 0.15.12

- **Localisation du plafond à 60 FPS** : `présent 0.06 ms` dans le log 0.15.11 montre que `vkQueuePresentKHR` ne bloque pas — c'est `vkAcquireNextImageKHR` qui attend la libération d'une image de swapchain. Instrumentation ajoutée : `acquireNanos()` et `frameNanos()` (durée totale de `renderAndPresent`), loguées dans la ligne de cadence : `…, acquire 16.55 ms, présent 0.06 ms, frame 16.71 ms, phase 11/16, phases des 4 dernières frames 9,10,11,11`.
- **Sonde : `VK_EXT_full_screen_exclusive` suivie** (`ExtensionCatalog`, rôle `SWAPCHAIN`) — condition pour un plein écran exclusif capable de dépasser le rafraîchissement en fenêtré Windows.
- **Cache mémoire SPIR-V dans `GlslToSpirv.compile`** : les shaders d'un même source ne sont compilés qu'une fois (fini la recompilation des 2 shaders à chaque redimensionnement / recréation de presenter). Test `glsl_compilation_is_cached_by_source`.

## 0.15.11

- **Preuve du défilement dans les logs** : la ligne de cadence (toutes les 2 s) ajoute `phases des 4 dernières frames a,b,c,d` — la progression de ces 4 phases consécutives montre directement que le damier avance (une phase toutes les 31,25 ms) et que la texture est bien ré-uploadée à chaque frame. `t` passe à 3 décimales. Sans cela, un rapport périodique régulier peut s'aliaser avec la période du damier (2,000 s = 64 px = 4 périodes pile à 32 px/s).

## 0.15.10

- **Cadence de la démo loguée toutes les 2 s (et non plus toutes les 300 frames)** : une session courte ne produisait aucune ligne. Format : `Natif (nativevk) : 412 frames, 58 FPS, t=6.94 s, présent 15.92 ms (dernière frame), phase 11/16` — `t` est le temps écoulé depuis le démarrage de la démo, `phase` la phase courante du damier.
- **Instrumentation `NativeTexturedQuadPresenter.presentNanos()`** : durée du `vkQueuePresentKHR` de la dernière frame. ~16,7 ms = plafond d'affichage (DXGI fenêtré) ; quelques µs = limite CPU/GPU côté XalVulkan.

## 0.15.9

- **Log de cadence lisible (fin de l'ambiguïté sur la phase)** : la ligne des 300 frames inclut le temps écoulé — `Natif (nativevk) : 600 frames présentées, 60 FPS, t=10.02 s (texture 64x64 ré-uploadée par frame, phase 7/16)`. À exactement 60 FPS, 300 frames = 5,000 s, soit 10 périodes pleines du damier (16 px / 32 px/s = 0,5 s) : la phase loguée retombait toujours sur la même valeur alors que le défilement tournait.
- **Présentation en fenêtre Windows** : `mode de présentation immediate` est désormais décrit avec la nuance réelle — DXGI peut plafonner au rafraîchissement en fenêtre (60 FPS constatés en `immediate` alors que le jeu tourne à 1000+ FPS en flip OpenGL), le dépassement demandant plein écran exclusif / `VK_EXT_full_screen_exclusive` (non exposé ici).
- **Override `-Dxalvulkan.present=…` sécurisé** : le mode demandé (`immediate`, `mailbox`, `fifo`) est validé contre les modes réellement proposés par la surface via `SwapchainChoice.choosePresentMode`, avec repli sur `fifo` au lieu d'un `vkCreateSwapchainKHR` en échec.

## 0.15.8

- **Boucle de présentation native débridée (défilement visible)** : `renderAndPresent` faisait `vkWaitForFences` **puis** `vkQueuePresentKHR` **puis** `vkQueueWaitIdle` → chaque frame attendait la fin de la présentation (~1 frame par rafraîchissement, d'où l'absence de log des 600 frames en 7 s de test et un damier perçu figé). Désormais : attente du fence de la **soumission précédente** en début de frame (le fence de swapchain est réutilisé comme fence de soumission), écriture du staging, acquisition, `vkQueueSubmit` + `vkQueuePresentKHR` **sans `vkQueueWaitIdle`**.
- **Sémaphores « rendu fini » par image de swapchain** (`createPresentSemaphores`, `presentDone[index]`) au lieu d'un sémaphore unique partagé : la présentation de l'image N attend son propre sémaphore sans sérialiser les frames suivantes. Créés dans `create`, détruits dans `close` et dans le chemin d'erreur.
- **Logs de cadence** : `Natif (nativevk) : première frame présentée (phase X/16)` à la première frame, puis une ligne **toutes les 300 frames** avec les FPS et la phase : `Natif (nativevk) : N frames présentées, F FPS (texture 64x64 ré-uploadée par frame, phase X/16)`. `describe()` mentionne les sémaphores de présentation.

## 0.15.7

- **Défilement du damier visible (correctif)** : la phase était indexée sur le compteur de frames (`count % 16`) ; à ~1000 FPS présentés en mode `immediate`, un cycle de 16 phases durait ~16 ms, donc chaque image affichée à 60 Hz échantillonnait une phase quasi aléatoire → damier perçu **figé**. L'animation est désormais **cadencée sur le temps** : `patternPhase(nanos)` = `(nanos × 32 px/s) / 1 s mod 16` (`PATTERN_PIXELS_PER_SECOND = 32`), soit 1 px toutes les 31,25 ms, indépendamment du FPS. `patternForPhase(int)` sert le cache de 16 phases (zéro allocation par frame).
- Logs : `Natif (nativevk) : boucle de présentation active (flipFrame intercepté, damier 64x64 défilant 32 px/s via staging → image dans la même soumission)` et, toutes les 600 frames, `… (texture 64x64 ré-uploadée par frame, phase N/16)` — la phase qui change d'un log à l'autre prouve la mise à jour par frame.
- Tests : `textured_quad_pattern_scrolls_in_cached_phases` vérifie aussi le cadencement temporel (31,25 ms → 1 px, 250 ms → phase 8, 500 ms → retour phase 0, entrée négative bornée).

## 0.15.6

- **Phase 1 — texture dynamique par frame** : `NativeTexturedQuadPresenter.renderAndPresent(byte[] rgba)` écrit le staging (mémoire hôte cohérente) puis, **dans la même soumission que le draw**, enchaîne `SHADER_READ_ONLY → TRANSFER_DST_OPTIMAL`, `vkCmdCopyBufferToImage` et le retour en `SHADER_READ_ONLY_OPTIMAL` avant le render pass — aucun `vkQueueWaitIdle` supplémentaire par frame. Barrières et région de copie factorisées (`textureBarrier`, `copyRegion`) et réutilisées par l'upload initial.
- **Démo animée** : `patternPixels(size, shift)` (damier décalé horizontalement) et `patternForFrame(frame)` (16 phases périodiques mises en cache, zéro allocation par frame). `-Dxalvulkan.native=true -Dxalvulkan.frame=true` fait défiler le damier violet Xaltar à chaque frame ; log `Natif (nativevk) : N frames présentées (texture 64x64 ré-uploadée par frame)`.
- Log : préfixe doublé corrigé (`Natif (nativevk) : quad texturé 64x64 …`).
- Tests : `textured_quad_pattern_scrolls_in_cached_phases` (décalage, périodicité 16 px, cache de phases).

## 0.15.5

- **Phase 1 — quad texturé natif (`NativeTexturedQuadPresenter`)** : texture 64×64 générée (damier violet Xaltar/sombre), uploadée par staging (`vkCmdCopyBufferToImage`, transitions `UNDEFINED → TRANSFER_DST → SHADER_READ_ONLY`), sampler linéaire + set de descripteurs `COMBINED_IMAGE_SAMPLER` (`NativeDescriptors`), pipeline natif position+UV (`NativePipelines` + `VertexLayout`), `vkCmdDraw(6)` et présentation swapchain. Remplace le triangle comme démo `-Dxalvulkan.native=true -Dxalvulkan.frame=true` : valide en jeu buffer → texture → descripteurs → pipeline → render pass → submit → present.
- Tests : `textured_quad_vertices_and_checker_pattern` (96 octets de sommets, damier 16×16).

## 0.15.4

- **Phase 1 — descripteurs natifs (`NativeDescriptors`)** : layout de set (`Binding`, `createSetLayout`), pool dimensionné depuis les bindings (`poolSizes`, `createPool`), allocation (`allocateSets`), écriture `COMBINED_IMAGE_SAMPLER` (`writeImageSampler`). Tests `descriptor_pool_sizes_follow_bindings`.
- **Phase 1 — premier rendu natif présenté (`NativeTrianglePresenter`)** : triangle plein écran dégradé tiré d'un **buffer de sommets** (`VertexLayout` FLOAT2+FLOAT3 + `NativeResources` + `NativePipelines`), rendu dans l'image de swapchain et présenté (`vkQueuePresentKHR`). Activé par `-Dxalvulkan.native=true -Dxalvulkan.frame=true` (remplace le démo `TriangleRenderer` dans ce cas) : valide la chaîne native complète (vertex buffer → pipeline → render pass → submit → present) de bout en bout, recréée au redimensionnement.
- Logs : `Natif (nativevk) : natif (nativevk) : 1 pipeline, N framebuffers, …` et `Natif (nativevk) : N frames présentées`.

## 0.15.3

- **`compose=auto` ne compose plus en 1:1** : la composition 1:1 n'apporte rien à l'image et coûte `lecture + Vulkan` ≈ 0,45–0,55 ms/frame (profil Spark : 58 % du render thread déjà bloqué dans `glfwSwapBuffers`). En `auto`, la composition n'est plus activée que si `XALVULKAN_SCALE < 1` (upscale) ; les shaderpacks Iris restent en **flip OpenGL natif** (`Rendu V3.2 (auto) : flip OpenGL natif (shaderpack Iris actif, composition 1:1 inutile…)`).
- **`-Dxalvulkan.compose=auto-shaders`** : conserve l'ancien comportement (composition à chaud quand un shaderpack Iris est actif, avec destruction/recréation de la swapchain au retour GL) pour les tests A/B.
- **Phase 1 — `NativeResources`** : buffers GPU (`createBuffer` + `write` mappé), images 2D + vue couleur (`createImage`), sampler linéaire (`createLinearSampler`), choix du type mémoire (`chooseMemoryType`, testé). Le test de fumée `-Dxalvulkan.native=true` crée et détruit désormais aussi un buffer 64 o, une image 64×64 + vue et un sampler sur le GPU réel.
- Tests : `ComposeModeTest` (auto / auto-shaders), `NativeFoundationTest` (choix du type mémoire).

## 0.15.2

- **Retour à chaud Vulkan → OpenGL corrigé (écran figé)** : en mode `auto`, quand les shaders Iris sont désactivés en jeu, la composition est coupée **et la swapchain + la surface Vulkan sont détruites** (après `vkDeviceWaitIdle`). La swapchain DXGI gardait la main sur le HWND après avoir présenté, ce qui laissait la fenêtre figée sur la dernière image au retour du flip OpenGL. Surface, swapchain et compositeur sont recréés à la prochaine activation à chaud (activation shaders).
- **Bascule plus rapide** : sondage d'`iris.properties` **basé sur le temps** (toutes les 100 ms, au lieu de 60 frames), temporisation de **500 ms** après le dernier changement du fichier (Iris écrit puis recharge son pipeline/Voxy) et débounce de 2 sondages → réaction en ~0,2–0,3 s quel que soit le FPS.
- **Instrumentation** : `Bascule composition : … (N ms)` à l'activation et à la coupure ; compteur en flip natif `Rendu OpenGL natif : 600 frames, N FPS (X.XX ms/frame)` toutes les 600 frames (remis à zéro à chaque bascule).
- `recreateForSize` ignore les redimensionnements quand la surface Vulkan n'existe pas (mode flip natif après coupure à chaud).

## 0.15.1

- **Flux de sommets natif (`VertexLayout`)** : description pure (stride, attributs `FLOAT2`/`FLOAT3`/`FLOAT4`/`UBYTE4_NORMALIZED`, décalages) validée à la construction ; `NativePipelines.create` accepte désormais un `VertexLayout` et renseigne `pVkVertexInputBindingDescriptions`/`pVertexAttributeDescriptions` (binding 0). Test `vertex_layouts_validate_stride_and_offsets`.

## 0.15.0

- **Composition automatique (`-Dxalvulkan.compose=auto` / `XALVULKAN_COMPOSE=auto`)** : la composition GL → Vulkan n'est activée que lorsqu'elle sert — un shaderpack Iris est actif (`enableShaders=true` et `shaderpack` défini dans `config/iris.properties`, cf. `IrisState`) ou un render scale `XALVULKAN_SCALE < 1` est demandé. Sans shaderpack, XalVulkan laisse le flip OpenGL natif : aucun coût de copie (0,42–0,52 ms/frame mesurés sur le journal d'un joueur pour une image identique). Les modes explicites `true` et `compose.force` restent inchangés.
- **Bascule à chaud** : en mode `auto`, XalVulkan sonde `config/iris.properties` toutes les 60 frames (débounce de 2 sondages pour ne pas réagir au milieu d'un rechargement de pipeline d'Iris) et active ou coupe la composition dans la même session, sans relancer le jeu. Si `XALVULKAN_SCALE < 1`, la composition reste active (upscale).
- **Socle du backend Vulkan natif (`nativevk`, Phases 0–1)** : `PipelineKey` (clé immuable d'état fixe pour le cache de pipelines), `GlslToSpirv` (réécriture `#version 450` + compilation shaderc), `PipelineCacheStore` (cache disque SHA-256 des artéfacts), `TransientArena` (allocateur linéaire aligné pour UBO/staging), `GlCoverage` (journal de couverture GL pour prioriser la traduction), `NativePipelines` (création d'un pipeline graphique depuis une `PipelineKey` et test de fumée derrière `-Dxalvulkan.native=true`).
- Tests : `IrisStateTest`, `ComposeModeTest`, `NativeFoundationTest`.
- Journaux : `Rendu V3.2 (auto) : shaderpack Iris actif → composition` / `aucun shaderpack Iris actif → flip OpenGL natif (aucune composition)` / `composition activée à chaud` / `composition coupée`.

## 0.14.0

- **Deux frames en vol** : le compositeur possède 2 slots complets (command buffer dédié sur la command pool du contexte, fence, sémaphore d'acquisition, staging, image intermédiaire + descripteur, passe EASU et sémaphores « rendu fini » par image de swapchain). Le CPU prépare la frame N (lecture PBO + soumission) pendant que le GPU compose la N-1 ; on n'attend plus que la fence du slot réutilisé (2 frames plus tard) au lieu de la frame précédente. Aucun changement visuel : même résolution (render scale 1.0), même image à l'écran.
- **Log dédupliqué** : suppression du forward SLF4J de XalVulkan (chaque ligne sortait 2× : sink XalLog + SLF4J).
- **Instrumentation** : toutes les 600 frames, log `Profilage composition : X.XX ms/frame (lecture X.XX ms · Vulkan X.XX ms · jeu X.XX ms)` (`-Dxalvulkan.profile=false` pour couper), pour mesurer précisément la part XalVulkan dans la frame.
- `describe()` indique désormais « 2 frames en vol ».## 0.13.1

- **Upscale sans drapeau compose** : définir `XALVULKAN_SCALE < 1` (`-Dxalvulkan.scale=0.75`) active désormais la composition/render scale automatiquement, même sans `-Dxalvulkan.compose=true` (profil « Performance (Vulkan) » du pack, mode graphique OpenGL).## 0.13.0

- **Render scale réel (XALVULKAN_SCALE < 1)** : quand l'upscale Vulkan est actif, le framebuffer OpenGL du jeu est réellement réduit (`WindowMixin` sur `getScreenWidth`/`getScreenHeight` + redimensionnement du framebuffer principal via `Minecraft.resizeDisplay()`/`resizeGui()`), ce qui fait rendre moins de pixels à Minecraft/Sodium/Voxy → **gain de FPS réel**. La frame réduite est lue puis agrandie en Vulkan (EASU compute + RCAS) vers la swapchain pleine résolution. L'ancienne passe de downscale Vulkan (inutile) est supprimée.
- **Composition 1:1 ignorée par défaut** : quand `XALVULKAN_SCALE` vaut 1.0 et que `-Dxalvulkan.compose.force=true` n'est pas fourni, la composition GL → Vulkan n'est plus démarrée (copie complète par frame sans gain) : le flip OpenGL natif est conservé, aucun coût FPS. La composition ne s'active donc que pour l'upscale (ou en mode démo/forcé).
- **Lecture PBO asynchrone par défaut** (`-Dxalvulkan.pbo=false`/`0`/`off`/`no` pour couper) : anneau de 3 PBO avec une barrière GL par PBO ; on mappe le PBO le plus récent déjà signalé, sinon on attend brièvement la barrière la plus ancienne puis on mappe (blocage borné sur la copie PBO) au lieu de retomber sur un `glReadPixels` synchrone qui coûtait un flush complet à haut FPS. État GL de pack sauvegardé/restauré, mappages partiels toujours refusés.## 0.12.3

- **V-Sync du jeu respecté pour la présentation Vulkan** : `MinecraftMixin` transmet l'option V-Sync de Minecraft (`options.enableVsync()`) à `XalVulkan.onFirstTick`. V-Sync activé → swapchain en FIFO (cadencé sur l'écran) ; **V-Sync désactivé → mode non plafonné : IMMEDIATE d'abord** (aucune cadence écran, tearing possible, comme le swap interval 0 d'OpenGL), puis MAILBOX, puis FIFO en dernier recours. C'est ce qui manquait pour dépasser le taux de rafraîchissement : sur Windows, MAILBOX est émulé et reste cadencé, d'où le plafond encore présent en 0.12.2.
- Override manuel toujours disponible : `-Dxalvulkan.present=mailbox|immediate|fifo` (`XALVULKAN_PRESENT`).
- Journaux plus explicites : `Options du jeu : V-Sync …`, `Swapchain V2 : … mode de présentation immediate (non plafonné, tearing possible)|mailbox|fifo`, et cadence mesurée toutes les 600 frames (`Rendu V3.2 : 600 frames composées …, N FPS`).## 0.12.2

- **Composition non plafonnée au taux de rafraîchissement** : la boucle OpenGL → Vulkan ne se cale plus sur la présentation. La swapchain demande une image de plus que le minimum (`minImageCount + 1`, soit 3 images en pratique) pour que MAILBOX ne bloque plus à l'acquisition, et le compositeur possède sa propre synchronisation : une fence pour la composition GPU (attendue au début de la frame suivante) et un sémaphore « rendu fini » par image de swapchain. `vkQueueWaitIdle` et l'attente de fence après `vkQueuePresentKHR` sont supprimés.
- **Acquisition sans gel** : si aucune image de swapchain n'est disponible, la frame est sautée sans bloquer le jeu (l'écran garde la dernière image présentée).
- **Mode de présentation configurable** : `XALVULKAN_PRESENT=mailbox|immediate|fifo` (`-Dxalvulkan.present=…`), mailbox par défaut, repli FIFO si indisponible ; `SwapchainChoice.normalizePresent` + tests.## 0.12.1

- **Correction du rendu corrompu et du gel sur « Joining world… » (AMD et NVIDIA)** : la lecture PBO de la V4.5 est désormais **optionnelle** (`-Dxalvulkan.pbo=true` / `XALVULKAN_PBO=true`), désactivée par défaut. Sur les pilotes AMD et NVIDIA, le mappage du PBO renvoyait une image incomplète (bandes de bruit en bas de l'écran) et pouvait bloquer le thread de rendu ; la composition repasse par la lecture synchrone, déjà validée en jeu.
- **État GL de lecture assaini et restauré** : `GL_PACK_ROW_LENGTH`, `GL_PACK_SKIP_ROWS`, `GL_PACK_SKIP_PIXELS`, `GL_PACK_SWAP_BYTES`, `GL_PACK_ALIGNMENT`, `GL_READ_BUFFER` et la liaison `GL_PIXEL_PACK_BUFFER` sont sauvegardés puis restaurés autour de chaque lecture, et le tampon lu est choisi selon le FBO lié (`GL_BACK` ou `GL_COLOR_ATTACHMENT0`) — plus de corruption quand un autre mod (Sodium, etc.) a modifié l'état de pack.
- **Plus de gel du jeu sur un pilote récalcitrant** : `vkAcquireNextImageKHR` du compositeur attend au maximum 2 s (au lieu d'une attente infinie) ; au-delà, la composition Vulkan est désactivée pour la session et Minecraft reprend son flip OpenGL normal.
- **PBO durci quand il est activé** : barrière `glFenceSync`/`glClientWaitSync` (mappage sans attente), refus de tout mappage partiel (retour à la lecture synchrone), suppression propre des barrières.
## 0.12.0

- **Sonde Vulkan robuste sous pilote NVIDIA (fin du crash « Out of stack space »)** : les énumérations d'extensions (`VulkanQueries.instanceExtensions`, `deviceExtensions`, `graphicsQueueFamily`) et les `VkPhysicalDeviceProperties` ne sont plus allouées dans la `MemoryStack` de LWJGL (64 Kio par thread, saturée par les longues listes d'extensions NVIDIA) mais sur le tas natif, libérées dans un `finally`. Le message d'échec de sonde distingue la pile LWJGL saturée (« définir -Dorg.lwjgl.system.stackSize=512 ») des autres erreurs Vulkan.
- **Plus aucun `OutOfMemoryError` ne tue le jeu** : `XalVulkan.onInitializeClient` attrape `Throwable` autour de `VulkanContext.create()` / `recordEmptyCommandBuffer()` (avant : seulement `RuntimeException`, l'erreur remontait sur le Render thread et Minecraft plantait sur une `NullPointerException` de génération de rapport — MC-307905), et `VulkanContext.create()` nettoie instance/device aussi sur `Error` avant de relancer.
- **Lecture de la frame OpenGL sans blocage (V4.5)** : double tampon de PBO (`GL_PIXEL_PACK_BUFFER`) avec `glMapBufferRange` — la frame N est lue dans un PBO pendant que la frame N-1 est copiée vers le buffer de staging Vulkan (une frame de latence, plus de `glReadPixels` synchrone). Repli automatique sur la lecture synchrone si les PBO ou le mappage de plage manquent, ou en cas d'erreur GL. Libération des PBO à la fermeture du compositeur.

## 0.11.1

- Avertissement explicite au démarrage quand `XALVULKAN_SCALE` < 1 : qualité dégradée (le jeu rend toujours en pleine résolution, aucun gain de FPS), conseil de rester à 0,75 minimum ou 1,0.
- Documentation clarifiée : l'upscale < 1 est expérimental et n'est pas le vrai EASU/RCAS de FidelityFX.

## 0.11.0

- Passe compute EASU (`EasuStage`) : image de sortie `STORAGE_BIT | SAMPLED_BIT`, layout compute (sampler source + storage image), pipeline compute (`local_size 16×16`, `shaderc_glsl_compute_shader`), dispatch `ceil(w/16) × ceil(h/16)`, barrières `COLOR_ATTACHMENT_OUTPUT → COMPUTE_SHADER` / `GENERAL → SHADER_READ_ONLY_OPTIMAL`.
- Shader EASU-like : Lanczos2 4×4 avec anisotropie orientée par le gradient local ; passe graphique finale RCAS (`RCAS_FRAGMENT_SHADER`, 5 taps) ; pool de descripteurs 4 sets (4 `COMBINED_IMAGE_SAMPLER`, 1 `STORAGE_IMAGE`).
- Correctif en cours de route : `VK_ERROR_OUT_OF_POOL_MEMORY` (pool à 3 descripteurs `COMBINED_IMAGE_SAMPLER` au lieu de 4).
- Validé en jeu (1.21.11, RX 9070 XT) : `upscale 0.5 (… EASU compute + RCAS, netteté 0.8)`, 600 → 4200 frames composées, aucune erreur.

## 0.10.0

- Gestion du redimensionnement de fenêtre (V4.3) : comparaison à chaque frame entre la taille du framebuffer GLFW (`glfwGetFramebufferSize`) et celle de la swapchain ; recréation complète (device idle → fermeture compositeur/swapchain → nouvelle swapchain → reconstruction du renderer actif).
- `VulkanContext.waitIdle()` ; mode de rendu mémorisé (`compose`/`frame`) pour la reconstruction.
- Test automatique de redimensionnement (`XALVULKAN_RESIZETEST=true`) : passage à 1024×600 à la frame 300.
- Validé en jeu (1.21.11, RX 9070 XT) : `Redimensionnement : 1024x600 → swapchain 1024x600`, `compositeur 1024x600 … upscale 0.5 (512x300 → 1024x600, netteté 0.5)`, 600 / 1200 frames composées, aucune erreur.

## 0.9.0

- Upscale bicubique Catmull-Rom (16 taps, poids séparables) pour la passe d'affichage en mode upscale, suivi de la netteté adaptative bornée min/max.
- Force de netteté paramétrable : `XALVULKAN_SHARPEN` / `-Dxalvulkan.sharpen` (0 à 1, défaut 0,5), transmise dans la push constant (20 octets : `sourceSize`, `targetSize`, `sharpness`).
- Shaders compilés par `shaderc` validés en jeu (1.21.11, RX 9070 XT) : `upscale 0.5 (rendu interne 427x240 → 854x480, netteté 0.8)`, 600 / 1200 frames composées, aucune erreur.
- État FidelityFX documenté (portage public passé en compute shaders ; SDK natif à intégrer en V4.3).

## 0.8.0

- Upscaler spatial avec netteté adaptative (V4.1) : en mode upscale, la passe d'affichage utilise `UPSCALE_FRAGMENT_SHADER` (5 taps, contraste local, renforcement borné min/max type RCAS) au lieu du bilinéaire simple.
- Push constant (16 octets, stage fragment) ajoutée au pipeline layout du compositeur pour transmettre les tailles source et cible.
- Test de garde-fou `upscaleShaderAppliesAdaptiveSharpening`.
- Validé en jeu (1.21.11, RX 9070 XT) : `upscale 0.5 (rendu interne 427x240 → 854x480)`, 600 / 1200 frames composées, aucune erreur.

## 0.7.1

- Correction de l'orientation de l'image en mode upscale (échelle < 1) : la passe d'affichage utilise un vertex shader à UV directs (`VERTEX_SHADER_DIRECT`) au lieu de ré-appliquer l'inversion des UV utilisée pour lire l'image OpenGL (double inversion qui retournait l'image verticalement).
- Test de garde-fou `FrameCompositorShaderTest` (UV inversés pour la lecture GL, UV directs pour l'affichage de la cible réduite).

## 0.7.0

- Chaîne d'upscaling en deux passes (`FrameCompositor` avec facteur d'échelle, `XALVULKAN_SCALE` / `-Dxalvulkan.scale`, 0,25 à 1,0) : cible de rendu interne réduite (`COLOR_ATTACHMENT | SAMPLED`, `finalLayout SHADER_READ_ONLY_OPTIMAL`), render pass, framebuffer, second pipeline et second descriptor set ; passe A de réduction, passe B d'agrandissement vers la swapchain.
- Pool de descripteurs porté à 2 sets ; `Scaled` regroupe les ressources internes et est libéré dans `close()` et en cas d'échec de création.
- Validé en jeu (1.21.11, RX 9070 XT) : `upscale 0.5 (rendu interne 427x240 → 854x480)`, 600 / 1200 / 1800 frames composées, aucune erreur.

## 0.6.0

- Composition OpenGL → Vulkan (`FrameCompositor`) : à chaque `flipFrame`, la frame OpenGL est lue par `glReadPixels` dans un staging buffer mappé (`HOST_VISIBLE | HOST_COHERENT`), copiée (`vkCmdCopyBufferToImage`) dans une texture `R8G8B8A8_UNORM` (`DEVICE_LOCAL`), échantillonnée par un sampler linéaire (descriptor set `COMBINED_IMAGE_SAMPLER`) et affichée par un quad plein écran dans la swapchain.
- Mode opt-in : `-Dxalvulkan.compose=true` ou `XALVULKAN_COMPOSE=true` (le mode triangle V3.1 reste avec `xalvulkan.frame`).
- Validé en jeu (1.21.11, RX 9070 XT) : `Rendu V3.2 : compositeur 854x480…`, `composition OpenGL → Vulkan active`, 600 / 1200 / 1800 frames composées (~60 fps), aucune erreur.

## 0.5.0

- Boucle de présentation V3.1 : mixin `FlipFrameMixin` sur `RenderSystem.flipFrame` (deux signatures selon la cible, via Stonecutter `//? if <26.1` : `flipFrame(Window, TracyFrameCapture)` en 1.21.11 et `flipFrame(TracyFrameCapture)` en 26.1) ; quand le rendu Vulkan est actif, `XalVulkan.presentFrame()` présente la frame Vulkan et le flip OpenGL est annulé.
- `TriangleRenderer` : push constant `time` (rotation lente du triangle), `renderAndPresent(float time)`.
- Compteur de frames journalisé toutes les 600 frames ; en cas d'erreur le rendu Vulkan est désactivé et OpenGL reprend la main.
- Validé en jeu (1.21.11, RX 9070 XT) : `Rendu V3.1 : boucle de présentation active (flipFrame intercepté)` puis 600 / 1200 / 1800 frames présentées (~60 fps), aucune erreur.

## 0.4.0

- Premier rendu Vulkan (`ShaderCompiler`, `TriangleRenderer`) : shaders GLSL 450 compilés en SPIR-V à l'exécution via `lwjgl-shaderc` (implémentation et natives embarquées en Jar-in-Jar), render pass (attachement couleur `PRESENT_SRC_KHR`), image views, framebuffers, pipeline layout, pipeline graphique (vertex input vide, `TRIANGLE_LIST`, viewport/scissor dynamiques, cull et blend désactivés).
- `TriangleRenderer.renderAndPresent()` : clear sombre, bind, viewport/scissor, `vkCmdDraw(3)`, submit avec sémaphores/fence, présentation.
- Getters exposés sur `Swapchain` (handle, dimensions, format, images, sémaphores, fence).
- Démonstrations opt-in : `-Dxalvulkan.frame=true` (triangle V3) ou `XALVULKAN_FRAME=true`, `-Dxalvulkan.demoSwapchain=true` (clear mauve) ou `XALVULKAN_DEMO=true`.
- Validé en jeu (1.21.11, RX 9070 XT) : `Rendu V3 : 1 pipeline, 2 framebuffers 854x480, format 44` puis `triangle rendu dans l'image 0 puis présenté`, aucune erreur.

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
