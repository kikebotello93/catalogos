package com.catalogos.core

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp

/**
 * Almacenamiento persistente estrictamente aislado por [catalogId].
 *
 * Cada catálogo utiliza su propio archivo de SharedPreferences (`catalog_core_<catalogId>`),
 * evitando cualquier bloqueo o configuración global que afecte a los demás catálogos.
 * La clave compartida por Prisma solo se lee para las peticiones, nunca para el formulario.
 */
class CatalogStorage(
    private val catalogId: String,
    private val contextProvider: () -> Context? = { CloudStreamApp.context }
) {
    private val prefsName: String = "catalog_core_${sanitizeId(catalogId)}"

    private fun prefs(name: String = prefsName): SharedPreferences? {
        val ctx = contextProvider() ?: return null
        return (ctx.applicationContext ?: ctx).getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    fun getAllowedProviderKeys(): Set<String> {
        return prefs()?.getStringSet(KEY_ALLOWED_PROVIDERS, emptySet())?.toSet() ?: emptySet()
    }

    fun setAllowedProviderKeys(keys: Set<String>) {
        prefs()?.edit()?.putStringSet(KEY_ALLOWED_PROVIDERS, keys.toSet())?.apply()
    }

    fun getDeniedProviderKeys(): Set<String> {
        return prefs()?.getStringSet(KEY_DENIED_PROVIDERS, emptySet())?.toSet() ?: emptySet()
    }

    fun setDeniedProviderKeys(keys: Set<String>) {
        prefs()?.edit()?.putStringSet(KEY_DENIED_PROVIDERS, keys.toSet())?.apply()
    }

    fun isInitialized(): Boolean {
        return prefs()?.getBoolean(KEY_INITIALIZED, false) ?: false
    }

    fun setInitialized(value: Boolean) {
        prefs()?.edit()?.putBoolean(KEY_INITIALIZED, value)?.apply()
    }

    fun getCustomAliases(defaultAliases: List<String>): List<String> {
        val raw = prefs()?.getString(KEY_CUSTOM_ALIASES, null) ?: return defaultAliases
        return raw.split(",", "\n", ";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun setCustomAliases(aliases: List<String>) {
        val cleaned = aliases.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        prefs()?.edit()?.putString(KEY_CUSTOM_ALIASES, cleaned.joinToString(", "))?.apply()
    }

    fun resetCustomAliases() {
        prefs()?.edit()?.remove(KEY_CUSTOM_ALIASES)?.apply()
    }

    fun getAniListUsername(): String {
        return prefs()?.getString(KEY_ANILIST_USERNAME, "")?.trim().orEmpty()
    }

    fun setAniListUsername(username: String) {
        prefs()?.edit()?.putString(KEY_ANILIST_USERNAME, username.trim())?.apply()
    }

    fun resolveTmdbKey(buildDefault: String): TmdbCredential {
        val prismaKey = try {
            prefs("prisma_secrets")?.getString("prisma_tmdb_token", null)?.trim()
        } catch (_: ClassCastException) {
            null
        } catch (_: SecurityException) {
            null
        }
        if (!prismaKey.isNullOrEmpty()) return TmdbCredential(prismaKey, isBearer = false)

        val fallback = getTmdbApiKey(buildDefault)
        return TmdbCredential(fallback, isBearer = fallback.startsWith("eyJ") || fallback.length > 60)
    }

    fun getTmdbApiKey(buildDefault: String = ""): String {
        val saved = prefs()?.getString(KEY_TMDB_API_KEY, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else buildDefault.trim()
    }

    fun setTmdbApiKey(key: String) {
        prefs()?.edit()?.putString(KEY_TMDB_API_KEY, key.trim())?.apply()
    }

    fun getTmdbLanguage(defaultLang: String): String {
        val saved = prefs()?.getString(KEY_TMDB_LANGUAGE, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else defaultLang
    }

    fun setTmdbLanguage(lang: String) {
        prefs()?.edit()?.putString(KEY_TMDB_LANGUAGE, lang.trim())?.apply()
    }

    fun getIncludeWesternAnimation(): Boolean {
        return prefs()?.getBoolean(KEY_INCLUDE_WESTERN_ANIMATION, false) ?: false
    }

    fun setIncludeWesternAnimation(include: Boolean) {
        prefs()?.edit()?.putBoolean(KEY_INCLUDE_WESTERN_ANIMATION, include)?.apply()
    }

    fun getEnabledLanguages(defaultLanguages: List<String>): List<String> {
        val raw = prefs()?.getString(KEY_ENABLED_LANGUAGES, null) ?: return defaultLanguages
        val parsed = raw.split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        return if (parsed.isNotEmpty()) parsed else defaultLanguages
    }

    fun setEnabledLanguages(languages: List<String>) {
        val cleaned = languages.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        prefs()?.edit()?.putString(KEY_ENABLED_LANGUAGES, cleaned.joinToString(","))?.apply()
    }

    fun getMinPopularity(defaultValue: Double): Double {
        val raw = prefs()?.getString(KEY_MIN_POPULARITY, null) ?: return defaultValue
        return raw.toDoubleOrNull()?.coerceAtLeast(0.0) ?: defaultValue
    }

    fun setMinPopularity(value: Double) {
        prefs()?.edit()?.putString(KEY_MIN_POPULARITY, value.coerceAtLeast(0.0).toString())?.apply()
    }

    /**
     * Reinicia únicamente la selección de fuentes de este catálogo sin afectar a otros.
     */
    fun resetProviderSelection() {
        prefs()?.edit()
            ?.remove(KEY_ALLOWED_PROVIDERS)
            ?.remove(KEY_DENIED_PROVIDERS)
            ?.putBoolean(KEY_INITIALIZED, false)
            ?.apply()
    }

    /**
     * Guarda una decisión explícita del usuario para un proveedor únicamente en este catálogo.
     */
    fun setProviderAllowed(providerKey: String, allowed: Boolean) {
        val allowedSet = getAllowedProviderKeys().toMutableSet()
        val deniedSet = getDeniedProviderKeys().toMutableSet()
        if (allowed) {
            allowedSet.add(providerKey)
            deniedSet.remove(providerKey)
        } else {
            allowedSet.remove(providerKey)
            deniedSet.add(providerKey)
        }
        prefs()?.edit()
            ?.putStringSet(KEY_ALLOWED_PROVIDERS, allowedSet)
            ?.putStringSet(KEY_DENIED_PROVIDERS, deniedSet)
            ?.putBoolean(KEY_INITIALIZED, true)
            ?.apply()
    }

    /**
     * Permite o bloquea en bloque todos los proveedores recibidos solo en este catálogo.
     */
    fun setAllProvidersAllowed(allKeys: Collection<String>, allowed: Boolean) {
        if (allowed) {
            prefs()?.edit()
                ?.putStringSet(KEY_ALLOWED_PROVIDERS, allKeys.toSet())
                ?.putStringSet(KEY_DENIED_PROVIDERS, emptySet())
                ?.putBoolean(KEY_INITIALIZED, true)
                ?.apply()
        } else {
            prefs()?.edit()
                ?.putStringSet(KEY_ALLOWED_PROVIDERS, emptySet())
                ?.putStringSet(KEY_DENIED_PROVIDERS, allKeys.toSet())
                ?.putBoolean(KEY_INITIALIZED, true)
                ?.apply()
        }
    }

    companion object {
        private const val KEY_INITIALIZED = "initialized"
        private const val KEY_ALLOWED_PROVIDERS = "allowed_providers"
        private const val KEY_DENIED_PROVIDERS = "denied_providers"
        private const val KEY_CUSTOM_ALIASES = "custom_aliases"
        private const val KEY_ANILIST_USERNAME = "anilist_username"
        private const val KEY_TMDB_API_KEY = "tmdb_api_key"
        private const val KEY_TMDB_LANGUAGE = "tmdb_language"
        private const val KEY_INCLUDE_WESTERN_ANIMATION = "include_western_animation"
        private const val KEY_ENABLED_LANGUAGES = "enabled_languages"
        private const val KEY_MIN_POPULARITY = "min_popularity"

        private fun sanitizeId(id: String): String {
            return id.lowercase().replace(Regex("[^a-z0-9_]+"), "_")
        }
    }
}
