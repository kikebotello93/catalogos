package com.catalogos.core

import java.text.Normalizer
import java.util.Locale

/**
 * Normalización y puntuación de coincidencia entre títulos del catálogo (romaji, inglés,
 * japonés, español u original) y resultados devueltos por proveedores externos.
 */
object TitleMatcher {
    private val yearRegex = Regex("""\((\d{4})\)|\b(19|20)\d{2}\b""")
    private val diacriticsRegex = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val nonWordRegex = Regex("""[^\p{L}\p{N}\s]+""")
    private val multiSpaceRegex = Regex("""\s+""")
    private val noiseTokens = setOf(
        "sub", "espanol", "esp", "latino", "castellano", "hd", "1080p", "720p",
        "4k", "dub", "dubbed", "subbed", "online", "completa", "pelicula"
    )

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
        var best = 0.0

        for (rawTarget in targetTitles) {
            val targetNorm = normalizeTitle(rawTarget)
            if (targetNorm.isEmpty()) continue

            val baseScore = when {
                candNorm == targetNorm -> 1.0
                candNorm.contains(targetNorm) && targetNorm.length >= 4 -> 0.88
                targetNorm.contains(candNorm) && candNorm.length >= 4 -> 0.82
                else -> {
                    val targetTokens = tokenize(targetNorm)
                    if (targetTokens.isEmpty() || candTokens.isEmpty()) {
                        0.0
                    } else {
                        val intersection = targetTokens.intersect(candTokens).size.toDouble()
                        val union = targetTokens.union(candTokens).size.toDouble()
                        val jaccard = if (union > 0) intersection / union else 0.0
                        val coverage = intersection / targetTokens.size.toDouble()
                        (jaccard * 0.55) + (coverage * 0.45)
                    }
                }
            }
            if (baseScore > best) {
                best = baseScore
            }
        }

        if (best <= 0.0) return 0.0

        // Ajuste ligero por año de estreno cuando ambos están disponibles.
        val resolvedCandidateYear = candidateYear ?: extractYear(candidateTitle)
        if (targetYear != null && resolvedCandidateYear != null) {
            best += when {
                targetYear == resolvedCandidateYear -> 0.05
                kotlin.math.abs(targetYear - resolvedCandidateYear) == 1 -> 0.01
                else -> -0.10
            }
        }

        return best.coerceIn(0.0, 1.0)
    }

    /**
     * Construye una lista deduplicada de consultas de búsqueda priorizando los títulos más útiles.
     */
    fun buildSearchQueries(detail: CatalogDetail, maxQueries: Int = 3): List<String> {
        val candidates = listOfNotNull(
            detail.romajiTitle,
            detail.englishTitle,
            detail.title,
            detail.originalTitle,
            detail.nativeTitle
        ) + detail.altTitles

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
        val decomposed = Normalizer.normalize(withoutYear, Normalizer.Form.NFD)
        val withoutAccents = diacriticsRegex.replace(decomposed, "")
        return withoutAccents
            .lowercase(Locale.ROOT)
            .replace(nonWordRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()
    }

    fun extractYear(input: String): Int? {
        return yearRegex.find(input)?.value?.filter { it.isDigit() }?.toIntOrNull()
    }

    private fun tokenize(normalized: String): Set<String> {
        return normalized.split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 && !noiseTokens.contains(it) }
            .toSet()
    }
}
