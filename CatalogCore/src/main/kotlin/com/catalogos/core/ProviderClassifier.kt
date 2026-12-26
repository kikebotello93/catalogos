package com.catalogos.core

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.ProviderType
import java.util.Locale

enum class MatchReason {
    USER_ALLOWED,
    USER_DENIED,
    ALIAS_MATCH,
    NONE
}

data class ClassifiedProvider(
    val provider: MainAPI,
    val key: String,
    val allowed: Boolean,
    val matchedByDefault: Boolean,
    val defaultReason: MatchReason,
    val effectiveReason: MatchReason
)

/** Los tipos se muestran como referencia. Solo el nombre exacto y la selección manual habilitan fuentes. */
class ProviderClassifier(
    private val profile: CatalogProfile,
    private val storage: CatalogStorage
) {
    /**
     * Devuelve la lista completa de proveedores externos instalados (excluyendo este catálogo
     * y otros catálogos creados con CatalogCore), clasificados y ordenados alfabéticamente.
     */
    fun listInstalledProviders(): List<ClassifiedProvider> {
        val snapshot = safeAllProvidersSnapshot()

        val externalProviders = snapshot.filter { api ->
            val excludedReason = catalogExclusionReason(api)
            if (excludedReason != null) {
                Log.d(TAG, "[${profile.catalogId}] Proveedor excluido: \"${api.name}\" (razón=$excludedReason, type=${api.providerType})")
                false
            } else {
                true
            }
        }
            .distinctBy { providerKey(it) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

        Log.d(TAG, "[${profile.catalogId}] APIHolder.allProviders=${snapshot.size}, externos=${externalProviders.size}")

        val defaults = defaultNames(externalProviders.map { it.name })
        val aliases = storage.getCustomAliases(defaults)
        // Las claves anteriores eliminaban puntuación. Solo se puede conservar
        // la decisión antigua si identifica a un único nombre instalado.
        val renamed = externalProviders.groupBy { legacyKey(it) }.mapNotNull { (old, group) ->
            val current = group.singleOrNull()?.let { providerKey(it) }
            if (current != null && current != old) old to current else null
        }.toMap()
        storage.migrateProviderKeys(renamed)
        val allowedSet = storage.getAllowedProviderKeys()
        val deniedSet = storage.getDeniedProviderKeys()

        val classified = externalProviders.map { api ->
            val key = providerKey(api)
            val defaultReason = evaluateDefaultMatch(api, aliases)
            val matchedByDefault = defaultReason != MatchReason.NONE

            val (allowed, effectiveReason) = when {
                deniedSet.contains(key) -> false to MatchReason.USER_DENIED
                allowedSet.contains(key) -> true to if (matchedByDefault) defaultReason else MatchReason.USER_ALLOWED
                else -> matchedByDefault to defaultReason
            }

            ClassifiedProvider(
                provider = api,
                key = key,
                allowed = allowed,
                matchedByDefault = matchedByDefault,
                defaultReason = defaultReason,
                effectiveReason = effectiveReason
            )
        }

        val allowedNames = classified.filter { it.allowed }.joinToString {
            "${it.provider.name}(${it.effectiveReason})"
        }
        Log.d(TAG, "[${profile.catalogId}] Proveedores permitidos (${classified.count { it.allowed }}/${classified.size}): $allowedNames")
        for (item in classified) {
            if (item.allowed) continue
            val reason = if (item.effectiveReason == MatchReason.USER_DENIED) "bloqueado_manualmente" else "fuera_de_lista"
            Log.d(TAG, "[${profile.catalogId}] Externo excluido: ${item.provider.name} razón=$reason (${item.effectiveReason})")
        }
        return classified
    }

    /**
     * Devuelve únicamente los [MainAPI] instalados y permitidos por ESTE catálogo.
     */
    fun getAllowedProviders(): List<MainAPI> {
        return listInstalledProviders()
            .filter { it.allowed }
            .map { it.provider }
    }

    // Cuevana y Cuevana3 ocupan una sola plaza. Nunca aceptar variantes por prefijo.
    fun defaultNames(installed: List<String>): List<String> = profile.defaultAliases.map { name ->
        val exact = installed.firstOrNull { it.equals(name, ignoreCase = true) }
        when {
            exact != null -> exact
            name == "Cuevana" -> installed.firstOrNull { it.equals("Cuevana3", ignoreCase = true) } ?: name
            else -> name
        }
    }

    private fun evaluateDefaultMatch(api: MainAPI, aliases: List<String>): MatchReason =
        if (aliases.any { api.name.equals(it, ignoreCase = true) }) MatchReason.ALIAS_MATCH else MatchReason.NONE

    fun allowAll() {
        val allKeys = listInstalledProviders().map { it.key }
        storage.setAllProvidersAllowed(allKeys, allowed = true)
    }

    fun blockAll() {
        val allKeys = listInstalledProviders().map { it.key }
        storage.setAllProvidersAllowed(allKeys, allowed = false)
    }

    fun setAllowed(providerKey: String, allowed: Boolean) {
        storage.setProviderAllowed(providerKey, allowed)
    }

    fun resetToDefaults() {
        storage.resetCustomAliases()
        storage.resetProviderSelection()
    }

    internal fun isSelfOrCatalogProvider(api: MainAPI): Boolean {
        return catalogExclusionReason(api) != null
    }

    private fun catalogExclusionReason(api: MainAPI): String? {
        if (api.name.equals(profile.displayName, ignoreCase = true)) return "self_name"
        if (api.javaClass.name.startsWith(CATALOG_PACKAGE_PREFIX)) return "catalog_package"
        if (api.providerType == ProviderType.MetaProvider) return "meta_provider"
        if (api is BaseCatalogProvider) return "base_catalog_instance"
        val lowerUrl = api.mainUrl.lowercase(Locale.ROOT)
        if (lowerUrl.startsWith(LEGACY_CATALOG_URL_SCHEME)) return "legacy_catalog_scheme"
        val matchedDomain = CATALOG_DOMAINS.firstOrNull { domain -> lowerUrl.contains(domain) }
        if (matchedDomain != null) return "catalog_domain:$matchedDomain"
        return null
    }

    private fun safeAllProvidersSnapshot(): List<MainAPI> {
        return try {
            synchronized(APIHolder.allProviders) {
                APIHolder.allProviders.toList()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "[${profile.catalogId}] Error con synchronized(APIHolder.allProviders): ${e.javaClass.simpleName}")
            try {
                APIHolder.allProviders.toList()
            } catch (e2: Throwable) {
                Log.e(TAG, "[${profile.catalogId}] Error leyendo APIHolder.allProviders: ${e2.javaClass.simpleName}")
                emptyList()
            }
        }
    }

    companion object {
        private const val TAG = BaseCatalogProvider.TAG
        const val LEGACY_CATALOG_URL_SCHEME = "catalog://"
        private const val CATALOG_PACKAGE_PREFIX = "com.catalogos."
        private val CATALOG_DOMAINS = setOf("anilist.co", "themoviedb.org")

        /**
         * Extrae de forma tolerante el ID numérico de una URL o referencia de catálogo,
         * eliminando parámetros de consulta, fragmentos, barras finales y slugs (ej. `12345-titulo`).
         */
        fun extractNumericId(raw: String): String? {
            val cleaned = raw
                .substringBefore("?")
                .substringBefore("#")
                .trim()
                .trimEnd('/')
            if (cleaned.isEmpty()) return null
            val lastSegment = cleaned.substringAfterLast("/").trim()
            if (lastSegment.all { it.isDigit() } && lastSegment.isNotEmpty()) {
                return lastSegment
            }
            val leadingDigits = Regex("^(\\d+)").find(lastSegment)?.groupValues?.getOrNull(1)
            if (!leadingDigits.isNullOrEmpty()) return leadingDigits
            return Regex("(\\d+)(?!.*\\d)").find(cleaned)?.groupValues?.getOrNull(1)
        }

        fun providerKey(api: MainAPI): String {
            val base = api.sourcePlugin?.takeIf { it.isNotBlank() } ?: api.javaClass.name
            return "${api.name.lowercase(Locale.ROOT)}|${normalizeKey(base)}"
        }

        private fun legacyKey(api: MainAPI): String =
            normalizeKey(api.name) + "|" + providerKey(api).substringAfterLast('|')

        fun normalizeKey(value: String): String {
            return value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")
        }
    }
}
