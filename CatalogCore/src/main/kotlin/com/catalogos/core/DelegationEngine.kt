package com.catalogos.core

import android.util.Log
import com.catalogos.core.ProviderTrace.Companion.safe
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class DelegationEngine(private val classifier: ProviderClassifier) {
    // La instancia vive durante la sesión del catálogo. No persistir capacidades en ajustes.
    private val simpleUnsupported = ConcurrentHashMap<String, Boolean>()
    private val sessionCache = CatalogCache(maxEntries = 100)

    // Un solo escritor (el proveedor). El recolector lee una instantánea incluso si
    // el extractor bloquea su hilo y no responde a la cancelación de la corrutina.
    private data class Timing(
        val started: Long,
        val extracting: Boolean = false,
        val previousExtractionMs: Long = 0,
        val since: Long = started
    ) {
        fun extractionMs(now: Long) = previousExtractionMs + if (extracting) now - since else 0L
        fun discoveryMs(now: Long) = now - started - extractionMs(now)
        fun deadline(split: Boolean): Long = when {
            !split -> started + SEARCH_LOAD_MS
            extracting -> since + EXTRACTION_MS - previousExtractionMs
            else -> started + SEARCH_LOAD_MS + previousExtractionMs
        }
    }

    private class Attempt(val api: MainAPI, val priority: Int, val label: String, val split: Boolean) {
        val count = AtomicInteger()
        @Volatile var firstLinkMs: Long? = null
        val trace = ProviderTrace(label)
        lateinit var job: Job
        @Volatile var timing = Timing(nowMs())
        @Volatile var stage = "busqueda"

        fun switchPhase(extracting: Boolean, events: Channel<Event>) {
            val now = nowMs()
            val previous = timing
            if (now >= previous.deadline(split)) throw PhaseTimeout()
            timing = Timing(previous.started, extracting, previous.extractionMs(now), now)
            if (split) events.trySend(Event.PhaseChanged)
        }
    }

    private class PhaseTimeout : CancellationException("phase timeout")

    private sealed class Event {
        object PhaseChanged : Event()
        class Video(val attempt: Attempt, val link: ExtractorLink) : Event()
        class Subtitle(val file: SubtitleFile) : Event()
        class Done(val attempt: Attempt, val status: String) : Event()
    }

    private fun priority(name: String, type: TvType): Int {
        if (type != TvType.AsianDrama) return 0
        val key = ProviderClassifier.normalizeKey(name)
        return when {
            "doramaslatinox" in key || "doramasyt" in key -> 0
            "kimera" in key -> 2
            else -> 1
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun delegateLoadLinks(
        payload: PlaybackPayload,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        fallbackDetailLoader: suspend (PlaybackPayload) -> CatalogDetail?
    ): Boolean {
        // Incluso los payloads antiguos deben pasar por la validación actual.
        val detail = withTimeoutOrNull(SEARCH_LOAD_MS) { fallbackDetailLoader(payload) } ?: return false
        val split = detail.tvType == TvType.AsianDrama
        val queries = TitleMatcher.buildSearchQueries(detail, maxQueries = 6)
        val targets = TitleMatcher.buildTargetTitles(detail)
        if (queries.isEmpty() || targets.isEmpty()) return false
        val episode = "S${payload.season}E${payload.episode}"
        val session = System.nanoTime()
        val request = "$episode catalogo=${payload.catalogId} id=${detail.id} tipoObjetivo=${detail.tvType} intento=$session"
        val pending = classifier.getAllowedProviders().filterNot { classifier.isSelfOrCatalogProvider(it) }
            .distinctBy { ProviderClassifier.providerKey(it) }
            .map { Attempt(it, priority(it.name, detail.tvType), "[${it.name}] $request", split) }
            .sortedBy { it.priority }.toMutableSet()
        val events = Channel<Event>(Channel.UNLIMITED)
        // Un scraper puede bloquear un hilo sin cooperar con cancel(). El consumidor
        // tiene su propio plazo y es el único que llama a CloudStream.
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val start = nowMs()
        fun elapsed() = nowMs() - start
        fun report(a: Attempt, status: String) {
            val t = a.timing
            val now = nowMs()
            val reason = if (status != "timeout") "" else when {
                !split -> " limite=total_${SEARCH_LOAD_MS}ms"
                t.extracting -> " limite=loadLinks_${EXTRACTION_MS}ms"
                else -> " limite=search+load_${SEARCH_LOAD_MS}ms"
            }
            a.trace.closePending(status)
            Log.d(TAG, "${a.label} fin=$status fase=${a.stage} ms=${now - t.started} " +
                "searchLoadMs=${t.discoveryMs(now)} loadLinksMs=${t.extractionMs(now)} primerLinkMs=${a.firstLinkMs ?: "-"} enlaces=${a.count.get()} " +
                "${a.trace.counts()}$reason")
        }
        val sent = mutableSetOf<String>()
        var firstEmittedMs: Long? = null
        val subs = mutableSetOf<String>()
        val batch = mutableListOf<Event.Video>()
        var deadline = Long.MAX_VALUE
        fun flush(includeBackups: Boolean) {
            val ready = batch.filter { includeBackups || linkRank(it.link) < 2 }
                .sortedWith(compareBy<Event.Video> { linkRank(it.link) }
                    .thenBy { it.attempt.priority }.thenBy { qualityPriorityRank(it.link.quality) })
            batch.removeAll(ready.toSet())
            for (video in ready) {
                if (sent.add(video.link.url.trim())) {
                    if (firstEmittedMs == null) firstEmittedMs = elapsed()
                    callback(video.link)
                    if (split && sent.size == 1 && !includeBackups) {
                        deadline = elapsed() + GRACE_MS
                        Log.d(TAG, "${video.attempt.label} graciaMs=$GRACE_MS cierreMs=$deadline")
                    }
                }
            }
        }
        var flushAt = Long.MAX_VALUE
        try {
            for (a in pending) {
                a.job = workers.launch {
                    var status = "ok"
                    try {
                        resolve(a, queries, targets, detail, payload, isCasting, events)
                        if (nowMs() >= a.timing.deadline(split)) status = "timeout"
                        else if (a.count.get() == 0) status = "sin_enlaces"
                    } catch (_: PhaseTimeout) {
                        status = "timeout"
                    } catch (e: CancellationException) {
                        status = "cancelado"
                        throw e
                    } catch (e: Throwable) {
                        status = e.javaClass.simpleName
                    } finally {
                        events.trySend(Event.Done(a, status))
                    }
                }
            }
            while (pending.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val now = elapsed()
                if (now >= deadline) {
                    Log.d(TAG, "$request cierre=gracia ms=$now pendientes=${pending.size}")
                    break
                }
                // El límite pertenece a cada proveedor. Un extractor activo no
                // consume el presupuesto de búsqueda de otro ni el de su próxima ficha.
                for (a in pending.filter { nowMs() >= it.timing.deadline(split) }) {
                    pending.remove(a)
                    a.job.cancel()
                    report(a, "timeout")
                }
                if (pending.isEmpty()) break
                if (now >= flushAt) {
                    flush(false)
                    flushAt = Long.MAX_VALUE
                }
                val nextExpiry = pending.minOf { it.timing.deadline(split) } - start
                val event = select<Event?> {
                    events.onReceive { it }
                    onTimeout(minOf(deadline, flushAt, nextExpiry) - elapsed()) { null }
                } ?: continue
                when (event) {
                    Event.PhaseChanged -> continue
                    is Event.Done -> {
                        if (pending.remove(event.attempt)) report(event.attempt, event.status)
                    }
                    is Event.Subtitle -> if (subs.add(event.file.url.trim())) subtitleCallback(event.file)
                    is Event.Video -> {
                        batch.add(event)
                        if (linkRank(event.link) < 2) {
                            if (!split) deadline = minOf(deadline, elapsed() + GRACE_MS)
                            flushAt = minOf(flushAt, elapsed() + BATCH_MS)
                        }
                    }
                }
            }
        } finally {
            events.cancel()
            workers.cancel()
            for (a in pending) report(a, "cancelado")
        }
        currentCoroutineContext().ensureActive()
        flush(true)
        Log.d(TAG, "$episode FIN ms=${elapsed()} primerLinkMs=${firstEmittedMs ?: "-"} enlacesUnicos=${sent.size} intento=$session")
        return sent.isNotEmpty()
    }

    private fun linkRank(link: ExtractorLink): Int {
        val path = link.url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        if (SLOW_OR_BACKUP_REGEX.containsMatchIn("${link.name} ${link.source} $path".lowercase(Locale.ROOT))) return 2
        return if (path.endsWith(".m3u8") || path.endsWith(".mp4")) 0 else 1
    }

    private suspend fun resolve(
        a: Attempt, queries: List<String>, targets: List<String>, detail: CatalogDetail,
        payload: PlaybackPayload, casting: Boolean, events: Channel<Event>
    ) {
        val tried = mutableSetOf<String>()
        val providerKey = ProviderClassifier.providerKey(a.api)
        var seriesFound = false
        val language = a.api.lang.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val latinOnly = language in LATIN_PROVIDER_LANGUAGES
        for (query in queries) {
            currentCoroutineContext().ensureActive()
            if (seriesFound) break
            if (TitleMatcher.isOnlyNonLatinScript(query)) {
                if (a.split && query.any { it in '\uAC00'..'\uD7A3' } &&
                    queries.any { !TitleMatcher.isOnlyNonLatinScript(it) }) continue
                if (latinOnly) {
                    Log.d(TAG, "${a.label} fase=search omitido=escritura_no_latina lang=$language")
                    continue
                }
                if (a.split) {
                    val codes = buildString {
                        var i = 0
                        while (i < query.length && i < 48) {
                            val cp = query.codePointAt(i)
                            append(" U+").append(cp.toString(16).uppercase(Locale.ROOT))
                            i += Character.charCount(cp)
                        }
                    }
                    Log.d(TAG, "${a.label} consultaOriginal=$codes")
                }
            }
            a.stage = "busqueda"
            val results = search(a, query)
            if (results.isEmpty()) Log.d(TAG, "${a.label} buscado=${safe(query)} -> sin_resultados")
            for (r in results) {
                a.stage = "busqueda"
                currentCoroutineContext().ensureActive()
                val year = when (r) {
                    is MovieSearchResponse -> r.year
                    is TvSeriesSearchResponse -> r.year
                    is AnimeSearchResponse -> r.year
                    else -> null
                }
                if (!matches(a, query, targets, detail, r.name, r.type, year)) continue
                val url = r.url.trim()
                if (url.isEmpty() || !tried.add(url)) continue
                try {
                    a.stage = "ficha"
                    val loadKey = "load:$providerKey:$url"
                    // Una ficha anterior puede no incluir todavía el episodio nuevo.
                    val cached = sessionCache.get<LoadResponse>(loadKey)?.takeUnless {
                        it is TvSeriesLoadResponse &&
                            pickEpisode(null, it.episodes, payload.season, payload.episode) == null
                    }
                    val loaded = cached ?: a.trace.trace("load", query, "candidato=${safe(r.name)}", {
                        if (it == null) "estado=vacio" else "estado=ok tipo=${it.type}"
                    }) { a.api.load(url) }
                    currentCoroutineContext().ensureActive()
                    if (loaded == null) {
                        Log.d(TAG, "${a.label} ficha_vacia")
                        continue
                    }
                    if (!matches(a, query, targets, detail, loaded.name, loaded.type, loaded.year)) continue
                    if (a.split && (loaded is TvSeriesLoadResponse || loaded is AnimeLoadResponse)) seriesFound = true
                    val data = when {
                        detail.isMovie && loaded is MovieLoadResponse -> loaded.dataUrl
                        !detail.isMovie && loaded is TvSeriesLoadResponse ->
                            pickEpisode(a.label, loaded.episodes, payload.season, payload.episode)?.data
                        loaded is AnimeLoadResponse && (!detail.isMovie || loaded.type == TvType.AnimeMovie) ->
                            pickAnimeEpisode(a.label, loaded.episodes, payload.season, payload.episode)?.data
                        else -> null
                    }
                    if (data.isNullOrBlank()) {
                        Log.d(TAG, "${a.label} descartado=episodio_ausente_o_formato_incompatible")
                        continue
                    }
                    if (cached == null && loaded is TvSeriesLoadResponse) sessionCache.put(loadKey, loaded)
                    a.stage = "loadLinks"
                    a.switchPhase(true, events)
                    val t = a.timing
                    val context = currentCoroutineContext()
                    a.trace.trace("loadLinks", query, "margenMs=${t.deadline(a.split) - t.since}", {
                        "primerLinkMs=${a.firstLinkMs ?: "-"} enlaces=${a.count.get()} retorno=$it"
                    }) {
                        a.api.loadLinks(data, casting, { sub ->
                            if (context.isActive) events.trySend(Event.Subtitle(sub))
                        }, { link ->
                            if (context.isActive && nowMs() < t.deadline(a.split) && link.url.isNotBlank()) {
                                val (quality, inferred) = resolveQuality(link)
                                if (inferred) link.quality = quality
                                if (a.count.incrementAndGet() == 1) a.firstLinkMs = t.extractionMs(nowMs())
                                events.trySend(Event.Video(a, link))
                                a.trace.linkInfo(link)
                            }
                        })
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val reason = if (e.message == "Failed to decrypt with all IVs") " descifrado_fallido" else ""
                    Log.w(TAG, "${a.label} fase=${a.stage} error=${e.javaClass.name}$reason")
                }
                currentCoroutineContext().ensureActive()
                if (a.count.get() > 0) return
                if (a.timing.extracting) a.switchPhase(false, events)
                a.stage = "busqueda"
            }
        }
    }

    private suspend fun search(a: Attempt, query: String): List<SearchResponse> {
        val key = ProviderClassifier.providerKey(a.api)
        val cacheKey = "search:$key:$query"
        sessionCache.get<List<SearchResponse>>(cacheKey)?.let { return it }
        var completedEmpty = false
        for (paged in listOf(true, false)) {
            currentCoroutineContext().ensureActive()
            if (!paged && simpleUnsupported.containsKey(key)) {
                Log.d(TAG, "${a.label} buscado=${safe(query)} modo=simple omitido=no_implementado_sesion")
                continue
            }
            val mode = if (paged) "paginada pagina=1" else "simple"
            try {
                val result = a.trace.trace("search", query, "modo=$mode limiteMs=$SEARCH_MS", {
                    if (it == null) "estado=timeout" else "resultados=${it.size}"
                }) {
                    withTimeoutOrNull(SEARCH_MS) {
                        if (paged) a.api.search(query, 1)?.items.orEmpty() else a.api.search(query).orEmpty()
                    }
                }
                if (result == null) return emptyList()
                if (result.isNotEmpty()) {
                    sessionCache.put(cacheKey, result.toList())
                    return result
                }
                completedEmpty = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: NotImplementedError) {
                if (!paged) simpleUnsupported[key] = true
                Log.d(TAG, "${a.label} buscado=${safe(query)} modo=$mode omitido=NotImplementedError")
            } catch (e: Throwable) {
                Log.w(TAG, "${a.label} buscado=${safe(query)} -> error=${e.javaClass.simpleName}")
                completedEmpty = false
            }
        }
        if (completedEmpty) sessionCache.put(cacheKey, emptyList<SearchResponse>(), 30_000L)
        return emptyList()
    }

    private fun matches(
        a: Attempt, query: String, targets: List<String>, detail: CatalogDetail,
        name: String, type: TvType?, year: Int?
    ): Boolean {
        val score = TitleMatcher.scoreMatch(targets, name)
        val embeddedYear = TitleMatcher.extractYear(name)?.takeUnless { candidate ->
            targets.any { TitleMatcher.extractYear(it) == candidate }
        }
        val actualYear = year?.takeIf { it > 0 } ?: embeddedYear
        val compatible = when {
            type == null -> a.stage == "busqueda"
            detail.isMovie -> type == TvType.Movie || type == TvType.AnimeMovie
            detail.tvType == TvType.Anime || detail.tvType == TvType.OVA ->
                type == TvType.Anime || type == TvType.OVA || type == TvType.TvSeries
            else -> type == TvType.TvSeries || type == TvType.AsianDrama
        }
        val verifyType = !compatible && a.stage == "busqueda" && score == 1.0
        val reason = TitleMatcher.junkReason(name) ?: when {
            score < 1.0 -> "titulo"
            !compatible && !verifyType -> "tipo"
            detail.year != null && listOfNotNull(actualYear, embeddedYear).any {
                kotlin.math.abs(detail.year - it) > 1
            } -> "año"
            else -> null
        }
        val result = when {
            reason != null -> "descartado=$reason"
            verifyType -> "verificar_tipo=load"
            else -> "aceptado"
        }
        Log.d(TAG, "${a.label} ${a.stage} buscado=${safe(query)} -> ${safe(name)} score=$score tipo=$type año=$actualYear $result")
        return reason == null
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

    private fun pickEpisode(label: String?, episodes: List<Episode>, season: Int, episode: Int): Episode? {
        val match = episodes.firstOrNull { ep ->
            val (namedSeason, namedNumber) = TitleMatcher.episodeNumbers(ep.name.orEmpty())
            if (ep.season != null && namedSeason != null && ep.season != namedSeason) return@firstOrNull false
            if (ep.episode != null && namedNumber != null && ep.episode != namedNumber) return@firstOrNull false
            val actualSeason = ep.season ?: namedSeason ?: 1
            val number = ep.episode ?: namedNumber
            actualSeason == season && number == episode && ep.data.isNotBlank()
        }
        if (label != null) Log.d(TAG, "$label episodio=S${season}E$episode disponibles=${episodes.size} encontrado=${match != null}")
        return match
    }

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

    companion object {
        private const val TAG = BaseCatalogProvider.TAG
        private fun nowMs() = System.nanoTime() / 1_000_000L
        private const val SEARCH_LOAD_MS = 8_000L
        private const val EXTRACTION_MS = 10_000L
        private val LATIN_PROVIDER_LANGUAGES = setOf("es", "spa", "lat", "latino", "español")
        private const val SEARCH_MS = 2_500L
        private const val GRACE_MS = 2_500L
        private const val BATCH_MS = 250L
        private val QUALITY_2160_REGEX = Regex("""(?:^|[^a-z0-9])(?:2160p?|4k|uhd)(?:[^a-z0-9]|$)""")
        private val QUALITY_1440_REGEX = Regex("""(?:^|[^a-z0-9])(?:1440p?|2k|qhd)(?:[^a-z0-9]|$)""")
        private val QUALITY_1080_REGEX = Regex("""(?:^|[^a-z0-9])(?:1080p?|fhd|full\s*hd)(?:[^a-z0-9]|$)""")
        private val QUALITY_720_REGEX = Regex("""(?:^|[^a-z0-9])(?:720p?|hd)(?:[^a-z0-9]|$)""")
        private val QUALITY_480_REGEX = Regex("""(?:^|[^a-z0-9])(?:480p?|sd)(?:[^a-z0-9]|$)""")
        private val QUALITY_360_REGEX = Regex("""(?:^|[^a-z0-9])360p?(?:[^a-z0-9]|$)""")
        private val QUALITY_240_REGEX = Regex("""(?:^|[^a-z0-9])240p?(?:[^a-z0-9]|$)""")
        private val QUALITY_144_REGEX = Regex("""(?:^|[^a-z0-9])144p?(?:[^a-z0-9]|$)""")
        private val SLOW_OR_BACKUP_REGEX = Regex("""\b(?:backup|respaldo|mirror|lento|slow|alt|webview|captcha|altcha|recaptcha|popup|doodstream|streamtape)\b""")
    }
}
