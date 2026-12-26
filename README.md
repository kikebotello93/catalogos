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
| `CatalogoAnime` | `catalog_anime` | AniList GraphQL (`https://graphql.anilist.co`) | Solo anime de origen japonés (JP), incluidas listas personales y recomendaciones. En emisión / Temporada actual, Tendencias, Populares, Mejor valorados, Películas de anime y géneros. Usuario público opcional (`Viendo` / `Planificando`) sin reflexión ni tokens internos. Búsqueda delegada probando romaji, inglés y japonés, adjuntando `AniList ID` (y `MAL ID`). |
| `CatalogoDoramas` | `catalog_doramas` | TMDB `/discover/tv` (`es-MX` + fallback `en-US`) | Excluye animación (`without_genres=16`). Por defecto exige ko/KR. Cada idioma debe corresponder a su país y todos los países de una coproducción deben estar seleccionados. El filtro también se aplica en búsquedas, fichas y recomendaciones. |
| `CatalogoPeliculas` | `catalog_peliculas` | TMDB `/discover/movie` (`es-MX` + fallback `en-US`) | Excluye animación (`without_genres=16`) por defecto, con interruptor opcional en ajustes para incluir animación occidental (excluye `ja`). Géneros reales desde `/genre/movie/list`. |
| `CatalogoSeries` | `catalog_series` | TMDB `/discover/tv` (`es-MX` + fallback `en-US`) | Excluye animación (`without_genres=16`) y filtra en cliente `original_language` en `ko`, `ja`, `zh` o `th` para no mezclar doramas. Géneros reales desde `/genre/tv/list`. |

## Clasificación de proveedores en 3 capas y aislamiento

1. **Capa 1** muestra los tipos declarados por los proveedores externos instalados. Un tipo compatible por sí solo no activa ninguna fuente.
2. **Capa 2** compara nombres completos de `MainAPI.name` sin distinguir mayúsculas. Anime incluye solo AnimeAv1. Películas y Series comparten Kimera, FlixLatam, GnulaHD, CineHdPlus, Cuevana, EntrePeliculasYSeries, Pelispedia, PelisPlusHD y SeriesMetro. Doramas añade DoramasLatinoX y DoramasYT. Si falta Cuevana y existe Cuevana3, se usa ese nombre exacto.
3. **Capa 3** permite activar o bloquear manualmente cualquier proveedor externo instalado. Cada catálogo guarda sus ajustes en `catalog_core_<catalogId>`. Las selecciones anteriores se conservan. Para sustituirlas por las nuevas listas, pulsa **Por defecto** y **Guardar** en cada catálogo. Esto restaura los nombres y las casillas sin cambiar los países.

En Doramas, **Popularidad mínima en TMDB** vale 5.0 por defecto. Se aplica a las filas de Inicio tras validar el origen. Si la página quedara vacía, se conservan los títulos válidos de los países elegidos. El valor 0 desactiva este umbral.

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

Para un catálogo de donghuas, primero parametriza el filtro JP de AniListClient y CatalogOrigins para permitir CN únicamente en el perfil nuevo.

1. **Añade un perfil en `CatalogCore/src/main/kotlin/com/catalogos/core/DefaultCatalogProfiles.kt`**:
   ```kotlin
   val DONGHUAS = CatalogProfile(
       catalogId = "catalog_donghuas",
       displayName = "Catálogo Donghuas",
       description = "Catálogo de animación china (donghua) vía AniList.",
       mainUrl = "https://anilist.co",
       sourceKind = CatalogSourceKind.ANILIST,
       providerSupportedTypes = setOf(TvType.Anime, TvType.OVA),
       defaultAliases = listOf("MundoDonghua", "DonghuaStream"),
       staticSections = listOf(
           CatalogSectionDef("En emisión", "AIRING"),
           CatalogSectionDef("Tendencias", "TRENDING"),
           CatalogSectionDef("Populares", "POPULAR")
       )
   )
   ```
   *(Para un catálogo de `Animación` occidental vía TMDB, usa `sourceKind = CatalogSourceKind.TMDB_MOVIE` o `TMDB_TV_GENERAL`, `excludeTmdbAnimationByDefault = false`).*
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
