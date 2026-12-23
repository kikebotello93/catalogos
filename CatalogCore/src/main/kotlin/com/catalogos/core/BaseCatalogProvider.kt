package com.catalogos.core

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.NextAiring
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.nio.charset.StandardCharsets

/**
 * Proveedor base reutilizable por los 4 catálogos temáticos (y futuros catálogos).
 *
 * Centraliza:
 * - Paginación y caché por catálogo.
 * - Carga de portada, secciones dinámicas de géneros y filas personales de AniList.
 * - Construcción de fichas de detalle con IDs externos (`AniList`, `MAL`, `TMDB`, `IMDb`).
 * - Delegación estricta de búsqueda y reproducción hacia los proveedores permitidos.
 */
open class BaseCatalogProvider(
    val profile: CatalogProfile,
    val storage: CatalogStorage = CatalogStorage(profile.catalogId),
    private val defaultTmdbKey: String = ""
) : MainAPI() {

    override var mainUrl: String = profile.mainUrl
    override var name: String = profile.displayName
    override var lang: String = profile.lang
    override val hasMainPage: Boolean = true
    override val providerType: ProviderType = ProviderType.MetaProvider
    override val supportedTypes: Set<TvType> = profile.providerSupportedTypes

    private val mapper = jacksonObjectMapper().configure(
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
        false
    )

    val cache: CatalogCache = CatalogCache(defaultTtlMs = profile.cacheTtlMs)
    val classifier: ProviderClassifier = ProviderClassifier(profile, storage)
    private val delegationEngine = DelegationEngine(classifier, cache)
    private val aniListClient = AniListClient(mapper, cache, profile.cacheTtlMs)
    private val tmdbClient = TmdbClient(mapper, cache, profile.cacheTtlMs)

    @Volatile
    private var cachedDynamicSections: List<MainPageData>? = null

    override val mainPage: List<MainPageData>
        get() {
            val base = mutableListOf<MainPageData>()

            if (profile.supportsAniListUsername && storage.getAniListUsername().isNotBlank()) {
                base.add(MainPageData(name = "Viendo (AniList)", data = "USER_CURRENT"))
                base.add(MainPageData(name = "Planificando (AniList)", data = "USER_PLANNING"))
            }

            profile.staticSections.forEach { section ->
                base.add(
                    MainPageData(
                        name = section.title,
                        data = section.queryKey,
                        horizontalImages = section.horizontalImages
                    )
                )
            }

            val dynamic = cachedDynamicSections
            if (!dynamic.isNullOrEmpty()) {
                base.addAll(dynamic)
            }
            return base
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureApiKeyIfNeeded()
        // Intenta poblar géneros reales en la primera carga.
        if (page == 1 && cachedDynamicSections == null && profile.loadDynamicGenres) {
            loadDynamicGenresSilently()
        }

        val pageResult = when (profile.sourceKind) {
            CatalogSourceKind.ANILIST -> aniListClient.getSectionPage(
                queryKey = request.data,
                page = page,
                pageSize = profile.pageSize,
                username = storage.getAniListUsername()
            )
            else -> tmdbClient.getSectionPage(
                profile = profile,
                queryKey = request.data,
                page = page,
                apiKey = resolveTmdbKey(),
                preferredLang = storage.getTmdbLanguage(profile.defaultTmdbLanguage),
                includeWesternAnimation = storage.getIncludeWesternAnimation(),
                enabledLanguages = storage.getEnabledLanguages(profile.defaultEnabledOriginalLanguages),
                minPopularity = storage.getMinPopularity(profile.defaultMinPopularity)
            )
        }

        val validItems = pageResult.items.filter { !it.posterUrl.isNullOrBlank() }
        val responses = (if (validItems.isNotEmpty()) validItems else pageResult.items)
            .map { it.toSearchResponse() }
        return newHomePageResponse(
            HomePageList(
                name = request.name,
                list = responses,
                isHorizontalImages = request.horizontalImages
            ),
            hasNext = pageResult.hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureApiKeyIfNeeded()
        val pageResult = when (profile.sourceKind) {
            CatalogSourceKind.ANILIST -> aniListClient.search(query, page = 1, pageSize = profile.pageSize)
            else -> tmdbClient.search(
                profile = profile,
                queryText = query,
                page = 1,
                apiKey = resolveTmdbKey(),
                preferredLang = storage.getTmdbLanguage(profile.defaultTmdbLanguage),
                includeWesternAnimation = storage.getIncludeWesternAnimation(),
                enabledLanguages = storage.getEnabledLanguages(profile.defaultEnabledOriginalLanguages)
            )
        }
        return pageResult.items.map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        ensureApiKeyIfNeeded()

        val detail = when (profile.sourceKind) {
            CatalogSourceKind.ANILIST -> aniListClient.getDetailFromUrl(url)
            else -> {
                val itemId = ProviderClassifier.extractNumericId(url) ?: return null
                tmdbClient.getDetail(
                    profile = profile,
                    tmdbId = itemId,
                    apiKey = resolveTmdbKey(),
                    preferredLang = storage.getTmdbLanguage(profile.defaultTmdbLanguage)
                )
            }
        } ?: return null

        // Busca coincidencias únicamente en los proveedores instalados permitidos por este catálogo.
        val matches = delegationEngine.findMatchingSources(detail)
        Log.d(TAG, "[${profile.catalogId}] load(${detail.id}, \"${detail.title}\"): ${matches.size} fuentes coincidentes -> ${matches.joinToString { "${it.apiName}(${"%.2f".format(it.score)})" }}")
        val sourcesBanner = if (matches.isEmpty()) {
            "\n\n[Fuentes delegadas: sin coincidencias en proveedores permitidos]"
        } else {
            val names = matches.map { it.apiName }.distinct().joinToString(", ")
            "\n\n[Fuentes delegadas (${matches.map { it.apiName }.distinct().size}): $names]"
        }
        val finalPlot = (detail.plot ?: "").trim() + sourcesBanner

        val actors = detail.actors.map { actor ->
            ActorData(
                actor = Actor(name = actor.name, image = actor.imageUrl),
                roleString = actor.role
            )
        }
        val recs = detail.recommendations.map { it.toSearchResponse() }

        return when {
            detail.isMovie -> {
                val payload = encodePayload(
                    PlaybackPayload(
                        catalogId = profile.catalogId,
                        itemId = detail.id,
                        isMovie = true,
                        sources = matches,
                        title = detail.title,
                        englishTitle = detail.englishTitle,
                        romajiTitle = detail.romajiTitle,
                        originalTitle = detail.originalTitle,
                        altTitles = detail.altTitles,
                        year = detail.year
                    )
                )
                newMovieLoadResponse(
                    name = detail.title,
                    url = buildItemUrl(detail.id),
                    type = detail.tvType,
                    dataUrl = payload
                ) {
                    applyCommonMetadata(this, detail, finalPlot, actors, recs)
                }
            }
            profile.sourceKind == CatalogSourceKind.ANILIST -> {
                val episodes = detail.episodes.map { ep ->
                    val payload = encodePayload(
                        PlaybackPayload(
                            catalogId = profile.catalogId,
                            itemId = detail.id,
                            isMovie = false,
                            season = ep.season,
                            episode = ep.number,
                            sources = matches,
                            title = detail.title,
                            englishTitle = detail.englishTitle,
                            romajiTitle = detail.romajiTitle,
                            originalTitle = detail.originalTitle,
                            altTitles = detail.altTitles,
                            year = detail.year
                        )
                    )
                    newEpisode(url = payload, fix = false, initializer = {
                        this.name = ep.title ?: "Episodio ${ep.number}"
                        this.season = ep.season
                        this.episode = ep.number
                        this.posterUrl = ep.posterUrl
                        this.description = ep.overview
                        this.runTime = ep.runtimeMinutes
                        this.date = ep.airDateUnixSec?.times(1000L)
                    })
                }
                newAnimeLoadResponse(
                    name = detail.title,
                    url = buildItemUrl(detail.id),
                    type = detail.tvType
                ) {
                    this.engName = detail.englishTitle
                    this.japName = detail.nativeTitle
                    this.showStatus = if (detail.isOngoing) ShowStatus.Ongoing else ShowStatus.Completed
                    if (detail.nextAiringEpisode != null && detail.nextAiringUnixSec != null) {
                        this.nextAiring = NextAiring(
                            episode = detail.nextAiringEpisode,
                            unixTime = detail.nextAiringUnixSec
                        )
                    }
                    addEpisodes(DubStatus.Subbed, episodes)
                    applyCommonMetadata(this, detail, finalPlot, actors, recs)
                }
            }
            else -> {
                val episodes = detail.episodes.map { ep ->
                    val payload = encodePayload(
                        PlaybackPayload(
                            catalogId = profile.catalogId,
                            itemId = detail.id,
                            isMovie = false,
                            season = ep.season,
                            episode = ep.number,
                            sources = matches,
                            title = detail.title,
                            englishTitle = detail.englishTitle,
                            romajiTitle = detail.romajiTitle,
                            originalTitle = detail.originalTitle,
                            altTitles = detail.altTitles,
                            year = detail.year
                        )
                    )
                    newEpisode(url = payload, fix = false, initializer = {
                        this.name = ep.title ?: "Episodio ${ep.number}"
                        this.season = ep.season
                        this.episode = ep.number
                        this.posterUrl = ep.posterUrl
                        this.description = ep.overview
                        this.runTime = ep.runtimeMinutes
                        this.date = ep.airDateUnixSec?.times(1000L)
                    })
                }
                newTvSeriesLoadResponse(
                    name = detail.title,
                    url = buildItemUrl(detail.id),
                    type = detail.tvType,
                    episodes = episodes
                ) {
                    this.showStatus = if (detail.isOngoing) ShowStatus.Ongoing else ShowStatus.Completed
                    applyCommonMetadata(this, detail, finalPlot, actors, recs)
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(TAG, "[${profile.catalogId}] loadLinks() recibido (len=${data.length}, preview=${data.take(80)})")
        val payload = decodePayload(data) ?: run {
            Log.e(TAG, "[${profile.catalogId}] loadLinks(): no se pudo decodificar payload -> preview=${data.take(140)}")
            return false
        }
        Log.d(
            TAG,
            "[${profile.catalogId}] loadLinks() payload ok: item=${payload.itemId}, title=\"${payload.title}\", " +
                "isMovie=${payload.isMovie}, S${payload.season}E${payload.episode}, fuentes=${payload.sources.size}"
        )
        return delegationEngine.delegateLoadLinks(
            payload = payload,
            isCasting = isCasting,
            subtitleCallback = subtitleCallback,
            callback = callback,
            fallbackDetailLoader = { p -> resolveDetailForFallback(p) }
        )
    }

    private suspend fun resolveDetailForFallback(payload: PlaybackPayload): CatalogDetail? {
        if (payload.title.isNotBlank()) {
            val tvType = when {
                payload.isMovie -> if (profile.sourceKind == CatalogSourceKind.ANILIST) TvType.AnimeMovie else TvType.Movie
                profile.sourceKind == CatalogSourceKind.ANILIST -> TvType.Anime
                profile.sourceKind == CatalogSourceKind.TMDB_TV_ASIAN -> TvType.AsianDrama
                else -> TvType.TvSeries
            }
            return CatalogDetail(
                id = payload.itemId,
                title = payload.title,
                englishTitle = payload.englishTitle,
                romajiTitle = payload.romajiTitle,
                originalTitle = payload.originalTitle,
                altTitles = payload.altTitles,
                year = payload.year,
                isMovie = payload.isMovie,
                tvType = tvType
            )
        }
        Log.d(TAG, "[${profile.catalogId}] Payload sin título; recuperando detalle por itemId=${payload.itemId}")
        return when (profile.sourceKind) {
            CatalogSourceKind.ANILIST -> aniListClient.getDetailFromUrl(payload.itemId)
            else -> tmdbClient.getDetail(
                profile = profile,
                tmdbId = payload.itemId,
                apiKey = resolveTmdbKey(),
                preferredLang = storage.getTmdbLanguage(profile.defaultTmdbLanguage)
            )
        }
    }

    fun clearCache() {
        cache.clear()
        cachedDynamicSections = null
    }

    private suspend fun applyCommonMetadata(
        response: LoadResponse,
        detail: CatalogDetail,
        finalPlot: String,
        actors: List<ActorData>,
        recs: List<SearchResponse>
    ) {
        response.posterUrl = detail.posterUrl
        response.backgroundPosterUrl = detail.backdropUrl ?: detail.posterUrl
        response.logoUrl = detail.logoUrl
        response.year = detail.year
        response.plot = finalPlot
        response.tags = detail.genres
        response.duration = detail.durationMinutes
        response.score = detail.score100?.let { Score.from100(it) }
        response.actors = actors
        response.recommendations = recs

        detail.anilistId?.let { response.addAniListId(it) }
        detail.malId?.let { response.addMalId(it) }
        detail.tmdbId?.let { response.addTMDbId(it) }
        detail.imdbId?.let { response.addImdbId(it) }
        detail.trailerUrl?.let { response.addTrailer(it) }
    }

    private suspend fun loadDynamicGenresSilently() {
        val genres = try {
            when (profile.sourceKind) {
                CatalogSourceKind.ANILIST -> aniListClient.getGenres()
                else -> tmdbClient.getGenres(
                    isMovie = profile.sourceKind == CatalogSourceKind.TMDB_MOVIE,
                    apiKey = resolveTmdbKey(),
                    preferredLang = storage.getTmdbLanguage(profile.defaultTmdbLanguage),
                    fallbackLang = profile.fallbackTmdbLanguage,
                    excludeAnimation = profile.excludeTmdbAnimationByDefault &&
                        !storage.getIncludeWesternAnimation()
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }

        if (genres.isNotEmpty()) {
            val prefix = if (profile.sourceKind == CatalogSourceKind.ANILIST) "GENRE:" else "genre:"
            cachedDynamicSections = genres.take(profile.maxDynamicGenres).map { genre ->
                MainPageData(name = "Género: ${genre.name}", data = "$prefix${genre.id}")
            }
        }
    }

    private fun ensureApiKeyIfNeeded() {
        if (profile.requiresTmdbKey && resolveTmdbKey().isBlank()) {
            throw ErrorLoadingException(
                "Configura tu TMDB API Key (v3 o token v4) en los ajustes de \"${profile.displayName}\"."
            )
        }
    }

    private fun resolveTmdbKey(): String {
        return storage.getTmdbApiKey(buildDefault = defaultTmdbKey)
    }

    private fun CatalogItem.toSearchResponse(): SearchResponse {
        val url = buildItemUrl(id)
        return when {
            isMovie -> newMovieSearchResponse(title, url, tvType) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
                this.score = this@toSearchResponse.score100?.let { Score.from100(it) }
            }
            profile.sourceKind == CatalogSourceKind.ANILIST -> newAnimeSearchResponse(title, url, tvType) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
                this.score = this@toSearchResponse.score100?.let { Score.from100(it) }
            }
            else -> newTvSeriesSearchResponse(title, url, tvType) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
                this.score = this@toSearchResponse.score100?.let { Score.from100(it) }
            }
        }
    }

    private fun buildItemUrl(id: String): String {
        val cleanId = ProviderClassifier.extractNumericId(id) ?: id.trim()
        return when (profile.sourceKind) {
            CatalogSourceKind.ANILIST -> "https://anilist.co/anime/$cleanId"
            CatalogSourceKind.TMDB_MOVIE -> "https://www.themoviedb.org/movie/$cleanId"
            CatalogSourceKind.TMDB_TV_ASIAN,
            CatalogSourceKind.TMDB_TV_GENERAL -> "https://www.themoviedb.org/tv/$cleanId"
        }
    }

    private fun encodePayload(payload: PlaybackPayload): String {
        // JSON plano empieza con "{\"", por lo que CloudStream MainAPIKt.fixUrl() nunca lo altera.
        return mapper.writeValueAsString(payload)
    }

    private fun decodePayload(raw: String): PlaybackPayload? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        // 1. Formato actual: JSON plano (startsWith("{\"")).
        if (trimmed.startsWith("{")) {
            return try {
                mapper.readValue(trimmed, PlaybackPayload::class.java)
            } catch (e: Throwable) {
                Log.e(TAG, "[${profile.catalogId}] Error parseando JSON payload: ${e.message}", e)
                null
            }
        }

        // 2. Respaldo para episodios antiguos en Base64 (incluso si fixUrl antepuso https://dominio/).
        val jsonStart = trimmed.indexOf('{')
        if (jsonStart >= 0) {
            return try {
                mapper.readValue(trimmed.substring(jsonStart), PlaybackPayload::class.java)
            } catch (e: Throwable) {
                Log.w(TAG, "[${profile.catalogId}] Falló rescate JSON incrustado: ${e.message}")
                null
            }
        }

        val base64Candidate = if (trimmed.startsWith("http", ignoreCase = true)) {
            trimmed.substringAfterLast("/")
        } else {
            trimmed
        }
        return try {
            val decoded = String(Base64.decode(base64Candidate, Base64.NO_WRAP), StandardCharsets.UTF_8)
            mapper.readValue(decoded, PlaybackPayload::class.java)
        } catch (e: Throwable) {
            Log.e(TAG, "[${profile.catalogId}] Error decodificando Base64 payload: ${e.message}", e)
            null
        }
    }

    companion object {
        internal const val TAG = "CatalogCore"
    }
}
