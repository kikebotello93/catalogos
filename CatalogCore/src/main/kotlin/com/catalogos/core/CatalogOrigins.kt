package com.catalogos.core

import com.fasterxml.jackson.databind.JsonNode
import java.util.Locale

internal object CatalogOrigins {
    val countries = mapOf("ko" to "KR", "zh" to "CN", "ja" to "JP", "th" to "TH")

    fun selected(languages: Collection<String>): Set<String> =
        languages.map { it.trim().lowercase(Locale.ROOT) }
            .filter { it in countries }.toSet().ifEmpty { setOf("ko") }

    // Las coproducciones solo pasan si todos sus países están seleccionados.
    fun acceptsDrama(node: JsonNode, selected: Set<String>): Boolean {
        val language = node.path("original_language").asText("").lowercase(Locale.ROOT)
        if (language !in selected) return false
        val origins = node.path("origin_country")
        if (!origins.isArray || origins.size() == 0) return false
        val codes = origins.map { it.asText("").uppercase(Locale.ROOT) }
        return countries[language] in codes && codes.all { code -> selected.any { countries[it] == code } }
    }

    fun acceptsAnime(node: JsonNode): Boolean =
        node.path("type").asText("") == "ANIME" && node.path("countryOfOrigin").asText("") == "JP"
}
