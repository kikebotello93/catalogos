package com.catalogos.core

import com.lagradost.cloudstream3.TvType

/**
 * Origen de metadatos que alimenta cada catálogo.
 */
enum class CatalogSourceKind {
    ANILIST,
    TMDB_MOVIE,
    TMDB_TV_ASIAN,
    TMDB_TV_GENERAL
}

/**
 * Definición declarativa de una sección de portada.
 *
 * Para catálogos AniList, [queryKey] identifica el preset (ej. "AIRING", "TRENDING", "GENRE:Action").
 * Para catálogos TMDB, [queryKey] usa el formato:
 * - "trending" | "popular" | "top_rated" | "now_playing" | "on_the_air"
 * - "genre:<id>" (cargado dinámicamente desde /genre/{movie|tv}/list cuando [isDynamicGenre] es true)
 */
data class CatalogSectionDef(
    val title: String,
    val queryKey: String,
    val horizontalImages: Boolean = false
)

/**
 * Perfil declarativo completo para un catálogo temático.
 * Añadir un 5.º catálogo (ej. Donghuas o Animación) consiste únicamente en definir un nuevo
 * [CatalogProfile] y registrarlo desde un módulo de extensión mínimo.
 */
data class CatalogProfile(
    val catalogId: String,
    val displayName: String,
    val description: String,
    val lang: String = "es",
    val mainUrl: String,
    val sourceKind: CatalogSourceKind,
    val providerSupportedTypes: Set<TvType>,
    /** Capa 1: tipos aceptados en proveedores externos. */
    val defaultAllowedTypes: Set<TvType>,
    /** Capa 1: tipos que excluyen un proveedor si TODOS sus tipos pertenecen a este conjunto. */
    val excludeOnlyIfAllInTypes: Set<TvType> = emptySet(),
    /** Capa 2: lista de alias por defecto (editable por el usuario por catálogo). */
    val defaultAliases: List<String>,
    /** Secciones estáticas iniciales del catálogo. */
    val staticSections: List<CatalogSectionDef>,
    /** Carga géneros reales de la API y los añade como secciones. */
    val loadDynamicGenres: Boolean = true,
    /** Límite de géneros dinámicos para mantener la portada ágil. */
    val maxDynamicGenres: Int = 10,
    /** Idiomas originales (ISO 639-1) para consultas separadas (TMDB Doramas). */
    val separateOriginalLanguages: List<String> = emptyList(),
    /** Idiomas originales habilitados por defecto (ej. solo ["ko"] en Doramas). */
    val defaultEnabledOriginalLanguages: List<String> = separateOriginalLanguages,
    /** Permite activar/desactivar países asiáticos (ko, zh, ja, th) en ajustes. */
    val allowAsianCountryFilters: Boolean = false,
    /** Popularidad mínima de TMDB para filtrar títulos sin distribución latina. */
    val defaultMinPopularity: Double = 0.0,
    /** Votos mínimos de TMDB en discover (excepto top_rated que usa su propio umbral). */
    val defaultMinVoteCount: Int = 0,
    /** Idiomas originales excluidos en cliente (TMDB Series). */
    val excludedOriginalLanguages: Set<String> = emptySet(),
    /** Excluir género TMDB 16 (Animación) por defecto. */
    val excludeTmdbAnimationByDefault: Boolean = false,
    /** Permite al usuario activar animación occidental en ajustes (Películas). */
    val allowWesternAnimationToggle: Boolean = false,
    /** Habilita el campo de usuario público de AniList (sin reflexión ni tokens). */
    val supportsAniListUsername: Boolean = false,
    /** Habilita el campo de API Key / Read Access Token de TMDB. */
    val requiresTmdbKey: Boolean = false,
    /** Idioma preferido para TMDB (con fallback automático a en-US). */
    val defaultTmdbLanguage: String = "es-MX",
    /** Idioma de respaldo para TMDB cuando faltan sinopsis/títulos. */
    val fallbackTmdbLanguage: String = "en-US",
    /** Tamaño de página por sección. */
    val pageSize: Int = 20,
    /** Duración de caché en milisegundos (por defecto 15 minutos). */
    val cacheTtlMs: Long = 15L * 60L * 1000L
)
