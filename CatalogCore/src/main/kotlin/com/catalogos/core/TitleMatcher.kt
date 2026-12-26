package com.catalogos.core

import com.lagradost.cloudstream3.TvType
import java.text.Normalizer
import java.util.Locale

/**
 * Normalización y puntuación de coincidencia entre títulos del catálogo (romaji, inglés,
 * japonés, español u original) y resultados devueltos por proveedores externos latinos o globales.
 */
object TitleMatcher {
    private val yearRegex = Regex("""\b(?:19|20)\d{2}$""")
    private val suffix = Regex("""\s+(?:(?:sub|audio|doblado|dub)\s+)?(?:sub|subbed|subtitulado|espanol|esp|lat|latino|castellano|dual|dub|dubbed|hd|fhd|uhd|1080p|720p|4k|online)$""")
    private val diacriticsRegex = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val nonWordRegex = Regex("""[^\p{L}\p{N}\s]+""")
    private val multiSpaceRegex = Regex("""\s+""")
    private val queryWhitespace = Regex("""[\s\p{Z}]+""")

    // Conservar acentos, signos y escritura original en la consulta enviada.
    fun cleanQuery(raw: String): String = raw.trim().replace(queryWhitespace, " ")

    // Patrones de basura frecuentes en buscadores de proveedores latinos.
    private val singleEpisodePatterns = listOf(
        Regex("""(?<!\d)\d{1,2}\s*x\s*\d{1,3}(?!\d)"""),
        Regex("""\b(?:episodio|episode|capitulo|cap|ep)\s*#?\s*\d+\b""")
    )
    private val listOrIndexPatterns = listOf(
        Regex("""\blista\s+de\b"""),
        Regex("""\bcatalogo\s+de\b"""),
        Regex("""\bdirectorio\s+de\b"""),
        Regex("""\btodos\s+los\s+(?:doramas|dramas|animes|episodios|capitulos)\b"""),
        Regex("""\bindice\s+de\b""")
    )
    private val numberedEpisode = Regex("""\b(?:s|t)?(\d{1,2})\s*[:.\- ]?\s*(?:x|e|ep)\s*(\d{1,4})\b""")
    private val episodeLabel = Regex("""\b(?:episodio|episode|capitulo|cap|ep|e)\.?\s*#?\s*(\d{1,4})\b""")
    private val seasonLabel = Regex("""\b(?:temporada|season|t|s)\s*(\d{1,2})\b""")

    // Equivalencias de temporada habituales en proveedores latinos e ingleses.
    private val seasonPatterns = listOf(
        Regex("""\b(\d+)\s*(?:st|nd|rd|th)\s+season\b"""),
        Regex("""\b(?:temporada|temp|season|part|parte)\s*(\d+)\b"""),
        Regex("""\bs(\d{1,2})\b""")
    )

    /**
     * Devuelve el motivo si el resultado de búsqueda parece basura (episodio suelto o lista/índice),
     * o `null` si es un candidato válido.
     */
    fun junkReason(candidateTitle: String): String? {
        val rawLower = stripAccents(candidateTitle).lowercase(Locale.ROOT).trim()
        if (rawLower.isEmpty()) return "titulo_vacio"
        for (pattern in listOrIndexPatterns) {
            if (pattern.containsMatchIn(rawLower)) return "lista_o_indice"
        }
        for (pattern in singleEpisodePatterns) {
            if (pattern.containsMatchIn(rawLower)) return "episodio_suelto"
        }
        return null
    }

    /**
     * Intenta extraer el número de episodio desde el nombre cuando el scraper omite `Episode.episode`.
     */
    fun episodeNumbers(name: String): Pair<Int?, Int?> {
        val clean = stripAccents(name).lowercase(Locale.ROOT).trim()
        val pair = numberedEpisode.find(clean)
        val season = (pair?.groupValues?.get(1) ?: seasonLabel.find(clean)?.groupValues?.get(1))?.toIntOrNull()
        val episode = (pair?.groupValues?.get(2) ?: episodeLabel.find(clean)?.groupValues?.get(1) ?: clean).toIntOrNull()
        return season to episode
    }

    // Solo igualdad normalizada: ni un subconjunto de palabras ni un año correcto bastan.
    fun scoreMatch(targetTitles: List<String>, candidateTitle: String): Double {
        val candidate = normalizeTitle(candidateTitle)
        return if (candidate.isNotEmpty() && targetTitles.any { normalizeTitle(it) == candidate }) 1.0 else 0.0
    }

    fun isOnlyNonLatinScript(input: String): Boolean {
        var asian = false
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            i += Character.charCount(cp)
            if (isLatinLetter(cp)) return false
            if (isAsianScriptCodePoint(cp)) asian = true
        }
        return asian
    }

    private fun isLatinLetter(cp: Int): Boolean {
        return (cp in 0x0041..0x005A) || // A-Z
            (cp in 0x0061..0x007A) ||    // a-z
            (cp in 0x00C0..0x00FF) ||    // Latin-1 Supplement
            (cp in 0x0100..0x024F)       // Latin Extended-A/B
    }

    private fun isAsianScriptCodePoint(cp: Int): Boolean {
        return (cp in 0xAC00..0xD7AF) || // Hangul Syllables
            (cp in 0x1100..0x11FF) ||    // Hangul Jamo
            (cp in 0x3130..0x318F) ||    // Hangul Compatibility Jamo
            (cp in 0xA960..0xA97F) ||    // Hangul Jamo Extended-A
            (cp in 0xD7B0..0xD7FF) ||    // Hangul Jamo Extended-B
            (cp in 0x3040..0x309F) ||    // Hiragana
            (cp in 0x30A0..0x30FF) ||    // Katakana
            (cp in 0x31F0..0x31FF) ||    // Katakana Phonetic Extensions
            (cp in 0x3400..0x4DBF) ||    // CJK Unified Ideographs Extension A
            (cp in 0x4E00..0x9FFF) ||    // CJK Unified Ideographs
            (cp in 0xF900..0xFAFF) ||    // CJK Compatibility Ideographs
            (cp in 0x0E00..0x0E7F)       // Thai
    }

    fun buildSearchQueries(detail: CatalogDetail, maxQueries: Int = 5): List<String> =
        buildTargetTitles(detail).distinctBy { normalizeTitle(it) }
            .sortedBy { isOnlyNonLatinScript(it) }.take(maxQueries)

    fun buildTargetTitles(detail: CatalogDetail): List<String> {
        // Los alias regionales de TMDB pueden ser títulos abreviados ambiguos.
        val anime = detail.tvType in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
        val titles = listOfNotNull(
            detail.title, detail.englishTitle, detail.romajiTitle, detail.originalTitle, detail.nativeTitle
        ) + if (anime) detail.altTitles else emptyList()
        return titles.map { cleanQuery(it) }.filter { normalizeTitle(it).isNotEmpty() }.distinct()
    }
    fun normalizeTitle(input: String): String {
        var text = cleanTitle(input).first
        // Unifica "Temporada 2", "2nd Season", "Season 2" y "S2" en "s2".
        for (pattern in seasonPatterns) {
            text = pattern.replace(text) { match ->
                val num = match.groupValues.getOrNull(1)?.trimStart('0').orEmpty().ifEmpty { "0" }
                "s$num"
            }
        }
        return text.replace(multiSpaceRegex, " ").trim()
    }

    fun extractYear(input: String): Int? = cleanTitle(input).second

    private fun cleanTitle(input: String): Pair<String, Int?> {
        var text = stripAccents(input).lowercase(Locale.ROOT)
            .replace(nonWordRegex, " ").replace(multiSpaceRegex, " ").trim()
        var year: Int? = null
        while (true) {
            val before = text
            text = text.replace(suffix, "")
            val match = yearRegex.find(text)
            if (match != null && match.range.first > 0 && year == null) {
                year = match.value.toInt()
                text = text.substring(0, match.range.first).trim()
            }
            if (before == text) return text to year
        }
    }

    private fun stripAccents(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        return diacriticsRegex.replace(decomposed, "")
    }
}
