package com.catalogos.core

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.ProviderType
import java.util.Locale

enum class MatchReason {
    USER_ALLOWED,
    USER_DENIED,
    TYPE_MATCH,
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

/**
 * Clasificador automático de proveedores en 3 capas con aislamiento estricto por catálogo:
 *
 * 1. Inspección de [MainAPI.supportedTypes] frente a los valores reales de [com.lagradost.cloudstream3.TvType].
 * 2. Lista editable de alias de respaldo por catálogo (ej. MonoChinos, AnimeAV, DoramasFlix, AllCalidad...).
 * 3. Selección explícita del usuario guardada únicamente para este [CatalogProfile.catalogId].
 *
 * En la primera ejecución se aplica una lista blanca estricta basada solo en las capas 1 y 2
 * (nunca se activan todos los proveedores instalados por defecto).
 */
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
        val aliases = normalizeAliases(storage.getCustomAliases(profile.defaultAliases))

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

        val firstRun = !storage.isInitialized()
        if (firstRun && externalProviders.isNotEmpty()) {
            val defaultWhitelist = externalProviders
                .filter { evaluateDefaultMatch(it, aliases) != MatchReason.NONE }
                .map { providerKey(it) }
                .toSet()
            storage.setAllowedProviderKeys(defaultWhitelist)
            storage.setDeniedProviderKeys(emptySet())
            storage.setInitialized(true)
        }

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

    fun evaluateDefaultMatch(api: MainAPI, normalizedAliases: Set<String>): MatchReason {
        // Capa 1: supportedTypes vs TvType reales del SDK
        val types = api.supportedTypes
        if (types.isNotEmpty()) {
            val hasAllowedType = types.any { profile.defaultAllowedTypes.contains(it) }
            val onlyExcludedTypes = profile.excludeOnlyIfAllInTypes.isNotEmpty() &&
                types.all { profile.excludeOnlyIfAllInTypes.contains(it) }
            if (hasAllowedType && !onlyExcludedTypes) {
                return MatchReason.TYPE_MATCH
            }
        }

        // Capa 2: alias de respaldo (nombre o plugin origen normalizados)
        if (normalizedAliases.isNotEmpty()) {
            val nameNorm = normalizeKey(api.name)
            val pluginNorm = normalizeKey(api.sourcePlugin.orEmpty())
            val matched = normalizedAliases.any { alias ->
                alias.isNotEmpty() && (
                    nameNorm == alias ||
                        nameNorm.contains(alias) ||
                        (pluginNorm.isNotEmpty() && (pluginNorm == alias || pluginNorm.contains(alias)))
                    )
            }
            if (matched) {
                return MatchReason.ALIAS_MATCH
            }
        }

        return MatchReason.NONE
    }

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
        storage.resetProviderSelection()
        // Re-evalua inmediatamente la lista blanca de capas 1 y 2.
        listInstalledProviders()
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
            return "${normalizeKey(api.name)}|${normalizeKey(base)}"
        }

        fun normalizeAliases(aliases: List<String>): Set<String> {
            return aliases.map { normalizeKey(it) }.filter { it.isNotEmpty() }.toSet()
        }

        fun normalizeKey(value: String): String {
            return value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")
        }
    }
}
