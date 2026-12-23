package com.catalogos.core

import java.text.Normalizer
import java.util.Locale

/**
 * Normalización y puntuación de coincidencia entre títulos del catálogo (romaji, inglés,
 * japonés, español u original) y resultados devueltos por proveedores externos latinos o globales.
 */
object TitleMatcher {
    private val yearRegex = Regex("""\((\d{4})\)|\b(19|20)\d{2}\b""")
    private val diacriticsRegex = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val nonWordRegex = Regex("""[^\p{L}\p{N}\s]+""")
    private val multiSpaceRegex = Regex("""\s+""")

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
    private val episodeExtractPatterns = listOf(
        Regex("""(?<!\d)\d{1,2}\s*x\s*(\d{1,3})(?!\d)"""),
        Regex("""\b(?:episodio|episode|capitulo|cap|ep)\s*#?\s*(\d{1,4})\b"""),
        Regex("""(?:^|\s)(\d{1,3})$""")
    )

    // Equivalencias de temporada habituales en proveedores latinos e ingleses.
    private val seasonPatterns = listOf(
        Regex("""\b(\d+)\s*(?:st|nd|rd|th)\s+season\b"""),
        Regex("""\b(?:temporada|temp|season|part|parte)\s*(\d+)\b"""),
        Regex("""\bs(\d{1,2})\b""")
    )

    private val noiseTokens = setOf(
        "sub", "espanol", "esp", "lat", "latino", "castellano", "cast", "audio", "dual",
        "multi", "hd", "fhd", "uhd", "1080p", "720p", "4k", "dub", "dubbed", "subbed",
        "online", "completa", "pelicula", "peliculas", "serie", "series", "anime",
        "ova", "ona", "special", "especial", "ver", "gratis", "descargar", "the",
        "movie", "temporada", "temp", "season", "capitulo", "capitulos", "episodio",
        "episodios", "cour", "parte", "part", "uncensored", "remastered", "extended"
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
    fun extractEpisodeNumberFromName(name: String): Int? {
        val clean = stripAccents(name).lowercase(Locale.ROOT).trim()
        if (clean.isEmpty()) return null
        for (pattern in episodeExtractPatterns) {
            val value = pattern.find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (value != null && value > 0) return value
        }
        return null
    }

    /**
     * Calcula una puntuación de 0.0 a 1.0 indicando qué tan bien coincide [candidateTitle]
     * con alguno de los títulos objetivo en [targetTitles].
     */
    fun scoreMatch(
        targetTitles: List<String>,
        candidateTitle: String,
        targetYear: Int? = null,
        candidateYear: Int? = null
    ): Double {
        val candNorm = normalizeTitle(candidateTitle)
        if (candNorm.isEmpty()) return 0.0

        val candTokens = tokenize(candNorm)
        val candClean = candTokens.joinToString(" ")
        var best = 0.0

        for (rawTarget in targetTitles) {
            val targetNorm = normalizeTitle(rawTarget)
            if (targetNorm.isEmpty()) continue

            val targetTokens = tokenize(targetNorm)
            val targetClean = targetTokens.joinToString(" ")

            val baseScore = when {
                candNorm == targetNorm -> 1.0
                candClean.isNotEmpty() && candClean == targetClean -> 0.98
                candClean.contains(targetClean) && targetClean.length >= 4 -> 0.89
                targetClean.contains(candClean) && candClean.length >= 4 -> 0.84
                candNorm.contains(targetNorm) && targetNorm.length >= 4 -> 0.87
                targetNorm.contains(candNorm) && candNorm.length >= 4 -> 0.81
                else -> {
                    if (targetTokens.isEmpty() || candTokens.isEmpty()) {
                        0.0
                    } else {
                        val intersection = targetTokens.intersect(candTokens).size.toDouble()
                        val union = targetTokens.union(candTokens).size.toDouble()
                        val jaccard = if (union > 0) intersection / union else 0.0
                        val coverage = intersection / targetTokens.size.toDouble()
                        val candCoverage = intersection / candTokens.size.toDouble()
                        maxOf((jaccard * 0.50) + (coverage * 0.50), candCoverage * 0.80)
                    }
                }
            }
            if (baseScore > best) {
                best = baseScore
            }
        }

        if (best <= 0.0) return 0.0

        // Ajuste tolerante por año de estreno (±1 año sin penalización; sin año es neutro).
        val resolvedCandidateYear = candidateYear ?: extractYear(candidateTitle)
        if (targetYear != null && resolvedCandidateYear != null) {
            best += when {
                targetYear == resolvedCandidateYear -> 0.05
                kotlin.math.abs(targetYear - resolvedCandidateYear) == 1 -> 0.02
                else -> -0.08
            }
        }

        return best.coerceIn(0.0, 1.0)
    }

    /**
     * Construye una lista deduplicada de consultas de búsqueda priorizando localizado,
     * inglés, romaji, original, sinónimos y nativo.
     */
    fun buildSearchQueries(detail: CatalogDetail, maxQueries: Int = 5): List<String> {
        val candidates = listOfNotNull(
            detail.title,
            detail.englishTitle,
            detail.romajiTitle,
            detail.originalTitle
        ) + detail.altTitles.take(3) + listOfNotNull(detail.nativeTitle)

        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (raw in candidates) {
            val trimmed = raw.trim()
            if (trimmed.length < 2) continue
            val key = normalizeTitle(trimmed)
            if (key.isEmpty() || !seen.add(key)) continue
            result.add(trimmed)
            if (result.size >= maxQueries) break
        }
        return result
    }

    /**
     * Construye todos los títulos objetivo comparables al puntuar resultados externos.
     */
    fun buildTargetTitles(detail: CatalogDetail): List<String> {
        return (
            listOfNotNull(
                detail.title,
                detail.romajiTitle,
                detail.englishTitle,
                detail.nativeTitle,
                detail.originalTitle
            ) + detail.altTitles
            ).map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
    }

    fun normalizeTitle(input: String): String {
        val withoutYear = input.replace(yearRegex, " ")
        var text = stripAccents(withoutYear)
            .lowercase(Locale.ROOT)
            .replace(nonWordRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()

        // Unifica "Temporada 2", "2nd Season", "Season 2" y "S2" en "s2".
        for (pattern in seasonPatterns) {
            text = pattern.replace(text) { match ->
                val num = match.groupValues.getOrNull(1)?.trimStart('0').orEmpty().ifEmpty { "0" }
                "s$num"
            }
        }
        return text.replace(multiSpaceRegex, " ").trim()
    }

    fun extractYear(input: String): Int? {
        return yearRegex.find(input)?.value?.filter { it.isDigit() }?.toIntOrNull()
    }

    private fun stripAccents(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        return diacriticsRegex.replace(decomposed, "")
    }

    private fun tokenize(normalized: String): Set<String> {
        return normalized.split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 && !noiseTokens.contains(it) }
            .toSet()
    }
}
