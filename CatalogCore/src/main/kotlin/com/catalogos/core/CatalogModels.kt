package com.catalogos.core

import com.lagradost.cloudstream3.TvType

data class CatalogGenre(
    val id: String,
    val name: String
)

data class CatalogItem(
    val id: String,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val year: Int? = null,
    val score100: Int? = null,
    val isMovie: Boolean = false,
    val tvType: TvType = if (isMovie) TvType.Movie else TvType.TvSeries,
    val originalLanguage: String? = null,
    val popularity: Double = 0.0,
    val voteAverage: Double = 0.0,
    val releaseDate: String? = null
)

data class CatalogPage(
    val items: List<CatalogItem>,
    val hasNext: Boolean
)

data class CatalogEpisode(
    val number: Int,
    val season: Int = 1,
    val title: String? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val airDateUnixSec: Long? = null,
    val runtimeMinutes: Int? = null
)

data class CatalogActor(
    val name: String,
    val role: String? = null,
    val imageUrl: String? = null
)

data class CatalogDetail(
    val id: String,
    val title: String,
    val romajiTitle: String? = null,
    val englishTitle: String? = null,
    val nativeTitle: String? = null,
    val originalTitle: String? = null,
    val altTitles: List<String> = emptyList(),
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val year: Int? = null,
    val plot: String? = null,
    val score100: Int? = null,
    val durationMinutes: Int? = null,
    val genres: List<String> = emptyList(),
    val trailerUrl: String? = null,
    val isMovie: Boolean = false,
    val tvType: TvType = if (isMovie) TvType.Movie else TvType.TvSeries,
    val isOngoing: Boolean = false,
    val anilistId: Int? = null,
    val malId: Int? = null,
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val nextAiringEpisode: Int? = null,
    val nextAiringUnixSec: Long? = null,
    val episodes: List<CatalogEpisode> = emptyList(),
    val actors: List<CatalogActor> = emptyList(),
    val recommendations: List<CatalogItem> = emptyList()
)

data class DelegatedSource(
    val apiName: String,
    val providerKey: String,
    val url: String,
    val title: String,
    val score: Double
)

data class PlaybackPayload(
    val catalogId: String,
    val itemId: String,
    val isMovie: Boolean,
    val season: Int = 1,
    val episode: Int = 1,
    val sources: List<DelegatedSource> = emptyList(),
    val title: String = "",
    val englishTitle: String? = null,
    val romajiTitle: String? = null,
    val originalTitle: String? = null,
    val altTitles: List<String> = emptyList(),
    val year: Int? = null
)
