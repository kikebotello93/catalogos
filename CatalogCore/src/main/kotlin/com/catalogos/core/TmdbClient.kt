package com.catalogos.core

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TmdbCredential(val value: String, val isBearer: Boolean)

/**
 * Cliente REST para TMDB v3 (`https://api.themoviedb.org/3`).
 *
 * - Soporta tanto API Key v3 (`?api_key=`) como Read Access Token v4 (`Authorization: Bearer`).
 * - Usa `es-MX` por defecto con fallback automático a `en-US` cuando faltan metadatos.
 * - Para Doramas (`TMDB_TV_ASIAN`), realiza consultas separadas por `with_original_language`
 *   (`ko`, `ja`, `zh`, `th`), excluye Animación (`without_genres=16`), fusiona, deduplica por `id`
 *   y ordena según la sección.
 * - Para Series (`TMDB_TV_GENERAL`), excluye Animación (`without_genres=16`) y filtra en cliente
 *   los resultados con `original_language` en `ko`, `ja`, `zh` o `th`.
 */
class TmdbClient(
    private val mapper: ObjectMapper,
    private val cache: CatalogCache,
    private val cacheTtlMs: Long
) {
    suspend fun getGenres(
        isMovie: Boolean,
        apiKey: TmdbCredential,
        preferredLang: String,
        fallbackLang: String,
        excludeAnimation: Boolean
    ): List<CatalogGenre> {
        if (apiKey.value.isBlank()) return emptyList()
        val mediaType = if (isMovie) "movie" else "tv"
        val key = "tmdb:genres:$mediaType:$preferredLang:$excludeAnimation"
        return cache.getOrLoad(key, cacheTtlMs * 8) {
            val path = "/genre/$mediaType/list"
            val root = getJson(path, mapOf("language" to preferredLang), apiKey)
                ?: getJson(path, mapOf("language" to fallbackLang), apiKey)
                ?: return@getOrLoad null
            val arr = root.path("genres")
            if (!arr.isArray) return@getOrLoad null
            arr.mapNotNull { node ->
                val id = node.path("id").asInt(0)
                val name = node.path("name").asText("").trim()
                when {
                    id <= 0 || name.isEmpty() -> null
                    excludeAnimation && id == TMDB_ANIMATION_GENRE_ID -> null
                    else -> CatalogGenre(id = id.toString(), name = name)
                }
            }
        } ?: emptyList()
    }

    suspend fun getSectionPage(
        profile: CatalogProfile,
        queryKey: String,
        page: Int,
        apiKey: TmdbCredential,
        preferredLang: String,
        includeWesternAnimation: Boolean,
        enabledLanguages: List<String> = profile.defaultEnabledOriginalLanguages,
        minPopularity: Double = profile.defaultMinPopularity
    ): CatalogPage {
        if (apiKey.value.isBlank()) return CatalogPage(emptyList(), false)
        val langKey = enabledLanguages.sorted().joinToString(",")
        val cacheKey = "tmdb:section:${profile.catalogId}:$queryKey:$page:$preferredLang:$includeWesternAnimation:$langKey:$minPopularity"
        return cache.getOrLoad(cacheKey, cacheTtlMs) {
            val isMovie = profile.sourceKind == CatalogSourceKind.TMDB_MOVIE
            val excludeAnimation = profile.excludeTmdbAnimationByDefault && !includeWesternAnimation
            val genreId = queryKey.takeIf { it.startsWith("genre:") }?.removePrefix("genre:")

            if (profile.sourceKind == CatalogSourceKind.TMDB_TV_ASIAN) {
                fetchMultiLanguageAsianTv(
                    profile = profile,
                    queryKey = queryKey,
                    genreId = genreId,
                    page = page,
                    apiKey = apiKey,
                    preferredLang = preferredLang,
                    excludeAnimation = excludeAnimation,
                    enabledLanguages = enabledLanguages,
                    minPopularity = minPopularity
                )
            } else {
                val pageResult = fetchSingleDiscoverOrSpecial(
                    isMovie = isMovie,
                    queryKey = queryKey,
                    genreId = genreId,
                    page = page,
                    apiKey = apiKey,
                    preferredLang = preferredLang,
                    fallbackLang = profile.fallbackTmdbLanguage,
                    excludeAnimation = excludeAnimation,
                    originalLanguage = null,
                    minVoteCount = profile.defaultMinVoteCount
                )
                val filtered = pageResult.items.filter { item ->
                    val origLang = item.originalLanguage?.lowercase(Locale.ROOT)
                    if (profile.excludedOriginalLanguages.isNotEmpty() &&
                        origLang != null &&
                        profile.excludedOriginalLanguages.contains(origLang)
                    ) {
                        return@filter false
                    }
                    // Si el usuario activó animación occidental en Películas, aún filtramos anime japonés.
                    if (includeWesternAnimation && origLang == "ja") {
                        return@filter false
                    }
                    true
                }
                CatalogPage(items = filtered, hasNext = pageResult.hasNext)
            }
        } ?: CatalogPage(emptyList(), false)
    }

    suspend fun search(
        profile: CatalogProfile,
        queryText: String,
        page: Int,
        apiKey: TmdbCredential,
        preferredLang: String,
        includeWesternAnimation: Boolean,
        enabledLanguages: List<String> = profile.defaultEnabledOriginalLanguages
    ): CatalogPage {
        val clean = TitleMatcher.cleanQuery(queryText)
        if (clean.isEmpty() || apiKey.value.isBlank()) return CatalogPage(emptyList(), false)
        val allowedAsianLangs = if (profile.sourceKind == CatalogSourceKind.TMDB_TV_ASIAN) {
            CatalogOrigins.selected(enabledLanguages)
        } else emptySet()
        val cacheKey = "tmdb:search:${profile.catalogId}:${clean.lowercase(Locale.ROOT)}:$page:$preferredLang:${allowedAsianLangs.sorted().joinToString(",")}"
        return cache.getOrLoad(cacheKey, cacheTtlMs) {
            val isMovie = profile.sourceKind == CatalogSourceKind.TMDB_MOVIE
            val path = if (isMovie) "/search/movie" else "/search/tv"
            val root = getJson(
                path,
                mapOf(
                    "query" to clean,
                    "page" to page.toString(),
                    "language" to preferredLang,
                    "include_adult" to "false"
                ),
                apiKey
            ) ?: return@getOrLoad null

            val totalPages = root.path("total_pages").asInt(1)
            val excludeAnimation = profile.excludeTmdbAnimationByDefault && !includeWesternAnimation
            val results = root.path("results")
            val items = if (!results.isArray) emptyList() else results.mapNotNull { node ->
                if (excludeAnimation && hasGenreId(node, TMDB_ANIMATION_GENRE_ID)) return@mapNotNull null
                val origLang = node.path("original_language").asText("").lowercase(Locale.ROOT)
                when (profile.sourceKind) {
                    CatalogSourceKind.TMDB_TV_ASIAN -> {
                        if (!CatalogOrigins.acceptsDrama(node, allowedAsianLangs)) return@mapNotNull null
                    }
                    CatalogSourceKind.TMDB_TV_GENERAL -> {
                        if (origLang in profile.excludedOriginalLanguages) return@mapNotNull null
                    }
                    CatalogSourceKind.TMDB_MOVIE -> {
                        if (includeWesternAnimation && origLang == "ja") return@mapNotNull null
                    }
                    CatalogSourceKind.ANILIST -> Unit
                }
                parseItem(node, isMovie, profile.providerSupportedTypes.firstOrNull() ?: TvType.Movie)
            }
            CatalogPage(items = items, hasNext = page < totalPages)
        } ?: CatalogPage(emptyList(), false)
    }

    suspend fun getDetail(
        profile: CatalogProfile,
        tmdbId: String,
        apiKey: TmdbCredential,
        preferredLang: String,
        enabledLanguages: List<String> = profile.defaultEnabledOriginalLanguages
    ): CatalogDetail? {
        val cleanId = ProviderClassifier.extractNumericId(tmdbId) ?: return null
        if (apiKey.value.isBlank()) return null
        val isMovie = profile.sourceKind == CatalogSourceKind.TMDB_MOVIE
        val selectedLanguages = if (profile.sourceKind == CatalogSourceKind.TMDB_TV_ASIAN) {
            CatalogOrigins.selected(enabledLanguages)
        } else null
        val cacheKey = "tmdb:detail:${profile.catalogId}:$cleanId:$preferredLang:${selectedLanguages?.sorted()}"
        return cache.getOrLoad(cacheKey, cacheTtlMs) {
            val mediaPath = if (isMovie) "/movie/$cleanId" else "/tv/$cleanId"
            val params = mapOf(
                "language" to preferredLang,
                "append_to_response" to "credits,videos,external_ids,recommendations,alternative_titles"
            )
            val primary = getJson(mediaPath, params, apiKey) ?: return@getOrLoad null
            if (selectedLanguages != null && !CatalogOrigins.acceptsDrama(primary, selectedLanguages)) return@getOrLoad null
            // Siempre solicitamos en-US cuando el idioma preferido es otro para obtener englishTitle
            // y poder buscar también por título en inglés en proveedores (ej. Kimera).
            val fallback = if (!preferredLang.equals(profile.fallbackTmdbLanguage, ignoreCase = true)) {
                getJson(
                    mediaPath,
                    mapOf(
                        "language" to profile.fallbackTmdbLanguage,
                        "append_to_response" to "videos,external_ids"
                    ),
                    apiKey
                )
            } else {
                null
            }

            val episodes = if (isMovie) {
                emptyList()
            } else {
                fetchTvEpisodes(cleanId, primary, apiKey, preferredLang, profile.fallbackTmdbLanguage)
            }

            parseDetail(primary, fallback, isMovie, profile, episodes, selectedLanguages)
        }
    }

    private suspend fun fetchMultiLanguageAsianTv(
        profile: CatalogProfile,
        queryKey: String,
        genreId: String?,
        page: Int,
        apiKey: TmdbCredential,
        preferredLang: String,
        excludeAnimation: Boolean,
        enabledLanguages: List<String>,
        minPopularity: Double
    ): CatalogPage {
        val languages = CatalogOrigins.selected(enabledLanguages)

        // Realiza consultas SEPARADAS por idioma original (sin operador '|'), fusiona y deduplica por id.
        val perLangPages = coroutineScope {
            languages.map { langCode ->
                async {
                    fetchDiscoverPage(
                        isMovie = false,
                        queryKey = queryKey,
                        genreId = genreId,
                        page = page,
                        apiKey = apiKey,
                        preferredLang = preferredLang,
                        excludeAnimation = excludeAnimation,
                        originalLanguage = langCode,
                        selectedLanguages = languages,
                        minVoteCount = profile.defaultMinVoteCount
                    )
                }
            }.awaitAll()
        }

        val deduped = LinkedHashMap<String, CatalogItem>()
        for (langPage in perLangPages) {
            for (item in langPage.items) {
                deduped.putIfAbsent(item.id, item)
            }
        }

        val filtered = if (minPopularity > 0.0) {
            val popularEnough = deduped.values.filter { it.popularity >= minPopularity }
            if (popularEnough.isNotEmpty()) popularEnough else deduped.values.toList()
        } else {
            deduped.values.toList()
        }

        val sorted = when (queryKey) {
            "top_rated" -> filtered.sortedWith(
                compareByDescending<CatalogItem> { it.voteAverage }
                    .thenByDescending { it.popularity }
            )
            "on_the_air", "now_playing" -> filtered.sortedWith(
                compareByDescending<CatalogItem> { it.releaseDate.orEmpty() }
                    .thenByDescending { it.popularity }
            )
            else -> filtered.sortedByDescending { it.popularity }
        }

        val hasNext = perLangPages.any { it.hasNext }
        return CatalogPage(items = sorted, hasNext = hasNext)
    }

    private suspend fun fetchSingleDiscoverOrSpecial(
        isMovie: Boolean,
        queryKey: String,
        genreId: String?,
        page: Int,
        apiKey: TmdbCredential,
        preferredLang: String,
        fallbackLang: String,
        excludeAnimation: Boolean,
        originalLanguage: String?,
        minVoteCount: Int = 0
    ): CatalogPage {
        val result = when {
            queryKey == "trending" && genreId == null -> {
                val mediaType = if (isMovie) "movie" else "tv"
                val root = getJson(
                    "/trending/$mediaType/week",
                    mapOf("language" to preferredLang, "page" to page.toString()),
                    apiKey
                ) ?: getJson(
                    "/trending/$mediaType/week",
                    mapOf("language" to fallbackLang, "page" to page.toString()),
                    apiKey
                ) ?: return CatalogPage(emptyList(), false)

                val totalPages = root.path("total_pages").asInt(1)
                val items = root.path("results").let { arr ->
                    if (!arr.isArray) emptyList()
                    else arr.mapNotNull { node ->
                        if (excludeAnimation && hasGenreId(node, TMDB_ANIMATION_GENRE_ID)) null
                        else parseItem(node, isMovie, if (isMovie) TvType.Movie else TvType.TvSeries)
                    }
                }
                CatalogPage(items = items, hasNext = page < totalPages)
            }
            else -> fetchDiscoverPage(
                isMovie = isMovie,
                queryKey = queryKey,
                genreId = genreId,
                page = page,
                apiKey = apiKey,
                preferredLang = preferredLang,
                excludeAnimation = excludeAnimation,
                originalLanguage = originalLanguage,
                minVoteCount = minVoteCount
            )
        }
        return result
    }

    private suspend fun fetchDiscoverPage(
        isMovie: Boolean,
        queryKey: String,
        genreId: String?,
        page: Int,
        apiKey: TmdbCredential,
        preferredLang: String,
        excludeAnimation: Boolean,
        originalLanguage: String?,
        minVoteCount: Int = 0,
        selectedLanguages: Set<String> = emptySet()
    ): CatalogPage {
        val path = if (isMovie) "/discover/movie" else "/discover/tv"
        val today = todayIso()
        val params = linkedMapOf(
            "language" to preferredLang,
            "page" to page.toString(),
            "include_adult" to "false"
        )
        if (excludeAnimation) {
            params["without_genres"] = TMDB_ANIMATION_GENRE_ID.toString()
        }
        if (!genreId.isNullOrBlank()) {
            params["with_genres"] = genreId
        }
        if (!originalLanguage.isNullOrBlank()) {
            params["with_original_language"] = originalLanguage
            params["with_origin_country"] = CatalogOrigins.countries.getValue(originalLanguage)
        }

        when (queryKey) {
            "top_rated" -> {
                params["sort_by"] = "vote_average.desc"
                params["vote_count.gte"] = if (originalLanguage != null) "40" else "200"
            }
            "now_playing" -> {
                params["sort_by"] = "primary_release_date.desc"
                params["primary_release_date.lte"] = today
                params["primary_release_date.gte"] = daysAgoIso(90)
                if (minVoteCount > 0) params["vote_count.gte"] = minVoteCount.toString()
            }
            "on_the_air" -> {
                params["sort_by"] = "popularity.desc"
                params["air_date.gte"] = daysAgoIso(14)
                params["air_date.lte"] = daysAgoIso(-14)
                if (minVoteCount > 0) params["vote_count.gte"] = minVoteCount.toString()
            }
            "trending" -> {
                params["sort_by"] = "popularity.desc"
                if (isMovie) {
                    params["primary_release_date.gte"] = daysAgoIso(180)
                    params["primary_release_date.lte"] = today
                } else {
                    params["first_air_date.gte"] = daysAgoIso(365)
                }
                if (minVoteCount > 0) params["vote_count.gte"] = minVoteCount.toString()
            }
            else -> {
                params["sort_by"] = "popularity.desc"
                if (minVoteCount > 0) params["vote_count.gte"] = minVoteCount.toString()
            }
        }

        val root = getJson(path, params, apiKey) ?: return CatalogPage(emptyList(), false)
        val totalPages = root.path("total_pages").asInt(1)
        val tvType = when {
            isMovie -> TvType.Movie
            originalLanguage != null -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        val items = root.path("results").let { arr ->
            if (!arr.isArray) emptyList()
            else arr.mapNotNull {
                if (originalLanguage != null && !CatalogOrigins.acceptsDrama(it, selectedLanguages)) null
                else parseItem(it, isMovie, tvType)
            }
        }
        return CatalogPage(items = items, hasNext = page < totalPages)
    }

    private suspend fun fetchTvEpisodes(
        tmdbId: String,
        tvNode: JsonNode,
        apiKey: TmdbCredential,
        preferredLang: String,
        fallbackLang: String
    ): List<CatalogEpisode> {
        val seasonsNode = tvNode.path("seasons")
        if (!seasonsNode.isArray) {
            return listOf(CatalogEpisode(number = 1, season = 1, title = "Episodio 1"))
        }

        val validSeasons = seasonsNode
            .filter { it.path("season_number").asInt(0) > 0 && it.path("episode_count").asInt(0) > 0 }
            .sortedBy { it.path("season_number").asInt(0) }
            .take(MAX_SEASONS_TO_FETCH)

        if (validSeasons.isEmpty()) {
            return listOf(CatalogEpisode(number = 1, season = 1, title = "Episodio 1"))
        }

        val allEpisodes = mutableListOf<CatalogEpisode>()
        val fetchedSeasons = coroutineScope {
            validSeasons.map { seasonObj ->
                val seasonNum = seasonObj.path("season_number").asInt(1)
                val declaredCount = seasonObj.path("episode_count").asInt(0)
                async {
                    val data = getJson(
                        "/tv/$tmdbId/season/$seasonNum",
                        mapOf("language" to preferredLang),
                        apiKey
                    ) ?: getJson(
                        "/tv/$tmdbId/season/$seasonNum",
                        mapOf("language" to fallbackLang),
                        apiKey
                    )
                    Triple(seasonNum, declaredCount, data)
                }
            }.awaitAll()
        }

        for ((seasonNum, declaredCount, seasonJson) in fetchedSeasons) {
            val eps = seasonJson?.path("episodes")
            if (eps != null && eps.isArray && eps.size() > 0) {
                for (epNode in eps) {
                    val epNum = epNode.path("episode_number").asInt(0)
                    if (epNum <= 0) continue
                    val still = epNode.path("still_path").asTextNull()?.let { "$IMG_W500$it" }
                    allEpisodes.add(
                        CatalogEpisode(
                            number = epNum,
                            season = seasonNum,
                            title = epNode.path("name").asTextNull() ?: "Episodio $epNum",
                            overview = epNode.path("overview").asTextNull(),
                            posterUrl = still,
                            airDateUnixSec = parseIsoDateSec(epNode.path("air_date").asTextNull()),
                            runtimeMinutes = epNode.path("runtime").asInt(0).takeIf { it > 0 }
                        )
                    )
                }
            } else {
                val safeCount = declaredCount.coerceAtMost(MAX_FALLBACK_EPISODES_PER_SEASON)
                for (epNum in 1..safeCount) {
                    allEpisodes.add(
                        CatalogEpisode(
                            number = epNum,
                            season = seasonNum,
                            title = "Episodio $epNum"
                        )
                    )
                }
            }
        }
        return allEpisodes
    }

    private fun parseItem(node: JsonNode, isMovie: Boolean, tvType: TvType): CatalogItem? {
        val id = node.path("id").asInt(0)
        if (id <= 0) return null
        val title = if (isMovie) {
            node.path("title").asTextNull() ?: node.path("original_title").asTextNull()
        } else {
            node.path("name").asTextNull() ?: node.path("original_name").asTextNull()
        } ?: return null
        val origTitle = if (isMovie) {
            node.path("original_title").asTextNull()
        } else {
            node.path("original_name").asTextNull()
        }
        val dateStr = if (isMovie) {
            node.path("release_date").asTextNull()
        } else {
            node.path("first_air_date").asTextNull()
        }
        val year = dateStr?.take(4)?.toIntOrNull()
        val voteAvg = node.path("vote_average").asDouble(0.0)
        val score100 = if (voteAvg > 0.0) (voteAvg * 10.0).toInt().coerceIn(0, 100) else null
        val poster = node.path("poster_path").asTextNull()?.let { "$IMG_W500$it" }
        val backdrop = node.path("backdrop_path").asTextNull()?.let { "$IMG_W1280$it" } ?: poster

        return CatalogItem(
            id = id.toString(),
            title = title,
            altTitles = listOfNotNull(origTitle).distinct(),
            posterUrl = poster,
            backdropUrl = backdrop,
            year = year,
            score100 = score100,
            isMovie = isMovie,
            tvType = tvType,
            originalLanguage = node.path("original_language").asTextNull(),
            popularity = node.path("popularity").asDouble(0.0),
            voteAverage = voteAvg,
            releaseDate = dateStr
        )
    }

    private fun parseDetail(
        node: JsonNode,
        fallback: JsonNode?,
        isMovie: Boolean,
        profile: CatalogProfile,
        episodes: List<CatalogEpisode>,
        selectedLanguages: Set<String>?
    ): CatalogDetail? {
        val id = node.path("id").asInt(0)
        if (id <= 0) return null
        val title = if (isMovie) {
            node.path("title").asTextNull() ?: node.path("original_title").asTextNull()
        } else {
            node.path("name").asTextNull() ?: node.path("original_name").asTextNull()
        } ?: return null

        val originalTitle = if (isMovie) {
            node.path("original_title").asTextNull()
        } else {
            node.path("original_name").asTextNull()
        }
        val englishTitle = fallback?.let {
            if (isMovie) it.path("title").asTextNull() else it.path("name").asTextNull()
        }
        val plot = node.path("overview").asTextNull()
            ?: fallback?.path("overview").asTextNull()
        val dateStr = if (isMovie) {
            node.path("release_date").asTextNull()
        } else {
            node.path("first_air_date").asTextNull()
        }
        val year = dateStr?.take(4)?.toIntOrNull()
        val voteAvg = node.path("vote_average").asDouble(0.0)
        val score100 = if (voteAvg > 0.0) (voteAvg * 10.0).toInt().coerceIn(0, 100) else null
        val duration = if (isMovie) {
            node.path("runtime").asInt(0).takeIf { it > 0 }
        } else {
            node.path("episode_run_time").firstOrNull()?.asInt(0)?.takeIf { it > 0 }
        }
        val genres = node.path("genres").let { arr ->
            if (!arr.isArray) emptyList()
            else arr.mapNotNull { it.path("name").asTextNull() }
        }

        val trailerUrl = extractYoutubeTrailer(node.path("videos").path("results"))
            ?: extractYoutubeTrailer(fallback?.path("videos")?.path("results"))

        val imdbId = node.path("external_ids").path("imdb_id").asTextNull()
            ?: node.path("imdb_id").asTextNull()
            ?: fallback?.path("external_ids")?.path("imdb_id").asTextNull()

        val actors = node.path("credits").path("cast").let { arr ->
            if (!arr.isArray) emptyList()
            else arr.take(15).mapNotNull { cast ->
                val name = cast.path("name").asTextNull() ?: return@mapNotNull null
                CatalogActor(
                    name = name,
                    role = cast.path("character").asTextNull(),
                    imageUrl = cast.path("profile_path").asTextNull()?.let { "$IMG_W500$it" }
                )
            }
        }

        val tvType = when {
            isMovie -> TvType.Movie
            profile.sourceKind == CatalogSourceKind.TMDB_TV_ASIAN -> TvType.AsianDrama
            else -> TvType.TvSeries
        }

        val recommendations = node.path("recommendations").path("results").let { arr ->
            if (!arr.isArray) emptyList()
            else arr.mapNotNull {
                if (selectedLanguages != null && (!CatalogOrigins.acceptsDrama(it, selectedLanguages) ||
                        hasGenreId(it, TMDB_ANIMATION_GENRE_ID))) null
                else parseItem(it, isMovie, tvType)
            }.take(12)
        }

        val status = node.path("status").asText("")
        val isOngoing = status.equals("Returning Series", ignoreCase = true) ||
            status.equals("In Production", ignoreCase = true)

        val poster = node.path("poster_path").asTextNull()?.let { "$IMG_W500$it" }
        val backdrop = node.path("backdrop_path").asTextNull()?.let { "$IMG_W1280$it" } ?: poster

        val altNode = node.path("alternative_titles").let {
            if (isMovie) it.path("titles") else it.path("results")
        }
        val extraAltTitles = if (altNode.isArray) {
            altNode.mapNotNull { entry ->
                val iso = entry.path("iso_3166_1").asText("").uppercase(Locale.ROOT)
                if (iso in ALT_TITLE_REGIONS) entry.path("title").asTextNull() else null
            }
        } else {
            emptyList()
        }
        val allAltTitles = (listOfNotNull(englishTitle, originalTitle) + extraAltTitles)
            .filter { !it.equals(title, ignoreCase = true) }
            .distinct()

        return CatalogDetail(
            id = id.toString(),
            title = title,
            englishTitle = englishTitle,
            originalTitle = originalTitle,
            altTitles = allAltTitles,
            posterUrl = poster,
            backdropUrl = backdrop,
            year = year,
            plot = plot,
            score100 = score100,
            durationMinutes = duration,
            genres = genres,
            trailerUrl = trailerUrl,
            isMovie = isMovie,
            tvType = tvType,
            isOngoing = isOngoing,
            tmdbId = id.toString(),
            imdbId = imdbId,
            episodes = episodes,
            actors = actors,
            recommendations = recommendations
        )
    }

    private fun extractYoutubeTrailer(results: JsonNode?): String? {
        if (results == null || !results.isArray) return null
        val candidate = results.firstOrNull {
            it.path("site").asText("").equals("YouTube", ignoreCase = true) &&
                it.path("type").asText("").equals("Trailer", ignoreCase = true) &&
                !it.path("key").asTextNull().isNullOrBlank()
        } ?: results.firstOrNull {
            it.path("site").asText("").equals("YouTube", ignoreCase = true) &&
                !it.path("key").asTextNull().isNullOrBlank()
        } ?: return null
        return "https://www.youtube.com/watch?v=${candidate.path("key").asText()}"
    }

    private suspend fun getJson(
        path: String,
        params: Map<String, String>,
        apiKey: TmdbCredential
    ): JsonNode? {
        return try {
            val isBearer = apiKey.isBearer
            val finalParams = linkedMapOf<String, String>()
            finalParams.putAll(params)
            if (!isBearer) {
                finalParams["api_key"] = apiKey.value
            }
            val queryString = finalParams.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val url = "$TMDB_BASE_URL$path?$queryString"
            val headers = if (isBearer) {
                mapOf(
                    "Authorization" to "Bearer ${apiKey.value}",
                    "Accept" to "application/json"
                )
            } else {
                mapOf("Accept" to "application/json")
            }
            val response = app.get(url, headers = headers)
            if (response.code !in 200..299) {
                Log.w(BaseCatalogProvider.TAG, "TMDB HTTP ${response.code} en $path")
                return null
            }
            mapper.readTree(response.text)
        } catch (e: Throwable) {
            Log.e(BaseCatalogProvider.TAG, "TMDB getJson error en $path: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun hasGenreId(node: JsonNode, genreId: Int): Boolean {
        val arr = node.path("genre_ids")
        if (!arr.isArray) return false
        return arr.any { it.asInt(0) == genreId }
    }

    private fun todayIso(): String = daysAgoIso(0)

    private fun daysAgoIso(daysAgo: Int): String {
        val ms = System.currentTimeMillis() - (daysAgo.toLong() * 86_400_000L)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
    }

    private fun parseIsoDateSec(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso)
            parsed?.time?.div(1000L)
        } catch (_: Throwable) {
            null
        }
    }

    private fun JsonNode?.asTextNull(): String? {
        if (this == null || isMissingNode || isNull) return null
        val value = asText("").trim()
        return value.ifEmpty { null }
    }

    companion object {
        private const val TMDB_BASE_URL = "https://api.themoviedb.org/3"
        private const val IMG_W500 = "https://image.tmdb.org/t/p/w500"
        private const val IMG_W1280 = "https://image.tmdb.org/t/p/w1280"
        private const val TMDB_ANIMATION_GENRE_ID = 16
        private const val MAX_SEASONS_TO_FETCH = 12
        private const val MAX_FALLBACK_EPISODES_PER_SEASON = 100
        private val ALT_TITLE_REGIONS = setOf("US", "GB", "ES", "MX", "AR", "CO", "CL", "PE", "KR", "JP", "CN", "TW", "TH")
    }
}
