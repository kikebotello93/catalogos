package com.catalogos.core

import android.util.Log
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
import java.util.concurrent.atomic.AtomicInteger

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
     * (romaji, inglés, sinónimos y japonés en Anime; localizado/original/inglés en TMDB).
     */
    suspend fun findMatchingSources(detail: CatalogDetail): List<DelegatedSource> {
        val allowedProviders = classifier.getAllowedProviders()
            .filterNot { classifier.isSelfOrCatalogProvider(it) }

        Log.d(
            TAG,
            "findMatchingSources(id=${detail.id}, title=\"${detail.title}\", year=${detail.year}): " +
                "${allowedProviders.size} proveedores permitidos -> ${allowedProviders.joinToString { it.name }}"
        )

        if (allowedProviders.isEmpty()) {
            Log.w(TAG, "Sin proveedores permitidos para \"${detail.title}\". Revisa Ajustes -> Fuentes permitidas.")
            return emptyList()
        }

        val providersHash = allowedProviders
            .map { ProviderClassifier.providerKey(it) }
            .sorted()
            .joinToString(",")
            .hashCode()
        val cacheKey = "delegated:${detail.id}:$providersHash"
        cache.get<List<DelegatedSource>>(cacheKey)?.let { cached ->
            Log.d(TAG, "Caché hit de coincidencias para id=${detail.id}: ${cached.size} fuentes")
            return cached
        }

        val queries = TitleMatcher.buildSearchQueries(detail, maxQueries = MAX_SEARCH_QUERIES)
        val targets = TitleMatcher.buildTargetTitles(detail)
        Log.d(TAG, "Queries para id=${detail.id}: $queries | Targets: $targets")
        if (queries.isEmpty() || targets.isEmpty()) return emptyList()

        val matches = coroutineScope {
            allowedProviders.map { provider ->
                async {
                    searchSingleProvider(provider, queries, targets, detail)
                }
            }.awaitAll()
        }.filterNotNull()
            .sortedByDescending { it.score }

        Log.d(
            TAG,
            "Resultado final de búsqueda id=${detail.id}: ${matches.size} coincidencias -> " +
                matches.joinToString { "${it.apiName}='${it.title}'(${"%.2f".format(it.score)})" }
        )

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

        Log.d(
            TAG,
            "delegateLoadLinks(item=${payload.itemId}, isMovie=${payload.isMovie}, S${payload.season}E${payload.episode}): " +
                "fuentes en payload=${payload.sources.size}, proveedores permitidos=${eligibleProviders.size}"
        )

        val sourcesToTry = payload.sources.mapNotNull { source ->
            val api = allowedByKey[source.providerKey]
                ?: allowedByName[ProviderClassifier.normalizeKey(source.apiName)]
            if (api == null) {
                Log.w(TAG, "Fuente descartada en reproducción: \"${source.apiName}\" ya no está permitida o no está instalada.")
                return@mapNotNull null
            }
            api to source
        }

        if (sourcesToTry.isEmpty()) {
            Log.w(TAG, "No quedan fuentes delegadas válidas para reproducir item=${payload.itemId}.")
            return false
        }

        val totalLinks = AtomicInteger(0)
        val totalSubs = AtomicInteger(0)

        val results = coroutineScope {
            sourcesToTry.map { (provider, source) ->
                async {
                    loadLinksFromSingleProvider(
                        provider = provider,
                        source = source,
                        payload = payload,
                        isCasting = isCasting,
                        subtitleCallback = { sub ->
                            totalSubs.incrementAndGet()
                            subtitleCallback(sub)
                        },
                        callback = { link ->
                            totalLinks.incrementAndGet()
                            callback(link)
                        }
                    )
                }
            }.awaitAll()
        }

        val success = results.any { it } || totalLinks.get() > 0
        Log.d(
            TAG,
            "delegateLoadLinks FIN item=${payload.itemId}: enlaces=${totalLinks.get()}, subs=${totalSubs.get()}, success=$success"
        )
        return success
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
            var timedOut = false
            val responses = try {
                val res = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                    provider.search(query)
                }
                if (res == null) {
                    timedOut = true
                }
                res
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "[${provider.name}] Excepción en search(\"$query\"): ${e.javaClass.simpleName}: ${e.message}", e)
                null
            }

            if (timedOut) {
                Log.w(TAG, "[${provider.name}] Timeout (${SEARCH_TIMEOUT_MS}ms) en search(\"$query\")")
                continue
            }
            if (responses.isNullOrEmpty()) {
                Log.d(TAG, "[${provider.name}] search(\"$query\") devolvió 0 resultados")
                continue
            }

            Log.d(TAG, "[${provider.name}] search(\"$query\") devolvió ${responses.size} candidatos")

            for (resp in responses) {
                if (resp.url.isBlank()) {
                    Log.d(TAG, "[${provider.name}] Candidato descartado por URL vacía: \"${resp.name}\"")
                    continue
                }
                val candidateYear = extractYearFromResponse(resp)
                val score = TitleMatcher.scoreMatch(
                    targetTitles = targets,
                    candidateTitle = resp.name,
                    targetYear = detail.year,
                    candidateYear = candidateYear
                )
                val typeBonus = if (isTypeCompatible(detail, resp)) 0.04 else -0.04
                val total = (score + typeBonus).coerceIn(0.0, 1.0)
                Log.d(
                    TAG,
                    "[${provider.name}] Candidato=\"${resp.name}\" (año=$candidateYear, tipo=${resp.type}) " +
                        "score=${"%.2f".format(score)} bonus=${"%.2f".format(typeBonus)} total=${"%.2f".format(total)}"
                )
                if (total > bestScore) {
                    bestScore = total
                    bestResult = resp
                }
            }

            if (bestScore >= EARLY_STOP_SCORE) {
                Log.d(TAG, "[${provider.name}] Parada temprana por score alto (${"%.2f".format(bestScore)})")
                break
            }
        }

        val winner = bestResult ?: run {
            Log.d(TAG, "[${provider.name}] Sin candidatos válidos para \"${detail.title}\"")
            return null
        }
        if (bestScore < MIN_MATCH_SCORE) {
            Log.d(
                TAG,
                "[${provider.name}] Mejor candidato descartado por bajo score: \"${winner.name}\" " +
                    "(${"%.2f".format(bestScore)} < $MIN_MATCH_SCORE)"
            )
            return null
        }

        Log.d(TAG, "[${provider.name}] Coincidencia aceptada: \"${winner.name}\" (${"%.2f".format(bestScore)}) -> ${winner.url}")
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
        val loaded = loadCachedResponse(provider, source.url) ?: run {
            Log.w(TAG, "[${provider.name}] provider.load(\"${source.url}\") devolvió null")
            return false
        }

        Log.d(TAG, "[${provider.name}] provider.load OK -> tipo=${loaded.javaClass.simpleName}, título=\"${loaded.name}\"")

        val dataUrl = when {
            payload.isMovie && loaded is MovieLoadResponse -> {
                Log.d(TAG, "[${provider.name}] Película seleccionada: dataUrlLen=${loaded.dataUrl.length}")
                loaded.dataUrl
            }
            loaded is TvSeriesLoadResponse -> {
                Log.d(TAG, "[${provider.name}] Serie con ${loaded.episodes.size} episodios")
                pickEpisode(provider.name, loaded.episodes, payload.season, payload.episode)?.data
            }
            loaded is AnimeLoadResponse -> {
                val summary = loaded.episodes.entries.joinToString { "${it.key}=${it.value.size}" }
                Log.d(TAG, "[${provider.name}] Anime con episodios por DubStatus: {$summary}")
                pickAnimeEpisode(provider.name, loaded.episodes, payload.season, payload.episode)?.data
            }
            loaded is MovieLoadResponse -> {
                Log.d(TAG, "[${provider.name}] Fallback MovieLoadResponse usado para dataUrlLen=${loaded.dataUrl.length}")
                loaded.dataUrl
            }
            else -> {
                Log.w(TAG, "[${provider.name}] Tipo LoadResponse no soportado: ${loaded.javaClass.name}")
                null
            }
        } ?: run {
            Log.w(TAG, "[${provider.name}] No se encontró episodio S${payload.season}E${payload.episode}")
            return false
        }

        val providerLinks = AtomicInteger(0)
        val providerSubs = AtomicInteger(0)
        return try {
            val returned = withTimeoutOrNull(LOAD_LINKS_TIMEOUT_MS) {
                provider.loadLinks(
                    data = dataUrl,
                    isCasting = isCasting,
                    subtitleCallback = { sub ->
                        providerSubs.incrementAndGet()
                        subtitleCallback(sub)
                    },
                    callback = { link ->
                        providerLinks.incrementAndGet()
                        callback(link)
                    }
                )
            }
            if (returned == null) {
                Log.w(TAG, "[${provider.name}] Timeout (${LOAD_LINKS_TIMEOUT_MS}ms) en loadLinks (enlaces emitidos antes del timeout=${providerLinks.get()})")
            } else {
                Log.d(TAG, "[${provider.name}] loadLinks terminó: returned=$returned, enlaces=${providerLinks.get()}, subs=${providerSubs.get()}")
            }
            (returned == true) || providerLinks.get() > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "[${provider.name}] Excepción en loadLinks: ${e.javaClass.simpleName}: ${e.message}", e)
            providerLinks.get() > 0
        }
    }

    private suspend fun loadCachedResponse(provider: MainAPI, url: String): LoadResponse? {
        val key = "provider_load:${ProviderClassifier.providerKey(provider)}:$url"
        return cache.getOrLoad(key, LOAD_CACHE_TTL_MS) {
            try {
                val res = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                    provider.load(url)
                }
                if (res == null) {
                    Log.w(TAG, "[${provider.name}] load(\"$url\") devolvió null o timeout (${LOAD_TIMEOUT_MS}ms)")
                }
                res
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "[${provider.name}] Excepción en load(\"$url\"): ${e.javaClass.simpleName}: ${e.message}", e)
                null
            }
        }
    }

    private fun pickAnimeEpisode(
        providerName: String,
        episodesByDub: Map<DubStatus, List<Episode>>,
        season: Int,
        episode: Int
    ): Episode? {
        if (episodesByDub.isEmpty()) return null
        val preferredOrder = listOf(DubStatus.Subbed, DubStatus.None, DubStatus.Dubbed)
        for (status in preferredOrder) {
            val list = episodesByDub[status] ?: continue
            pickEpisode("$providerName/$status", list, season, episode)?.let { return it }
        }
        // Respaldo para cualquier otro estado de audio presente en el mapa.
        for ((status, list) in episodesByDub) {
            if (status in preferredOrder) continue
            pickEpisode("$providerName/$status", list, season, episode)?.let { return it }
        }
        return null
    }

    private fun pickEpisode(label: String, episodes: List<Episode>, season: Int, episode: Int): Episode? {
        if (episodes.isEmpty()) return null

        episodes.firstOrNull { (it.season ?: 1) == season && it.episode == episode }?.let {
            Log.d(TAG, "[$label] Episodio elegido (season+episode exacto): S${it.season ?: 1}E${it.episode} \"${it.name}\"")
            return it
        }
        episodes.firstOrNull { it.episode == episode }?.let {
            Log.d(TAG, "[$label] Episodio elegido (número exacto): S${it.season ?: 1}E${it.episode} \"${it.name}\"")
            return it
        }
        // Ordenado ascendentemente por índice 1-based como último recurso cuando el scraper no asigna números.
        val sorted = episodes.sortedBy { it.episode ?: Int.MAX_VALUE }
        if (episode in 1..sorted.size) {
            val chosen = sorted[episode - 1]
            Log.d(TAG, "[$label] Episodio elegido (índice posicional #$episode/${sorted.size}): \"${chosen.name}\"")
            return chosen
        }
        Log.w(TAG, "[$label] Sin coincidencia para S${season}E$episode (disponibles: ${episodes.size})")
        return null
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
        private const val TAG = BaseCatalogProvider.TAG
        private const val MAX_SEARCH_QUERIES = 5
        private const val SEARCH_TIMEOUT_MS = 14_000L
        private const val LOAD_TIMEOUT_MS = 15_000L
        private const val LOAD_LINKS_TIMEOUT_MS = 20_000L
        private const val MIN_MATCH_SCORE = 0.50
        private const val EARLY_STOP_SCORE = 0.92
        private const val MATCH_CACHE_TTL_MS = 10L * 60L * 1000L
        private const val LOAD_CACHE_TTL_MS = 10L * 60L * 1000L
    }
}
