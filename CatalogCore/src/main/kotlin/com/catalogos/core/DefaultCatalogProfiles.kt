package com.catalogos.core

import com.lagradost.cloudstream3.TvType

/**
 * Perfiles declarativos de los 4 catálogos temáticos incluidos en el repositorio.
 *
 * Para añadir un 5.º catálogo (por ejemplo `Donghuas` o `Animación`):
 * 1. Añade un nuevo `val` [CatalogProfile] aquí (o directamente en el nuevo módulo).
 * 2. Crea la carpeta del módulo con `build.gradle.kts` y un `*Plugin.kt` de ~20 líneas.
 * `settings.gradle.kts` lo detectará automáticamente.
 */
object DefaultCatalogProfiles {

    private val generalProviders = listOf(
        "Kimera", "FlixLatam", "GnulaHD", "CineHdPlus", "Cuevana",
        "EntrePeliculasYSeries", "Pelispedia", "PelisPlusHD", "SeriesMetro"
    )

    val ANIME = CatalogProfile(
        catalogId = "catalog_anime",
        displayName = "Catálogo Anime",
        description = "Catálogo de anime alimentado por AniList GraphQL. Delega búsqueda y reproducción a tus proveedores de anime permitidos.",
        lang = "es",
        mainUrl = "https://anilist.co",
        sourceKind = CatalogSourceKind.ANILIST,
        providerSupportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA),
        defaultAliases = listOf("AnimeAv1"),
        staticSections = listOf(
            CatalogSectionDef("En emisión / Temporada actual", "AIRING"),
            CatalogSectionDef("Tendencias", "TRENDING"),
            CatalogSectionDef("Populares", "POPULAR"),
            CatalogSectionDef("Mejor valorados", "TOP_RATED"),
            CatalogSectionDef("Películas de anime", "MOVIES")
        ),
        loadDynamicGenres = true,
        maxDynamicGenres = 10,
        supportsAniListUsername = true,
        requiresTmdbKey = false
    )

    val DORAMAS = CatalogProfile(
        catalogId = "catalog_doramas",
        displayName = "Catálogo Doramas",
        description = "Catálogo de dramas asiáticos (ko, ja, zh, th) desde TMDB sin animación. Delega reproducción a tus proveedores permitidos.",
        lang = "es",
        mainUrl = "https://www.themoviedb.org",
        sourceKind = CatalogSourceKind.TMDB_TV_ASIAN,
        providerSupportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries),
        defaultAliases = generalProviders + listOf("DoramasLatinoX", "DoramasYT"),
        staticSections = listOf(
            CatalogSectionDef("Tendencias", "trending"),
            CatalogSectionDef("Populares", "popular"),
            CatalogSectionDef("Mejor valorados", "top_rated"),
            CatalogSectionDef("En emisión", "on_the_air")
        ),
        loadDynamicGenres = true,
        maxDynamicGenres = 10,
        separateOriginalLanguages = listOf("ko", "ja", "zh", "th"),
        defaultEnabledOriginalLanguages = listOf("ko"),
        allowAsianCountryFilters = true,
        defaultMinPopularity = 5.0,
        defaultMinVoteCount = 5,
        excludeTmdbAnimationByDefault = true,
        requiresTmdbKey = true
    )

    val PELICULAS = CatalogProfile(
        catalogId = "catalog_peliculas",
        displayName = "Catálogo Películas",
        description = "Catálogo de películas desde TMDB (sin animación por defecto). Delega búsqueda y reproducción a tus proveedores permitidos.",
        lang = "es",
        mainUrl = "https://www.themoviedb.org",
        sourceKind = CatalogSourceKind.TMDB_MOVIE,
        providerSupportedTypes = setOf(TvType.Movie),
        defaultAliases = generalProviders,
        staticSections = listOf(
            CatalogSectionDef("Tendencias", "trending"),
            CatalogSectionDef("Populares", "popular"),
            CatalogSectionDef("Mejor valoradas", "top_rated"),
            CatalogSectionDef("En cartelera / Estrenos", "now_playing")
        ),
        loadDynamicGenres = true,
        maxDynamicGenres = 10,
        excludeTmdbAnimationByDefault = true,
        allowWesternAnimationToggle = true,
        requiresTmdbKey = true
    )

    val SERIES = CatalogProfile(
        catalogId = "catalog_series",
        displayName = "Catálogo Series",
        description = "Catálogo de series desde TMDB (sin animación ni idiomas asiáticos de doramas). Delega búsqueda y reproducción a tus proveedores permitidos.",
        lang = "es",
        mainUrl = "https://www.themoviedb.org",
        sourceKind = CatalogSourceKind.TMDB_TV_GENERAL,
        providerSupportedTypes = setOf(TvType.TvSeries),
        defaultAliases = generalProviders,
        staticSections = listOf(
            CatalogSectionDef("Tendencias", "trending"),
            CatalogSectionDef("Populares", "popular"),
            CatalogSectionDef("Mejor valoradas", "top_rated"),
            CatalogSectionDef("En emisión", "on_the_air")
        ),
        loadDynamicGenres = true,
        maxDynamicGenres = 10,
        excludedOriginalLanguages = setOf("ko", "ja", "zh", "th"),
        excludeTmdbAnimationByDefault = true,
        requiresTmdbKey = true
    )
}
