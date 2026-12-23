package com.catalogos.core

import java.util.concurrent.ConcurrentHashMap

/**
 * Caché en memoria simple con expiración (TTL) y cota máxima de entradas,
 * aislada por instancia/catálogo.
 */
class CatalogCache(
    private val defaultTtlMs: Long = 15L * 60L * 1000L,
    private val maxEntries: Int = 250
) {
    private data class Entry(
        val value: Any,
        val expiresAtMs: Long
    )

    private val store = ConcurrentHashMap<String, Entry>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: String): T? {
        val entry = store[key] ?: return null
        if (System.currentTimeMillis() > entry.expiresAtMs) {
            store.remove(key)
            return null
        }
        return entry.value as? T
    }

    fun <T : Any> put(key: String, value: T, ttlMs: Long = defaultTtlMs) {
        if (store.size >= maxEntries) {
            pruneExpired()
            if (store.size >= maxEntries) {
                // Elimina una fracción de entradas para mantener el uso de memoria acotado.
                val keysToDrop = store.keys().toList().take(maxEntries / 4)
                keysToDrop.forEach { store.remove(it) }
            }
        }
        store[key] = Entry(value = value, expiresAtMs = System.currentTimeMillis() + ttlMs)
    }

    suspend fun <T : Any> getOrLoad(
        key: String,
        ttlMs: Long = defaultTtlMs,
        loader: suspend () -> T?
    ): T? {
        get<T>(key)?.let { return it }
        val loaded = loader() ?: return null
        put(key, loaded, ttlMs)
        return loaded
    }

    fun clear() {
        store.clear()
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        val iterator = store.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (now > item.value.expiresAtMs) {
                iterator.remove()
            }
        }
    }
}
