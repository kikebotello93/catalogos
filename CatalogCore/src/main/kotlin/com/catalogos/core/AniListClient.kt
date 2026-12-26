package com.catalogos.core

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Calendar
import java.util.Locale

/**
 * Cliente GraphQL público para AniList (`https://graphql.anilist.co`).
 *
 * No utiliza autenticación interna, AccountManager ni tokens privados de la app huésped.
 * Si el usuario configura opcionalmente su nombre de usuario público en ajustes,
 * consulta sus listas públicas `CURRENT` (Viendo) y `PLANNING` (Planificando).
 */
class AniListClient(
    private val mapper: ObjectMapper,
    private val cache: CatalogCache,
    private val cacheTtlMs: Long
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun getGenres(): List<CatalogGenre> {
        return cache.getOrLoad("anilist:genres", cacheTtlMs * 8) {
            val query = "query { GenreCollection }"
            val root = postGraphQL(query, emptyMap()) ?: return@getOrLoad null
            val list = root.path("data").path("GenreCollection")
            if (!list.isArray) return@getOrLoad null
            list.mapNotNull { node ->
                val raw = node.asText("").trim()
                if (raw.isEmpty() || raw.equals("Hentai", ignoreCase = true)) {
                    null
                } else {
                    CatalogGenre(id = raw, name = translateGenre(raw))
                }
            }
        } ?: emptyList()
    }

    suspend fun getSectionPage(
        queryKey: String,
        page: Int,
        pageSize: Int,
        username: String
    ): CatalogPage {
        val cacheKey = "anilist:section:$queryKey:$page:$pageSize:$username"
        return cache.getOrLoad(cacheKey, cacheTtlMs) {
            when {
                queryKey == "USER_CURRENT" -> fetchUserList(username, "CURRENT", page, pageSize)
                queryKey == "USER_PLANNING" -> fetchUserList(username, "PLANNING", page, pageSize)
                queryKey.startsWith("GENRE:") -> {
                    val genre = queryKey.removePrefix("GENRE:")
                    fetchMediaPage(
                        page = page,
                        pageSize = pageSize,
                        sort = listOf("POPULARITY_DESC", "SCORE_DESC"),
                        genres = listOf(genre)
                    )
                }
                queryKey == "AIRING" -> {
                    val (season, seasonYear) = currentSeasonAndYear()
                    fetchMediaPage(
                        page = page,
                        pageSize = pageSize,
                        sort = listOf("POPULARITY_DESC", "TRENDING_DESC"),
                        status = "RELEASING",
                        season = season,
                        seasonYear = seasonYear
                    ).let { res ->
                        if (res.items.isNotEmpty() || page > 1) res
                        else fetchMediaPage(
                            page = page,
                            pageSize = pageSize,
                            sort = listOf("POPULARITY_DESC"),
                            status = "RELEASING"
                        )
                    }
                }
                queryKey == "TRENDING" -> fetchMediaPage(
                    page = page,
                    pageSize = pageSize,
                    sort = listOf("TRENDING_DESC", "POPULARITY_DESC")
                )
                queryKey == "POPULAR" -> fetchMediaPage(
                    page = page,
                    pageSize = pageSize,
                    sort = listOf("POPULARITY_DESC")
                )
                queryKey == "TOP_RATED" -> fetchMediaPage(
                    page = page,
                    pageSize = pageSize,
                    sort = listOf("SCORE_DESC", "POPULARITY_DESC")
                )
                queryKey == "MOVIES" -> fetchMediaPage(
                    page = page,
                    pageSize = pageSize,
                    sort = listOf("POPULARITY_DESC", "SCORE_DESC"),
                    formatIn = listOf("MOVIE")
                )
                else -> fetchMediaPage(
                    page = page,
                    pageSize = pageSize,
                    sort = listOf("TRENDING_DESC")
                )
            }
        } ?: CatalogPage(emptyList(), false)
    }

    suspend fun search(queryText: String, page: Int = 1, pageSize: Int = 20): CatalogPage {
        val clean = TitleMatcher.cleanQuery(queryText)
        if (clean.isEmpty()) return CatalogPage(emptyList(), false)
        val cacheKey = "anilist:search:${clean.lowercase(Locale.ROOT)}:$page:$pageSize"
        return cache.getOrLoad(cacheKey, cacheTtlMs) {
            fetchMediaPage(
                page = page,
                pageSize = pageSize,
                sort = listOf("SEARCH_MATCH", "POPULARITY_DESC"),
                search = clean
            )
        } ?: CatalogPage(emptyList(), false)
    }

    suspend fun getDetail(anilistId: Int): CatalogDetail? {
        if (anilistId <= 0) return null
        val cacheKey = "anilist:detail:$anilistId"
        return cache.getOrLoad(cacheKey, cacheTtlMs) {
            val gql = """
                query (${"$"}id: Int) {
                  Media(id: ${"$"}id, type: ANIME) {
                    id
                    type
                    countryOfOrigin
                    idMal
                    format
                    status
                    episodes
                    duration
                    seasonYear
                    startDate { year }
                    averageScore
                    description(asHtml: false)
                    genres
                    synonyms
                    title {
                      romaji
                      english
                      native
                      userPreferred
                    }
                    coverImage { extraLarge large }
                    bannerImage
                    trailer { id site }
                    nextAiringEpisode { episode airingAt }
                    characters(sort: [ROLE, RELEVANCE], page: 1, perPage: 12) {
                      edges {
                        role
                        node {
                          name { full }
                          image { large }
                        }
                      }
                    }
                    recommendations(sort: RATING_DESC, page: 1, perPage: 12) {
                      nodes {
                        mediaRecommendation {
                          id
                          type
                          countryOfOrigin
                          format
                          seasonYear
                          averageScore
                          popularity
                          title { romaji english native userPreferred }
                          coverImage { extraLarge large }
                          bannerImage
                        }
                      }
                    }
                  }
                }
            """.trimIndent()
            val root = postGraphQL(gql, mapOf("id" to anilistId)) ?: return@getOrLoad null
            val media = root.path("data").path("Media")
            if (media.isMissingNode || media.isNull) return@getOrLoad null
            parseDetail(media)
        }
    }

    suspend fun getDetailFromUrl(urlOrId: String): CatalogDetail? {
        val id = ProviderClassifier.extractNumericId(urlOrId)?.toIntOrNull() ?: return null
        return getDetail(id)
    }

    private suspend fun fetchUserList(
        username: String,
        status: String,
        page: Int,
        pageSize: Int
    ): CatalogPage {
        if (username.isBlank() || page > 1) return CatalogPage(emptyList(), false)
        val gql = """
            query (${"$"}userName: String, ${"$"}status: MediaListStatus) {
              MediaListCollection(userName: ${"$"}userName, type: ANIME, status: ${"$"}status, sort: [UPDATED_TIME_DESC]) {
                lists {
                  entries {
                    media {
                      id
                      type
                      countryOfOrigin
                      format
                      seasonYear
                      startDate { year }
                      averageScore
                      popularity
                      isAdult
                      title { romaji english native userPreferred }
                      coverImage { extraLarge large }
                      bannerImage
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val root = postGraphQL(gql, mapOf("userName" to username, "status" to status))
            ?: return CatalogPage(emptyList(), false)
        val lists = root.path("data").path("MediaListCollection").path("lists")
        if (!lists.isArray) return CatalogPage(emptyList(), false)

        val seen = LinkedHashSet<String>()
        val items = mutableListOf<CatalogItem>()
        for (listNode in lists) {
            val entries = listNode.path("entries")
            if (!entries.isArray) continue
            for (entry in entries) {
                val media = entry.path("media")
                if (media.isMissingNode || media.path("isAdult").asBoolean(false)) continue
                val item = parseItem(media) ?: continue
                if (seen.add(item.id)) {
                    items.add(item)
                }
                if (items.size >= pageSize * 2) break
            }
        }
        return CatalogPage(items = items, hasNext = false)
    }

    private suspend fun fetchMediaPage(
        page: Int,
        pageSize: Int,
        sort: List<String>,
        search: String? = null,
        status: String? = null,
        season: String? = null,
        seasonYear: Int? = null,
        genres: List<String>? = null,
        formatIn: List<String>? = null
    ): CatalogPage {
        val variables = linkedMapOf<String, Any>(
            "page" to page,
            "perPage" to pageSize,
            "sort" to sort
        )
        if (!search.isNullOrBlank()) variables["search"] = search
        if (!status.isNullOrBlank()) variables["status"] = status
        if (!season.isNullOrBlank()) variables["season"] = season
        if (seasonYear != null) variables["seasonYear"] = seasonYear
        if (!genres.isNullOrEmpty()) variables["genreIn"] = genres
        if (!formatIn.isNullOrEmpty()) variables["formatIn"] = formatIn

        val varDecls = mutableListOf(
            "\$page: Int",
            "\$perPage: Int",
            "\$sort: [MediaSort]"
        )
        val filters = mutableListOf(
            "type: ANIME",
            "countryOfOrigin: \"JP\"",
            "isAdult: false",
            "sort: \$sort"
        )
        if (variables.containsKey("search")) {
            varDecls.add("\$search: String")
            filters.add("search: \$search")
        }
        if (variables.containsKey("status")) {
            varDecls.add("\$status: MediaStatus")
            filters.add("status: \$status")
        }
        if (variables.containsKey("season")) {
            varDecls.add("\$season: MediaSeason")
            filters.add("season: \$season")
        }
        if (variables.containsKey("seasonYear")) {
            varDecls.add("\$seasonYear: Int")
            filters.add("seasonYear: \$seasonYear")
        }
        if (variables.containsKey("genreIn")) {
            varDecls.add("\$genreIn: [String]")
            filters.add("genre_in: \$genreIn")
        }
        if (variables.containsKey("formatIn")) {
            varDecls.add("\$formatIn: [MediaFormat]")
            filters.add("format_in: \$formatIn")
        }

        val gql = """
            query (${varDecls.joinToString(", ")}) {
              Page(page: ${"$"}page, perPage: ${"$"}perPage) {
                pageInfo { hasNextPage }
                media(${filters.joinToString(", ")}) {
                  id
                  type
                  countryOfOrigin
                  format
                  seasonYear
                  startDate { year }
                  averageScore
                  popularity
                  title { romaji english native userPreferred }
                  coverImage { extraLarge large }
                  bannerImage
                }
              }
            }
        """.trimIndent()

        val root = postGraphQL(gql, variables) ?: return CatalogPage(emptyList(), false)
        val pageNode = root.path("data").path("Page")
        val hasNext = pageNode.path("pageInfo").path("hasNextPage").asBoolean(false)
        val mediaArr = pageNode.path("media")
        val items = if (mediaArr.isArray) mediaArr.mapNotNull { parseItem(it) } else emptyList()
        return CatalogPage(items = items, hasNext = hasNext)
    }

    private suspend fun postGraphQL(query: String, variables: Map<String, Any>): JsonNode? {
        return try {
            val payload = mapper.writeValueAsString(
                mapOf(
                    "query" to query,
                    "variables" to variables
                )
            )
            val body = payload.toRequestBody(jsonMediaType)
            val response = app.post(
                url = ANILIST_ENDPOINT,
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json"
                ),
                requestBody = body
            )
            if (response.code !in 200..299) {
                Log.w(BaseCatalogProvider.TAG, "AniList HTTP ${response.code}: ${response.text.take(200)}")
                return null
            }
            mapper.readTree(response.text)
        } catch (e: Throwable) {
            Log.e(BaseCatalogProvider.TAG, "AniList postGraphQL error: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
    }

    private fun parseItem(node: JsonNode): CatalogItem? {
        if (!CatalogOrigins.acceptsAnime(node)) return null
        val id = node.path("id").asInt(0)
        if (id <= 0) return null
        val titleNode = node.path("title")
        val romaji = titleNode.path("romaji").asTextNull()
        val english = titleNode.path("english").asTextNull()
        val native = titleNode.path("native").asTextNull()
        val preferred = titleNode.path("userPreferred").asTextNull()
        val displayTitle = romaji ?: english ?: preferred ?: native ?: return null
        val format = node.path("format").asText("").uppercase(Locale.ROOT)
        val isMovie = format == "MOVIE"
        val tvType = when (format) {
            "MOVIE" -> TvType.AnimeMovie
            "OVA", "ONA", "SPECIAL" -> TvType.OVA
            else -> TvType.Anime
        }
        val year = node.path("seasonYear").asInt(0).takeIf { it > 0 }
            ?: node.path("startDate").path("year").asInt(0).takeIf { it > 0 }
        val score = node.path("averageScore").asInt(0).takeIf { it > 0 }
        val poster = node.path("coverImage").path("extraLarge").asTextNull()
            ?: node.path("coverImage").path("large").asTextNull()
        val backdrop = node.path("bannerImage").asTextNull() ?: poster

        return CatalogItem(
            id = id.toString(),
            title = displayTitle,
            altTitles = listOfNotNull(romaji, english, native).distinct(),
            posterUrl = poster,
            backdropUrl = backdrop,
            year = year,
            score100 = score,
            isMovie = isMovie,
            tvType = tvType,
            popularity = node.path("popularity").asDouble(0.0),
            voteAverage = (score ?: 0) / 10.0
        )
    }

    private fun parseDetail(node: JsonNode): CatalogDetail? {
        if (!CatalogOrigins.acceptsAnime(node)) return null
        val id = node.path("id").asInt(0)
        if (id <= 0) return null
        val malId = node.path("idMal").asInt(0).takeIf { it > 0 }
        val titleNode = node.path("title")
        val romaji = titleNode.path("romaji").asTextNull()
        val english = titleNode.path("english").asTextNull()
        val native = titleNode.path("native").asTextNull()
        val preferred = titleNode.path("userPreferred").asTextNull()
        val displayTitle = romaji ?: english ?: preferred ?: native ?: return null

        val format = node.path("format").asText("").uppercase(Locale.ROOT)
        val isMovie = format == "MOVIE"
        val tvType = when (format) {
            "MOVIE" -> TvType.AnimeMovie
            "OVA", "ONA", "SPECIAL" -> TvType.OVA
            else -> TvType.Anime
        }

        val status = node.path("status").asText("").uppercase(Locale.ROOT)
        val isOngoing = status == "RELEASING"
        val nextAiringNode = node.path("nextAiringEpisode")
        val nextEpisode = nextAiringNode.path("episode").asInt(0).takeIf { it > 0 }
        val nextAiringAt = nextAiringNode.path("airingAt").asLong(0L).takeIf { it > 0L }

        val totalEpisodesFromNode = node.path("episodes").asInt(0)
        val episodeCount = when {
            isMovie -> 0
            nextEpisode != null && nextEpisode > 1 -> maxOf(1, nextEpisode - 1)
            totalEpisodesFromNode > 0 -> totalEpisodesFromNode
            else -> 12
        }.coerceAtMost(MAX_GENERATED_EPISODES)

        val episodes = if (isMovie) {
            emptyList()
        } else {
            (1..episodeCount).map { ep ->
                CatalogEpisode(
                    number = ep,
                    season = 1,
                    title = "Episodio $ep"
                )
            }
        }

        val synonyms = node.path("synonyms").let { arr ->
            if (arr.isArray) arr.mapNotNull { it.asTextNull() } else emptyList()
        }
        val genres = node.path("genres").let { arr ->
            if (arr.isArray) arr.mapNotNull { it.asTextNull() }.map { translateGenre(it) } else emptyList()
        }
        val plot = node.path("description").asTextNull()
            ?.replace(Regex("<[^>]+>"), "")
            ?.replace("&quot;", "\"")
            ?.replace("&#039;", "'")
            ?.replace("&amp;", "&")
            ?.trim()

        val trailerNode = node.path("trailer")
        val trailerUrl = if (
            trailerNode.path("site").asText("").equals("youtube", ignoreCase = true) &&
            !trailerNode.path("id").asTextNull().isNullOrBlank()
        ) {
            "https://www.youtube.com/watch?v=${trailerNode.path("id").asText()}"
        } else {
            null
        }

        val actors = node.path("characters").path("edges").let { arr ->
            if (!arr.isArray) emptyList()
            else arr.mapNotNull { edge ->
                val charNode = edge.path("node")
                val name = charNode.path("name").path("full").asTextNull() ?: return@mapNotNull null
                CatalogActor(
                    name = name,
                    role = edge.path("role").asTextNull(),
                    imageUrl = charNode.path("image").path("large").asTextNull()
                )
            }
        }

        val recommendations = node.path("recommendations").path("nodes").let { arr ->
            if (!arr.isArray) emptyList()
            else arr.mapNotNull { rec ->
                val media = rec.path("mediaRecommendation")
                if (media.isMissingNode || media.isNull) null else parseItem(media)
            }
        }

        val year = node.path("seasonYear").asInt(0).takeIf { it > 0 }
            ?: node.path("startDate").path("year").asInt(0).takeIf { it > 0 }

        val poster = node.path("coverImage").path("extraLarge").asTextNull()
            ?: node.path("coverImage").path("large").asTextNull()
        val backdrop = node.path("bannerImage").asTextNull() ?: poster

        return CatalogDetail(
            id = id.toString(),
            title = displayTitle,
            romajiTitle = romaji,
            englishTitle = english,
            nativeTitle = native,
            originalTitle = native,
            altTitles = synonyms,
            posterUrl = poster,
            backdropUrl = backdrop,
            year = year,
            plot = plot,
            score100 = node.path("averageScore").asInt(0).takeIf { it > 0 },
            durationMinutes = node.path("duration").asInt(0).takeIf { it > 0 },
            genres = genres,
            trailerUrl = trailerUrl,
            isMovie = isMovie,
            tvType = tvType,
            isOngoing = isOngoing,
            anilistId = id,
            malId = malId,
            nextAiringEpisode = nextEpisode,
            nextAiringUnixSec = nextAiringAt,
            episodes = episodes,
            actors = actors,
            recommendations = recommendations
        )
    }

    private fun currentSeasonAndYear(): Pair<String, Int> {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val season = when (month) {
            1, 2, 3 -> "WINTER"
            4, 5, 6 -> "SPRING"
            7, 8, 9 -> "SUMMER"
            else -> "FALL"
        }
        return season to year
    }

    private fun translateGenre(english: String): String {
        return GENRE_ES[english] ?: english
    }

    private fun JsonNode.asTextNull(): String? {
        if (isMissingNode || isNull) return null
        val text = asText("").trim()
        return text.ifEmpty { null }
    }

    companion object {
        private const val ANILIST_ENDPOINT = "https://graphql.anilist.co"
        private const val MAX_GENERATED_EPISODES = 250

        private val GENRE_ES = mapOf(
            "Action" to "Acción",
            "Adventure" to "Aventura",
            "Comedy" to "Comedia",
            "Drama" to "Drama",
            "Ecchi" to "Ecchi",
            "Fantasy" to "Fantasía",
            "Horror" to "Terror",
            "Mahou Shoujo" to "Chicas Mágicas",
            "Mecha" to "Mecha",
            "Music" to "Música",
            "Mystery" to "Misterio",
            "Psychological" to "Psicológico",
            "Romance" to "Romance",
            "Sci-Fi" to "Ciencia Ficción",
            "Slice of Life" to "Recuentos de la vida",
            "Sports" to "Deportes",
            "Supernatural" to "Sobrenatural",
            "Thriller" to "Suspenso"
        )
    }
}
