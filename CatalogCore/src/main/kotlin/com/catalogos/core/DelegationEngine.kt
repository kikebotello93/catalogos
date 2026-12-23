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
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Motor de delegación de búsqueda y reproducción.
 *
 * - Conserva múltiples candidatos aceptados por proveedor para no detenerse si el primero
 *   devuelve `false` o 0 enlaces.
 * - Filtra basura habitual en buscadores latinos (episodios sueltos `1x1`, listas/índices).
 * - Recolecta enlaces en paralelo con espera acotada tras el primer enlace, elimina duplicados
 *   por URL, normaliza `ExtractorLink.quality` y emite ordenados por prioridad:
 *   **1080p → 720p → 2160p/4K → desconocida/auto → 480p → 360p o menor**.
 */
class DelegationEngine(
    private val classifier: ProviderClassifier,
    private val cache: CatalogCache
) {
    private data class CollectedLink(
        val link: ExtractorLink,
        val providerName: String,
        val resolvedQuality: Int,
        val inferred: Boolean,
        val priorityRank: Int,
        val isSlowOrBackup: Boolean,
        val arrivalIndex: Int
    )

    /**
     * Busca en paralelo en los proveedores permitidos usando todos los títulos del ítem
     * (localizado, inglés, romaji, original, sinónimos y nativo).
     */
    suspend fun findMatchingSources(
        detail: CatalogDetail,
        bypassCache: Boolean = false
    ): List<DelegatedSource> {
        val allowedProviders = classifier.getAllowedProviders()
            .filterNot { classifier.isSelfOrCatalogProvider(it) }

        Log.d(
            TAG,
            "findMatchingSources(id=${detail.id}, title=\"${detail.title}\", year=${detail.year}, type=${detail.tvType}, bypassCache=$bypassCache): " +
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
        val cacheKey = "delegated:v3:${detail.id}:$providersHash"
        if (!bypassCache) {
            cache.get<List<DelegatedSource>>(cacheKey)?.let { cached ->
                Log.d(TAG, "Caché hit de coincidencias para id=${detail.id}: ${cached.size} candidatos")
                return cached
            }
        }

        val queries = TitleMatcher.buildSearchQueries(
            detail = detail,
            maxQueries = MAX_SEARCH_QUERIES,
            preferLatinScript = true
        )
        val targets = TitleMatcher.buildTargetTitles(detail)
        Log.d(TAG, "Queries latinas para id=${detail.id}: $queries | Targets: $targets")
        if (queries.isEmpty() || targets.isEmpty()) return emptyList()

        val allMatches = supervisorScope {
            allowedProviders.map { provider ->
                async {
                    try {
                        searchSingleProvider(provider, queries, targets, detail)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "[${provider.name}] Error aislado en búsqueda: ${e.javaClass.simpleName}: ${e.message}")
                        emptyList()
                    }
                }
            }.awaitAll()
        }.flatten()
            .sortedByDescending { it.score }

        Log.d(
            TAG,
            "Resultado final de búsqueda id=${detail.id}: ${allMatches.size} candidatos aceptados -> " +
                allMatches.joinToString { "${it.apiName}='${it.title}'(${"%.2f".format(it.score)})" }
        )

        if (allMatches.isNotEmpty()) {
            cache.put(cacheKey, allMatches, MATCH_CACHE_TTL_MS)
        }
        return allMatches
    }

    /**
     * Delega la obtención de enlaces y subtítulos a todos los proveedores permitidos coincidentes.
     * Recolecta enlaces en una lista segura para hilos, aplica espera acotada tras recibir el
     * primer enlace, deduplica por URL, normaliza calidad y emite ordenado por prioridad.
     */
    suspend fun delegateLoadLinks(
        payload: PlaybackPayload,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        fallbackDetailLoader: (suspend (PlaybackPayload) -> CatalogDetail?)? = null
    ): Boolean {
        val eligibleProviders = classifier.getAllowedProviders()
            .filterNot { classifier.isSelfOrCatalogProvider(it) }
        val allowedByKey = eligibleProviders
            .associateBy { ProviderClassifier.providerKey(it) }
        val allowedByName = eligibleProviders
            .associateBy { ProviderClassifier.normalizeKey(it.name) }

        Log.d(
            TAG,
            "delegateLoadLinks(item=${payload.itemId}, title=\"${payload.title}\", isMovie=${payload.isMovie}, S${payload.season}E${payload.episode}): " +
                "candidatos en payload=${payload.sources.size}, proveedores permitidos=${eligibleProviders.size}"
        )

        fun buildGroups(sources: List<DelegatedSource>): LinkedHashMap<String, Pair<MainAPI, MutableList<DelegatedSource>>> {
            val grouped = LinkedHashMap<String, Pair<MainAPI, MutableList<DelegatedSource>>>()
            for (source in sources.sortedByDescending { it.score }) {
                val api = allowedByKey[source.providerKey]
                    ?: allowedByName[ProviderClassifier.normalizeKey(source.apiName)]
                if (api == null) {
                    Log.w(TAG, "Fuente descartada en reproducción: \"${source.apiName}\" ya no está permitida o no está instalada.")
                    continue
                }
                val key = ProviderClassifier.providerKey(api)
                val entry = grouped.getOrPut(key) { api to mutableListOf() }
                if (entry.second.none { it.url == source.url }) {
                    entry.second.add(source)
                }
            }
            return grouped
        }

        var groupedByProvider = buildGroups(payload.sources)

        // Resolución diferida con caché en memoria: al abrir la ficha no se consulta ningún proveedor;
        // al reproducir el episodio 1 se busca en paralelo y los episodios 2, 3, ... reutilizan la caché.
        if (groupedByProvider.isEmpty() && eligibleProviders.isNotEmpty() && fallbackDetailLoader != null) {
            Log.d(TAG, "Resolviendo fuentes en loadLinks() para item=${payload.itemId} (con caché por título)...")
            val fallbackDetail = try {
                fallbackDetailLoader(payload)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Error recuperando detalle para item=${payload.itemId}: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (fallbackDetail != null) {
                val resolvedMatches = findMatchingSources(fallbackDetail, bypassCache = false)
                Log.d(TAG, "Fuentes resueltas en loadLinks() para item=${payload.itemId}: ${resolvedMatches.size} candidato(s).")
                groupedByProvider = buildGroups(resolvedMatches)
            }
        }

        if (groupedByProvider.isEmpty()) {
            Log.w(TAG, "No quedan fuentes delegadas válidas para reproducir item=${payload.itemId}.")
            return false
        }

        val collectedLinks = Collections.synchronizedList(mutableListOf<CollectedLink>())
        val collectedSubs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val arrivalCounter = AtomicInteger(0)
        val firstLinkAtMs = AtomicLong(0L)
        val startedAtMs = System.currentTimeMillis()

        supervisorScope {
            val jobs = groupedByProvider.values.map { (provider, candidates) ->
                launch {
                    try {
                        loadLinksForProviderCandidates(
                            provider = provider,
                            candidates = candidates,
                            payload = payload,
                            isCasting = isCasting,
                            onSubtitle = { sub ->
                                collectedSubs.add(sub)
                            },
                            onLink = { link ->
                                val (resolved, inferred) = resolveQuality(link)
                                if (inferred) {
                                    link.quality = resolved
                                }
                                val rank = qualityPriorityRank(resolved)
                                val slowBackup = isSlowOrBackup(link)
                                val index = arrivalCounter.getAndIncrement()
                                firstLinkAtMs.compareAndSet(0L, System.currentTimeMillis())
                                collectedLinks.add(
                                    CollectedLink(
                                        link = link,
                                        providerName = provider.name,
                                        resolvedQuality = resolved,
                                        inferred = inferred,
                                        priorityRank = rank,
                                        isSlowOrBackup = slowBackup,
                                        arrivalIndex = index
                                    )
                                )
                                Log.d(
                                    TAG,
                                    "[${provider.name}] Enlace recolectado #${index + 1}: " +
                                        "name=\"${link.name}\" source=\"${link.source}\" " +
                                        "calidad=${qualityLabel(resolved)}${if (inferred) " (inferida)" else ""} " +
                                        "rank=$rank slow=$slowBackup url=${link.url.take(80)}"
                                )
                            }
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "[${provider.name}] Error aislado en loadLinks: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }

            while (jobs.any { it.isActive }) {
                val now = System.currentTimeMillis()
                val firstAt = firstLinkAtMs.get()
                if (firstAt > 0L && now - firstAt >= POST_FIRST_LINK_WAIT_MS) {
                    val pending = jobs.count { it.isActive }
                    Log.d(
                        TAG,
                        "Ventana post-primer-enlace alcanzada (${POST_FIRST_LINK_WAIT_MS}ms); " +
                            "cancelando $pending proveedor(es) lento(s)."
                    )
                    jobs.filter { it.isActive }.forEach { it.cancel() }
                    break
                }
                if (now - startedAtMs >= GLOBAL_LOAD_LINKS_CAP_MS) {
                    Log.w(TAG, "Tope global de carga alcanzado (${GLOBAL_LOAD_LINKS_CAP_MS}ms); cancelando tareas pendientes.")
                    jobs.filter { it.isActive }.forEach { it.cancel() }
                    break
                }
                delay(WAIT_POLL_INTERVAL_MS)
            }
        }

        // Deduplicar subtítulos por URL y emitirlos.
        val uniqueSubs = collectedSubs.toList().distinctBy { it.url.trim() }
        for (sub in uniqueSubs) {
            subtitleCallback(sub)
        }

        // Deduplicar enlaces por URL, conservando la mejor calidad conocida si se repite.
        val dedupedByUrl = LinkedHashMap<String, CollectedLink>()
        for (item in collectedLinks.toList()) {
            val urlKey = item.link.url.trim()
            if (urlKey.isEmpty()) continue
            val existing = dedupedByUrl[urlKey]
            if (existing == null || item.priorityRank < existing.priorityRank) {
                dedupedByUrl[urlKey] = item
            }
        }

        val sortedLinks = dedupedByUrl.values.sortedWith(
            compareBy<CollectedLink> { it.priorityRank }
                .thenBy { it.isSlowOrBackup }
                .thenBy { it.arrivalIndex }
        )

        Log.d(
            TAG,
            "delegateLoadLinks FIN item=${payload.itemId}: recolectados=${collectedLinks.size}, " +
                "deduplicados=${sortedLinks.size}, subs=${uniqueSubs.size}"
        )
        sortedLinks.forEachIndexed { idx, entry ->
            Log.d(
                TAG,
                "Orden emitido #${idx + 1}: [${entry.providerName}] ${qualityLabel(entry.resolvedQuality)} " +
                    "(rank=${entry.priorityRank}, slow=${entry.isSlowOrBackup}) \"${entry.link.name}\""
            )
            callback(entry.link)
        }

        return sortedLinks.isNotEmpty()
    }

    private suspend fun searchSingleProvider(
        provider: MainAPI,
        queries: List<String>,
        targets: List<String>,
        detail: CatalogDetail
    ): List<DelegatedSource> {
        val scoredByUrl = LinkedHashMap<String, DelegatedSource>()
        var hasExactHit = false

        for (query in queries) {
            val (responses, overloadUsed, timedOut) = invokeProviderSearch(provider, query)

            if (timedOut) {
                Log.w(TAG, "[${provider.name}] Timeout (${SEARCH_TIMEOUT_MS}ms) en $overloadUsed")
                continue
            }
            if (responses.isNullOrEmpty()) {
                Log.d(TAG, "[${provider.name}] $overloadUsed devolvió 0 resultados")
                continue
            }

            Log.d(TAG, "[${provider.name}] $overloadUsed devolvió ${responses.size} candidatos")

            for (resp in responses) {
                val cleanUrl = resp.url.trim()
                if (cleanUrl.isEmpty()) {
                    Log.d(TAG, "[${provider.name}] DESCARTADO (url_vacia): \"${resp.name}\"")
                    continue
                }

                val junk = TitleMatcher.junkReason(resp.name)
                if (junk != null) {
                    Log.d(TAG, "[${provider.name}] DESCARTADO ($junk): \"${resp.name}\"")
                    continue
                }

                val candidateYear = extractYearFromResponse(resp)
                val score = TitleMatcher.scoreMatch(
                    targetTitles = targets,
                    candidateTitle = resp.name,
                    targetYear = detail.year,
                    candidateYear = candidateYear
                )
                val typeBonus = computeTypeBonus(detail, resp)
                val total = (score + typeBonus).coerceIn(0.0, 1.0)

                if (total < MIN_MATCH_SCORE) {
                    Log.d(
                        TAG,
                        "[${provider.name}] DESCARTADO (score_bajo ${"%.2f".format(total)} < $MIN_MATCH_SCORE): " +
                            "\"${resp.name}\" (año=$candidateYear, tipo=${resp.type}, base=${"%.2f".format(score)}, bonus=${"%.2f".format(typeBonus)})"
                    )
                    continue
                }

                Log.d(
                    TAG,
                    "[${provider.name}] ACEPTADO: \"${resp.name}\" (año=$candidateYear, tipo=${resp.type}) " +
                        "base=${"%.2f".format(score)} bonus=${"%.2f".format(typeBonus)} total=${"%.2f".format(total)}"
                )

                val existing = scoredByUrl[cleanUrl]
                if (existing == null || total > existing.score) {
                    scoredByUrl[cleanUrl] = DelegatedSource(
                        apiName = provider.name,
                        providerKey = ProviderClassifier.providerKey(provider),
                        url = cleanUrl,
                        title = resp.name,
                        score = total
                    )
                }
                if (total >= EARLY_STOP_SCORE) {
                    hasExactHit = true
                }
            }

            if (hasExactHit && scoredByUrl.size >= 1) {
                Log.d(TAG, "[${provider.name}] Parada temprana por coincidencia excelente (candidatos=${scoredByUrl.size})")
                break
            }
        }

        val winners = scoredByUrl.values
            .sortedByDescending { it.score }
            .take(MAX_CANDIDATES_PER_PROVIDER)

        if (winners.isEmpty()) {
            Log.d(TAG, "[${provider.name}] Sin candidatos aceptados para \"${detail.title}\"")
        } else {
            Log.d(
                TAG,
                "[${provider.name}] ${winners.size} candidato(s) guardado(s): " +
                    winners.joinToString { "\"${it.title}\"(${"%.2f".format(it.score)})" }
            )
        }
        return winners
    }

    /**
     * Llama primero a `search(query, 1)` (API paginada moderna de CloudStream que devuelve
     * `SearchResponseList?`). Si lanza `NotImplementedError` o devuelve null/vacío, hace fallback
     * a `search(query)`. Registra la sobrecarga utilizada.
     */
    private suspend fun invokeProviderSearch(
        provider: MainAPI,
        query: String
    ): Triple<List<SearchResponse>?, String, Boolean> {
        val pagedLabel = "search(\"$query\", 1)"
        var pagedTimedOut = false
        var pagedShouldFallback = false
        val pagedItems: List<SearchResponse>? = try {
            var completedInside = false
            val res = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                val list = provider.search(query, 1)
                completedInside = true
                list?.items
            }
            if (!completedInside) {
                pagedTimedOut = true
            }
            res
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotImplementedError) {
            Log.d(TAG, "[${provider.name}] $pagedLabel lanzó NotImplementedError; probando search(\"$query\")")
            pagedShouldFallback = true
            null
        } catch (e: Throwable) {
            Log.e(TAG, "[${provider.name}] Excepción en $pagedLabel: ${e.javaClass.simpleName}: ${e.message}", e)
            pagedShouldFallback = true
            null
        }

        if (!pagedItems.isNullOrEmpty()) {
            return Triple(pagedItems, pagedLabel, false)
        }
        if (pagedTimedOut && !pagedShouldFallback) {
            return Triple(null, pagedLabel, true)
        }

        // Fallback a la sobrecarga clásica search(query)
        val legacyLabel = "search(\"$query\")"
        var legacyTimedOut = false
        val legacyItems: List<SearchResponse>? = try {
            var completedInside = false
            val res = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                val list = provider.search(query)
                completedInside = true
                list
            }
            if (!completedInside) {
                legacyTimedOut = true
            }
            res
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotImplementedError) {
            Log.d(TAG, "[${provider.name}] $legacyLabel no implementado (NotImplementedError)")
            null
        } catch (e: Throwable) {
            Log.e(TAG, "[${provider.name}] Excepción en $legacyLabel: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }

        return if (!legacyItems.isNullOrEmpty()) {
            Triple(legacyItems, legacyLabel, false)
        } else if (legacyTimedOut) {
            Triple(null, legacyLabel, true)
        } else {
            val usedLabel = if (pagedShouldFallback) legacyLabel else "$pagedLabel -> $legacyLabel"
            Triple(legacyItems ?: pagedItems, usedLabel, false)
        }
    }

    private suspend fun loadLinksForProviderCandidates(
        provider: MainAPI,
        candidates: List<DelegatedSource>,
        payload: PlaybackPayload,
        isCasting: Boolean,
        onSubtitle: (SubtitleFile) -> Unit,
        onLink: (ExtractorLink) -> Unit
    ) {
        for ((idx, source) in candidates.withIndex()) {
            Log.d(
                TAG,
                "[${provider.name}] Probando candidato ${idx + 1}/${candidates.size}: \"${source.title}\" -> ${source.url}"
            )
            val count = loadLinksFromSingleCandidate(
                provider = provider,
                source = source,
                payload = payload,
                isCasting = isCasting,
                onSubtitle = onSubtitle,
                onLink = onLink
            )
            if (count > 0) {
                Log.d(TAG, "[${provider.name}] Candidato ${idx + 1} entregó $count enlace(s); finalizando proveedor.")
                return
            }
            Log.d(TAG, "[${provider.name}] Candidato ${idx + 1} entregó 0 enlaces; continuando con el siguiente.")
        }
        Log.w(TAG, "[${provider.name}] Ningún candidato (${candidates.size}) entregó enlaces.")
    }

    private suspend fun loadLinksFromSingleCandidate(
        provider: MainAPI,
        source: DelegatedSource,
        payload: PlaybackPayload,
        isCasting: Boolean,
        onSubtitle: (SubtitleFile) -> Unit,
        onLink: (ExtractorLink) -> Unit
    ): Int {
        val loaded = loadCachedResponse(provider, source.url) ?: run {
            Log.w(TAG, "[${provider.name}] provider.load(\"${source.url}\") devolvió null")
            return 0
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
            return 0
        }

        val providerLinks = AtomicInteger(0)
        val providerSubs = AtomicInteger(0)
        try {
            val returned = withTimeoutOrNull(LOAD_LINKS_TIMEOUT_MS) {
                provider.loadLinks(
                    data = dataUrl,
                    isCasting = isCasting,
                    subtitleCallback = { sub ->
                        providerSubs.incrementAndGet()
                        onSubtitle(sub)
                    },
                    callback = { link ->
                        providerLinks.incrementAndGet()
                        onLink(link)
                    }
                )
            }
            if (returned == null) {
                Log.w(TAG, "[${provider.name}] Timeout (${LOAD_LINKS_TIMEOUT_MS}ms) en loadLinks (enlaces=${providerLinks.get()})")
            } else {
                Log.d(TAG, "[${provider.name}] loadLinks terminó: returned=$returned, enlaces=${providerLinks.get()}, subs=${providerSubs.get()}")
            }
        } catch (e: CancellationException) {
            Log.d(TAG, "[${provider.name}] loadLinks cancelado (enlaces previos=${providerLinks.get()})")
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "[${provider.name}] Excepción en loadLinks: ${e.javaClass.simpleName}: ${e.message}", e)
        }
        return providerLinks.get()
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
        for ((status, list) in episodesByDub) {
            if (status in preferredOrder) continue
            pickEpisode("$providerName/$status", list, season, episode)?.let { return it }
        }
        return null
    }

    private fun pickEpisode(label: String, episodes: List<Episode>, season: Int, episode: Int): Episode? {
        if (episodes.isEmpty()) return null

        // 1. Coincidencia exacta de temporada y episodio (aceptando season nulo/0 como temporada 1).
        episodes.firstOrNull { ep ->
            val epSeason = ep.season?.takeIf { it > 0 } ?: 1
            epSeason == season && ep.episode == episode
        }?.let {
            Log.d(TAG, "[$label] Episodio elegido (S+E tolerante): S${it.season ?: 1}E${it.episode} \"${it.name}\"")
            return it
        }

        // 2. Coincidencia solo por número de episodio (útil en doramas/animes de 1 temporada).
        episodes.firstOrNull { it.episode == episode }?.let {
            Log.d(TAG, "[$label] Episodio elegido (número exacto): S${it.season ?: 1}E${it.episode} \"${it.name}\"")
            return it
        }

        // 3. Extrae número desde el nombre del episodio si el scraper no pobló `Episode.episode`.
        episodes.firstOrNull { ep ->
            val nameNum = ep.name?.let { TitleMatcher.extractEpisodeNumberFromName(it) }
            nameNum == episode
        }?.let {
            Log.d(TAG, "[$label] Episodio elegido (regex en nombre): S${it.season ?: 1}E${it.episode} \"${it.name}\"")
            return it
        }

        // 4. Índice posicional 1-based como último recurso.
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

    /**
     * Compatibilidad de tipos tolerante: acepta AsianDrama ↔ TvSeries, Anime ↔ OVA ↔ TvSeries
     * y AnimeMovie ↔ Movie. Si el proveedor no especifica tipo (`null`), es neutro (0.0).
     */
    private fun computeTypeBonus(detail: CatalogDetail, resp: SearchResponse): Double {
        val respType = resp.type ?: return 0.0
        val compatible = when {
            detail.isMovie -> respType == TvType.Movie || respType == TvType.AnimeMovie
            detail.tvType == TvType.AsianDrama -> respType == TvType.AsianDrama || respType == TvType.TvSeries
            detail.tvType == TvType.Anime || detail.tvType == TvType.OVA ->
                respType == TvType.Anime || respType == TvType.OVA || respType == TvType.TvSeries
            else -> respType == TvType.TvSeries || respType == TvType.AsianDrama
        }
        return if (compatible) 0.04 else -0.05
    }

    /**
     * Resuelve la calidad real de un [ExtractorLink].
     * IMPORTANTE: en CloudStream `Qualities.Unknown.value == 400`, no `0`.
     */
    private fun resolveQuality(link: ExtractorLink): Pair<Int, Boolean> {
        val unknown = Qualities.Unknown.value
        val current = link.quality
        if (current > 0 && current != unknown) {
            return current to false
        }

        // Primero revisamos nombre y fuente (menos falsos positivos que el dominio de la URL).
        val metaText = "${link.name} ${link.source}".lowercase(Locale.ROOT)
        inferQualityFromText(metaText)?.let { return it to true }

        // Después revisamos la ruta y query de la URL (sin el esquema/host).
        val urlPath = link.url.substringAfter("://", link.url)
            .substringAfter("/", "")
            .lowercase(Locale.ROOT)
        if (urlPath.isNotEmpty()) {
            inferQualityFromText(urlPath)?.let { return it to true }
        }

        return unknown to false
    }

    private fun inferQualityFromText(text: String): Int? {
        return when {
            QUALITY_2160_REGEX.containsMatchIn(text) -> Qualities.P2160.value
            QUALITY_1440_REGEX.containsMatchIn(text) -> Qualities.P1440.value
            QUALITY_1080_REGEX.containsMatchIn(text) -> Qualities.P1080.value
            QUALITY_720_REGEX.containsMatchIn(text) -> Qualities.P720.value
            QUALITY_480_REGEX.containsMatchIn(text) -> Qualities.P480.value
            QUALITY_360_REGEX.containsMatchIn(text) -> Qualities.P360.value
            QUALITY_240_REGEX.containsMatchIn(text) -> Qualities.P240.value
            QUALITY_144_REGEX.containsMatchIn(text) -> Qualities.P144.value
            else -> null
        }
    }

    /**
     * Prioridad de emisión solicitada:
     * **1080p (0) → 720p (1) → 2160p/4K (2) → desconocida/auto (3) → 480p (4) → 360p o menor (5)**.
     */
    private fun qualityPriorityRank(quality: Int): Int {
        return when {
            quality == Qualities.Unknown.value || quality <= 0 -> 3
            quality == Qualities.P1080.value || quality in 1000..1199 -> 0
            quality == Qualities.P720.value || quality in 700..999 -> 1
            quality >= 1200 -> 2
            quality == Qualities.P480.value || quality in 401..699 -> 4
            else -> 5
        }
    }

    private fun isSlowOrBackup(link: ExtractorLink): Boolean {
        val text = "${link.name} ${link.source}".lowercase(Locale.ROOT)
        return SLOW_OR_BACKUP_REGEX.containsMatchIn(text)
    }

    private fun qualityLabel(quality: Int): String {
        return when (quality) {
            Qualities.Unknown.value, 0 -> "Auto/Unknown"
            Qualities.P2160.value -> "2160p"
            Qualities.P1440.value -> "1440p"
            Qualities.P1080.value -> "1080p"
            Qualities.P720.value -> "720p"
            Qualities.P480.value -> "480p"
            Qualities.P360.value -> "360p"
            Qualities.P240.value -> "240p"
            Qualities.P144.value -> "144p"
            else -> "${quality}p"
        }
    }

    companion object {
        private const val TAG = BaseCatalogProvider.TAG
        private const val MAX_SEARCH_QUERIES = 6
        private const val MAX_CANDIDATES_PER_PROVIDER = 3
        private const val SEARCH_TIMEOUT_MS = 14_000L
        private const val LOAD_TIMEOUT_MS = 15_000L
        private const val LOAD_LINKS_TIMEOUT_MS = 20_000L
        private const val POST_FIRST_LINK_WAIT_MS = 8_000L
        private const val GLOBAL_LOAD_LINKS_CAP_MS = 24_000L
        private const val WAIT_POLL_INTERVAL_MS = 150L
        private const val MIN_MATCH_SCORE = 0.50
        private const val EARLY_STOP_SCORE = 0.94
        private const val MATCH_CACHE_TTL_MS = 15L * 60L * 1000L
        private const val LOAD_CACHE_TTL_MS = 15L * 60L * 1000L

        private val QUALITY_2160_REGEX = Regex("""(?:^|[^a-z0-9])(?:2160p?|4k|uhd)(?:[^a-z0-9]|$)""")
        private val QUALITY_1440_REGEX = Regex("""(?:^|[^a-z0-9])(?:1440p?|2k|qhd)(?:[^a-z0-9]|$)""")
        private val QUALITY_1080_REGEX = Regex("""(?:^|[^a-z0-9])(?:1080p?|fhd|full\s*hd)(?:[^a-z0-9]|$)""")
        private val QUALITY_720_REGEX = Regex("""(?:^|[^a-z0-9])(?:720p?|hd)(?:[^a-z0-9]|$)""")
        private val QUALITY_480_REGEX = Regex("""(?:^|[^a-z0-9])(?:480p?|sd)(?:[^a-z0-9]|$)""")
        private val QUALITY_360_REGEX = Regex("""(?:^|[^a-z0-9])360p?(?:[^a-z0-9]|$)""")
        private val QUALITY_240_REGEX = Regex("""(?:^|[^a-z0-9])240p?(?:[^a-z0-9]|$)""")
        private val QUALITY_144_REGEX = Regex("""(?:^|[^a-z0-9])144p?(?:[^a-z0-9]|$)""")
        private val SLOW_OR_BACKUP_REGEX = Regex("""\b(?:backup|respaldo|mirror|lento|slow|alt)\b""")
    }
}
