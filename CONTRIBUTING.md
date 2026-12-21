# Contribuer à XalVulkan

## Règles du projet

- **Clean-room** : ne copier aucun code d'un autre projet (Polydium, VulkanMod, Sodium, etc.). Les seules exceptions sont les composants sous licence MIT/Apache-2.0/BSD, crédités dans `THIRD_PARTY_NOTICES.md`.
- **Zéro dépendance externe** : le mod ne dépend que de Fabric Loader (et de Minecraft). Pas de Fabric API, pas de Kotlin, pas de bibliothèque tierce. XalLib est imbriquée dans le jar.
- **Multi-version** : le code doit compiler sur les 2 cibles (`1.21.11`, `26.1`). Utiliser les commentaires Stonecutter `//? if` pour les différences d'API.
- **Java** : release 21 pour 1.21.11, release 25 pour 26.1 (voir `stonecutter.properties.toml`).
- Toute étape doit rester sûre : la sonde ne modifie rien au rendu et se dégrade proprement si Vulkan est absent.

## Vérifications avant commit

```powershell
./gradlew :1.21.11-fabric:build
./gradlew :26.1-fabric:build
```

## Style

- 4 espaces, LF, UTF-8 (voir `.editorconfig`).
