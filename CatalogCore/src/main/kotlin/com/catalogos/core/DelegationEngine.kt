package com.catalogos.core

import android.util.Log
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.atomic.AtomicInteger

class DelegationEngine(private val classifier: ProviderClassifier) {
    private class Attempt(val api: MainAPI, val priority: Int, val label: String) {
        val count = AtomicInteger()
        @Volatile var stage = "busqueda"
    }

    private sealed class Event {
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
        val detail = withTimeoutOrNull(PROVIDER_MS) { fallbackDetailLoader(payload) } ?: return false
        val queries = TitleMatcher.buildSearchQueries(detail, maxQueries = 6)
        val targets = TitleMatcher.buildTargetTitles(detail)
        if (queries.isEmpty() || targets.isEmpty()) return false
        val episode = "S${payload.season}E${payload.episode}"
        val pending = classifier.getAllowedProviders().filterNot { classifier.isSelfOrCatalogProvider(it) }
            .distinctBy { ProviderClassifier.providerKey(it) }
            .map { Attempt(it, priority(it.name, detail.tvType), "[${it.name}] $episode") }
            .sortedBy { it.priority }.toMutableSet()
        val events = Channel<Event>(Channel.UNLIMITED)
        // Un scraper puede bloquear un hilo sin cooperar con cancel(). El consumidor
        // tiene su propio plazo y es el único que llama a CloudStream.
        val workers = CoroutineScope(Dispatchers.IO)
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000L
        fun report(a: Attempt, status: String) {
            Log.d(TAG, "${a.label} fin=$status fase=${a.stage} ms=${elapsed()} enlaces=${a.count.get()}")
        }
        val sent = mutableSetOf<String>()
        val subs = mutableSetOf<String>()
        val batch = mutableListOf<Event.Video>()
        fun flush(includeBackups: Boolean) {
            val ready = batch.filter { includeBackups || linkRank(it.link) < 2 }
                .sortedWith(compareBy<Event.Video> { linkRank(it.link) }
                    .thenBy { it.attempt.priority }.thenBy { qualityPriorityRank(it.link.quality) })
            batch.removeAll(ready.toSet())
            for (video in ready) {
                if (sent.add(video.link.url.trim())) {
                    Log.d(TAG, "${video.attempt.label} emitido orden=${sent.size} rango=${linkRank(video.link)} ms=${elapsed()}")
                    callback(video.link)
                }
            }
        }
        var deadline = PROVIDER_MS
        var flushAt = Long.MAX_VALUE
        try {
            for (a in pending) {
                workers.launch {
                    var status = "ok"
                    try {
                        val done = withTimeoutOrNull(PROVIDER_MS) {
                            resolve(a, queries, targets, detail, payload, isCasting, events)
                            true
                        }
                        if (done == null) status = "timeout"
                        else if (a.count.get() == 0) status = "sin_enlaces"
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
                if (now >= deadline) break
                if (now >= flushAt) {
                    flush(false)
                    flushAt = Long.MAX_VALUE
                }
                val event = select<Event?> {
                    events.onReceive { it }
                    onTimeout(minOf(deadline, flushAt) - now) { null }
                } ?: continue
                when (event) {
                    is Event.Done -> {
                        pending.remove(event.attempt)
                        report(event.attempt, event.status)
                    }
                    is Event.Subtitle -> if (subs.add(event.file.url.trim())) subtitleCallback(event.file)
                    is Event.Video -> {
                        batch.add(event)
                        if (linkRank(event.link) < 2) {
                            val grace = if (event.attempt.priority > 0 && pending.any { it.priority == 0 }) {
                                PREFERRED_GRACE_MS
                            } else GRACE_MS
                            deadline = minOf(deadline, elapsed() + grace)
                            flushAt = minOf(flushAt, elapsed() + BATCH_MS)
                        }
                    }
                }
            }
        } finally {
            events.cancel()
            workers.cancel()
            for (a in pending) report(a, if (elapsed() >= PROVIDER_MS) "timeout" else "cancelado")
        }
        currentCoroutineContext().ensureActive()
        flush(true)
        Log.d(TAG, "$episode FIN ms=${elapsed()} enlacesUnicos=${sent.size}")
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
        for (query in queries) {
            currentCoroutineContext().ensureActive()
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
                    val loaded = a.api.load(url)
                    currentCoroutineContext().ensureActive()
                    if (loaded == null) {
                        Log.d(TAG, "${a.label} ficha_vacia")
                        continue
                    }
                    if (!matches(a, query, targets, detail, loaded.name, loaded.type, loaded.year)) continue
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
                    a.stage = "loadLinks"
                    val context = currentCoroutineContext()
                    val returned = a.api.loadLinks(data, casting, { sub ->
                        if (context.isActive) events.trySend(Event.Subtitle(sub))
                    }, { link ->
                        if (context.isActive && link.url.isNotBlank()) {
                            val (quality, inferred) = resolveQuality(link)
                            if (inferred) link.quality = quality
                            a.count.incrementAndGet()
                            events.trySend(Event.Video(a, link))
                        }
                    })
                    Log.d(TAG, "${a.label} loadLinks=$returned enlaces=${a.count.get()}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "${a.label} ${a.stage} error=${e.javaClass.simpleName}")
                }
                if (a.count.get() > 0) return
                a.stage = "busqueda"
            }
        }
    }

    private suspend fun search(a: Attempt, query: String): List<SearchResponse> {
        for (paged in listOf(true, false)) {
            try {
                val result = withTimeoutOrNull(SEARCH_MS) {
                    if (paged) a.api.search(query, 1)?.items.orEmpty() else a.api.search(query).orEmpty()
                }
                if (result == null) {
                    Log.d(TAG, "${a.label} buscado=${safe(query)} -> timeout_busqueda")
                    break
                }
                if (result.isNotEmpty()) return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "${a.label} buscado=${safe(query)} -> error=${e.javaClass.simpleName}")
            }
        }
        return emptyList()
    }

    private fun safe(text: String) = text.substringBefore('?').substringBefore("://")
        .substringBefore('#').replace('\n', ' ').replace('\r', ' ').take(100)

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
        val reason = TitleMatcher.junkReason(name) ?: when {
            score < 1.0 -> "titulo"
            !compatible -> "tipo"
            detail.year != null && listOfNotNull(actualYear, embeddedYear).any {
                kotlin.math.abs(detail.year - it) > 1
            } -> "año"
            else -> null
        }
        Log.d(TAG, "${a.label} ${a.stage} buscado=${safe(query)} -> ${safe(name)} score=$score tipo=$type año=$actualYear " +
            (reason?.let { "descartado=$it" } ?: "aceptado"))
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

    private fun pickEpisode(label: String, episodes: List<Episode>, season: Int, episode: Int): Episode? {
        val match = episodes.firstOrNull { ep ->
            val (namedSeason, namedNumber) = TitleMatcher.episodeNumbers(ep.name.orEmpty())
            if (ep.season != null && namedSeason != null && ep.season != namedSeason) return@firstOrNull false
            if (ep.episode != null && namedNumber != null && ep.episode != namedNumber) return@firstOrNull false
            val actualSeason = ep.season ?: namedSeason ?: 1
            val number = ep.episode ?: namedNumber
            actualSeason == season && number == episode && ep.data.isNotBlank()
        }
        Log.d(TAG, "[$label] episodio=S${season}E$episode disponibles=${episodes.size} encontrado=${match != null}")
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
        private const val PROVIDER_MS = 8_000L
        private const val SEARCH_MS = 2_500L
        private const val GRACE_MS = 2_500L
        private const val PREFERRED_GRACE_MS = 4_000L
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
