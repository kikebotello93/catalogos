package com.catalogos.core

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Motor de delegación de búsqueda y reproducción.
 *
 * Nunca aloja ni extrae video directamente: busca coincidencias únicamente en los proveedores
 * instalados que estén permitidos para ESTE catálogo y delega `load` y `loadLinks`.
 */
class DelegationEngine(
    private val classifier: ProviderClassifier,
    private val cache: CatalogCache
) {
    /**
     * Busca en paralelo en los proveedores permitidos usando los títulos del ítem
     * (romaji, inglés, japonés en Anime; localizado/original/inglés en TMDB).
     */
    suspend fun findMatchingSources(detail: CatalogDetail): List<DelegatedSource> {
        val cacheKey = "delegated:${detail.id}"
        cache.get<List<DelegatedSource>>(cacheKey)?.let { return it }

        val allowedProviders = classifier.getAllowedProviders()
            .filterNot { classifier.isSelfOrCatalogProvider(it) }
        if (allowedProviders.isEmpty()) return emptyList()

        val queries = TitleMatcher.buildSearchQueries(detail, maxQueries = 3)
        val targets = TitleMatcher.buildTargetTitles(detail)
        if (queries.isEmpty() || targets.isEmpty()) return emptyList()

        val matches = coroutineScope {
            allowedProviders.map { provider ->
                async {
                    searchSingleProvider(provider, queries, targets, detail)
                }
            }.awaitAll()
        }.filterNotNull()
            .sortedByDescending { it.score }

        if (matches.isNotEmpty()) {
            cache.put(cacheKey, matches, MATCH_CACHE_TTL_MS)
        }
        return matches
    }

    /**
     * Delega la obtención de enlaces de reproducción y subtítulos a los proveedores coincidentes
     * que sigan permitidos por este catálogo en el momento de reproducir.
     */
    suspend fun delegateLoadLinks(
        payload: PlaybackPayload,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val eligibleProviders = classifier.getAllowedProviders()
            .filterNot { classifier.isSelfOrCatalogProvider(it) }
        val allowedByKey = eligibleProviders
            .associateBy { ProviderClassifier.providerKey(it) }
        val allowedByName = eligibleProviders
            .associateBy { ProviderClassifier.normalizeKey(it.name) }

        val sourcesToTry = payload.sources.mapNotNull { source ->
            val api = allowedByKey[source.providerKey]
                ?: allowedByName[ProviderClassifier.normalizeKey(source.apiName)]
                ?: return@mapNotNull null
            api to source
        }

        if (sourcesToTry.isEmpty()) return false

        val results = coroutineScope {
            sourcesToTry.map { (provider, source) ->
                async {
                    loadLinksFromSingleProvider(
                        provider = provider,
                        source = source,
                        payload = payload,
                        isCasting = isCasting,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                }
            }.awaitAll()
        }

        return results.any { it }
    }

    private suspend fun searchSingleProvider(
        provider: MainAPI,
        queries: List<String>,
        targets: List<String>,
        detail: CatalogDetail
    ): DelegatedSource? {
        var bestResult: SearchResponse? = null
        var bestScore = 0.0

        for (query in queries) {
            val responses = try {
                withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                    provider.search(query)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: continue

            for (resp in responses) {
                if (resp.url.isBlank()) continue
                val candidateYear = extractYearFromResponse(resp)
                val score = TitleMatcher.scoreMatch(
                    targetTitles = targets,
                    candidateTitle = resp.name,
                    targetYear = detail.year,
                    candidateYear = candidateYear
                )
                // Ligera preferencia por coincidencia película vs serie.
                val typeBonus = if (isTypeCompatible(detail, resp)) 0.04 else -0.05
                val total = (score + typeBonus).coerceIn(0.0, 1.0)
                if (total > bestScore) {
                    bestScore = total
                    bestResult = resp
                }
            }

            // Si ya encontramos una coincidencia excelente, no gastamos más llamadas.
            if (bestScore >= EARLY_STOP_SCORE) break
        }

        val winner = bestResult ?: return null
        if (bestScore < MIN_MATCH_SCORE) return null

        return DelegatedSource(
            apiName = provider.name,
            providerKey = ProviderClassifier.providerKey(provider),
            url = winner.url,
            title = winner.name,
            score = bestScore
        )
    }

    private suspend fun loadLinksFromSingleProvider(
        provider: MainAPI,
        source: DelegatedSource,
        payload: PlaybackPayload,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val loaded = loadCachedResponse(provider, source.url) ?: return false

        val dataUrl = when {
            payload.isMovie && loaded is MovieLoadResponse -> loaded.dataUrl
            loaded is TvSeriesLoadResponse -> pickEpisode(loaded.episodes, payload.season, payload.episode)?.data
            loaded is AnimeLoadResponse -> pickAnimeEpisode(loaded.episodes, payload.season, payload.episode)?.data
            loaded is MovieLoadResponse -> loaded.dataUrl
            else -> null
        } ?: return false

        return try {
            withTimeoutOrNull(LOAD_LINKS_TIMEOUT_MS) {
                provider.loadLinks(
                    data = dataUrl,
                    isCasting = isCasting,
                    subtitleCallback = subtitleCallback,
                    callback = callback
                )
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun loadCachedResponse(provider: MainAPI, url: String): LoadResponse? {
        val key = "provider_load:${ProviderClassifier.providerKey(provider)}:$url"
        return cache.getOrLoad(key, LOAD_CACHE_TTL_MS) {
            try {
                withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                    provider.load(url)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun pickAnimeEpisode(
        episodesByDub: Map<DubStatus, List<Episode>>,
        season: Int,
        episode: Int
    ): Episode? {
        val preferredOrder = listOf(DubStatus.Subbed, DubStatus.None, DubStatus.Dubbed)
        for (status in preferredOrder) {
            val list = episodesByDub[status] ?: continue
            pickEpisode(list, season, episode)?.let { return it }
        }
        return episodesByDub.values.firstOrNull()?.let { pickEpisode(it, season, episode) }
    }

    private fun pickEpisode(episodes: List<Episode>, season: Int, episode: Int): Episode? {
        if (episodes.isEmpty()) return null
        return episodes.firstOrNull { (it.season ?: 1) == season && it.episode == episode }
            ?: episodes.firstOrNull { it.episode == episode }
            ?: if (episode in 1..episodes.size) episodes[episode - 1] else null
    }

    private fun extractYearFromResponse(resp: SearchResponse): Int? {
        return when (resp) {
            is MovieSearchResponse -> resp.year
            is TvSeriesSearchResponse -> resp.year
            is AnimeSearchResponse -> resp.year
            else -> TitleMatcher.extractYear(resp.name)
        }
    }

    private fun isTypeCompatible(detail: CatalogDetail, resp: SearchResponse): Boolean {
        val respIsMovie = resp.type?.name?.contains("Movie", ignoreCase = true) == true
        return detail.isMovie == respIsMovie
    }

    companion object {
        private const val SEARCH_TIMEOUT_MS = 7_500L
        private const val LOAD_TIMEOUT_MS = 10_000L
        private const val LOAD_LINKS_TIMEOUT_MS = 15_000L
        private const val MIN_MATCH_SCORE = 0.56
        private const val EARLY_STOP_SCORE = 0.92
        private const val MATCH_CACHE_TTL_MS = 10L * 60L * 1000L
        private const val LOAD_CACHE_TTL_MS = 10L * 60L * 1000L
    }
}
