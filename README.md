# Catálogos CloudStream

Repositorio propio de extensiones para **CloudStream** basado en la plantilla `recloudstream/TestPlugins`, con **4 catálogos temáticos independientes** inspirados en `CatalogoGeneral`. Ninguno aloja video: únicamente consultan metadatos (AniList / TMDB) y delegan búsqueda y reproducción a los proveedores ya instalados y permitidos por cada catálogo.

## Arquitectura

```text
Catalogos/
├── build.gradle.kts               # Inyecta CatalogCore como srcDir compartido en cada plugin
├── settings.gradle.kts            # Auto-incluye módulos de extensión (excluye CatalogCore)
├── repo.json                      # Manifiesto de repositorio apuntando a builds/plugins.json
├── .github/workflows/build.yml    # Compila .cs3 + plugins.json y publica en la rama builds
├── CatalogCore/                   # Núcleo compartido (sin duplicar lógica en los 4 módulos)
│   └── src/main/kotlin/com/catalogos/core/
│       ├── CatalogConfig.kt       # CatalogProfile, CatalogSourceKind, CatalogSectionDef
│       ├── DefaultCatalogProfiles.kt # Perfiles ANIME, DORAMAS, PELICULAS, SERIES
│       ├── CatalogModels.kt       # Modelos internos y PlaybackPayload
│       ├── CatalogStorage.kt      # SharedPreferences aislado por catalogId
│       ├── CatalogCache.kt        # Caché en memoria con TTL acotada
│       ├── ProviderClassifier.kt  # Clasificador en 3 capas (TvType -> alias -> usuario)
│       ├── TitleMatcher.kt        # Normalización y score (romaji/en/ja/es/original + año)
│       ├── DelegationEngine.kt    # Búsqueda/load/loadLinks delegados en paralelo con timeouts
│       ├── AniListClient.kt       # AniList GraphQL público (incluye filas opcionales por usuario)
│       ├── TmdbClient.kt          # TMDB v3/v4 (es-MX + fallback en-US, multi-idioma)
│       ├── BaseCatalogProvider.kt # MainAPI base reutilizable
│       └── CatalogSettingsDialog.kt # Diálogo programático "Fuentes permitidas" + ajustes
├── CatalogoAnime/                 # Perfil ANIME (solo build.gradle.kts + CatalogoAnimePlugin.kt)
├── CatalogoDoramas/               # Perfil DORAMAS
├── CatalogoPeliculas/             # Perfil PELICULAS
└── CatalogoSeries/                # Perfil SERIES
```

> **¿Por qué `CatalogCore` se monta como `srcDir` y no como `implementation(project(":CatalogCore"))`?**
> Porque `CompileDexTask` en `com.github.recloudstream:gradle` únicamente empaqueta el directorio de salida de `compileDebugKotlin` de cada módulo. Al montarlo como `srcDir` compartido, cada `.cs3` queda 100% autónomo sin duplicar código fuente y sin riesgo de `NoClassDefFoundError` en tiempo de ejecución.

## Los 4 catálogos incluidos

| Módulo | `catalogId` | Fuente | Reglas clave |
| --- | --- | --- | --- |
| `CatalogoAnime` | `catalog_anime` | AniList GraphQL (`https://graphql.anilist.co`) | En emisión / Temporada actual, Tendencias, Populares, Mejor valorados, Películas de anime y géneros. Usuario público opcional (`Viendo` / `Planificando`) sin reflexión ni tokens internos. Búsqueda delegada probando romaji, inglés y japonés, adjuntando `AniList ID` (y `MAL ID`). |
| `CatalogoDoramas` | `catalog_doramas` | TMDB `/discover/tv` (`es-MX` + fallback `en-US`) | Excluye animación (`without_genres=16`). Ejecuta consultas **separadas** para `with_original_language` en `ko`, `ja`, `zh` y `th`, fusiona, deduplica por `id` y ordena según la sección. |
| `CatalogoPeliculas` | `catalog_peliculas` | TMDB `/discover/movie` (`es-MX` + fallback `en-US`) | Excluye animación (`without_genres=16`) por defecto, con interruptor opcional en ajustes para incluir animación occidental (excluye `ja`). Géneros reales desde `/genre/movie/list`. |
| `CatalogoSeries` | `catalog_series` | TMDB `/discover/tv` (`es-MX` + fallback `en-US`) | Excluye animación (`without_genres=16`) y filtra en cliente `original_language` en `ko`, `ja`, `zh` o `th` para no mezclar doramas. Géneros reales desde `/genre/tv/list`. |

## Clasificación de proveedores en 3 capas y aislamiento

1. **Capa 1 (`supportedTypes`)**: inspecciona `APIHolder.allProviders` y mapea `MainAPI.supportedTypes` contra los valores reales de `TvType` del SDK (`Movie`, `AnimeMovie`, `TvSeries`, `Cartoon`, `Anime`, `OVA`, `Torrent`, `Documentary`, `AsianDrama`, `Live`, `NSFW`, `Others`, `Music`, `AudioBook`, `CustomMedia`, `Audio`, `Podcast`, `Video`).
2. **Capa 2 (alias editables)**: lista de respaldo normalizada por catálogo (ej. `MonoChinos`, `AnimeAV`, `AnimeAV1`, `Animejara`, `DoramasFlix`, `DoramasYT`, `AllCalidad`, `Cinecalidad`, `CineHdPlus`), editable desde el diálogo de ajustes.
3. **Capa 3 (diálogo "Fuentes permitidas")**: buscador en vivo, botones **Permitir todos**, **Bloquear todos**, **Por defecto** y casillas por proveedor mostrando tipos y motivo de coincidencia.

**Aislamiento estricto**:
- En la primera ejecución se crea una **lista blanca** basada únicamente en las capas 1 y 2 (nunca se activan todos los proveedores instalados por defecto).
- Todo se guarda en `SharedPreferences` separado por catálogo (`catalog_core_<catalogId>`). Desmarcar un proveedor en un catálogo nunca bloquea ese proveedor en los demás.
- No se accede por reflexión a `AccountManager` ni a almacenes internos de credenciales/tokens de la app huésped.

## Configuración de publicación (`repo.json` y GitHub Actions)

1. Reemplaza `TU_USUARIO/TU_REPO` en `repo.json` por tu repositorio de GitHub:
   ```json
   {
     "name": "Catálogos CloudStream",
     "pluginLists": [
       "https://raw.githubusercontent.com/TU_USUARIO/TU_REPO/builds/plugins.json"
     ]
   }
   ```
2. En GitHub, asegúrate de permitir escritura a Actions (`Settings → Actions → General → Read and write permissions`).
3. **(Opcional para TMDB)** Cada usuario puede introducir su propia clave gratuita de TMDB (v3 API Key o v4 Read Access Token) desde los ajustes de `Catálogo Doramas`, `Catálogo Películas` y `Catálogo Series`. Si deseas incluir una clave por defecto al compilar sin subirla al código fuente, añade el secreto `TMDB_API_KEY` en GitHub Actions o pásala por `-PTMDB_API_KEY=...` en local.
4. Al hacer push a `main` o `master`, `.github/workflows/build.yml` ejecuta `./gradlew make makePluginsJson` y publica los `.cs3` y `plugins.json` en la rama `builds`.

## Compilación local

```powershell
# Windows (PowerShell)
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat make makePluginsJson
```

```bash
# Linux / macOS
./gradlew make makePluginsJson
```

Los artefactos generados quedan en:
- `CatalogoAnime/build/CatalogoAnime.cs3`
- `CatalogoDoramas/build/CatalogoDoramas.cs3`
- `CatalogoPeliculas/build/CatalogoPeliculas.cs3`
- `CatalogoSeries/build/CatalogoSeries.cs3`
- `build/plugins.json`

## Cómo añadir un 5.º catálogo (ej. `Donghuas` o `Animación`)

Gracias a `CatalogCore`, añadir otro catálogo no requiere duplicar código de paginación, caché, ajustes ni delegación:

1. **Añade un perfil en `CatalogCore/src/main/kotlin/com/catalogos/core/DefaultCatalogProfiles.kt`**:
   ```kotlin
   val DONGHUAS = CatalogProfile(
       catalogId = "catalog_donghuas",
       displayName = "Catálogo Donghuas",
       description = "Catálogo de animación china (donghua) vía AniList.",
       mainUrl = "catalog://catalog_donghuas",
       sourceKind = CatalogSourceKind.ANILIST,
       providerSupportedTypes = setOf(TvType.Anime, TvType.OVA),
       defaultAllowedTypes = setOf(TvType.Anime, TvType.OVA),
       defaultAliases = listOf("MundoDonghua", "DonghuaStream", "MonoChinos"),
       staticSections = listOf(
           CatalogSectionDef("En emisión", "AIRING"),
           CatalogSectionDef("Tendencias", "TRENDING"),
           CatalogSectionDef("Populares", "POPULAR")
       )
   )
   ```
   *(Para un catálogo de `Animación` occidental vía TMDB, usa `sourceKind = CatalogSourceKind.TMDB_MOVIE` o `TMDB_TV_GENERAL`, `excludeTmdbAnimationByDefault = false` y `defaultAllowedTypes = setOf(TvType.Cartoon)`).*
2. **Crea el módulo `CatalogoDonghuas/build.gradle.kts`** (metadatos del `.cs3`):
   ```kotlin
   version = 1
   cloudstream {
       description = "Catálogo temático de donghuas."
       authors = listOf("CatalogosCloudStream")
       status = 1
       tvTypes = listOf("Anime", "OVA")
       requiresResources = false
       language = "es"
   }
   ```
3. **Crea `CatalogoDonghuas/src/main/kotlin/com/catalogos/donghuas/CatalogoDonghuasPlugin.kt`**:
   ```kotlin
   @CloudstreamPlugin
   class CatalogoDonghuasPlugin : Plugin() {
       override fun load(context: Context) {
           val provider = BaseCatalogProvider(profile = DefaultCatalogProfiles.DONGHUAS)
           registerMainAPI(provider)
           openSettings = { ctx -> CatalogSettingsDialog.show(ctx, provider) }
       }
   }
   ```
4. `settings.gradle.kts` detecta automáticamente la nueva carpeta al ejecutar `./gradlew make makePluginsJson`.
