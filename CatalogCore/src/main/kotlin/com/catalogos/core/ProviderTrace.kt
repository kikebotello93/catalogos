package com.catalogos.core

import android.util.Log
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Una llamada activa por proveedor. El recolector también puede cerrarla si se bloquea. */
internal class ProviderTrace(private val label: String) {
    private class Call(val info: String, val start: Long = System.nanoTime())
    private val active = AtomicReference<Call?>()
    private val torrents = AtomicInteger()
    private val magnets = AtomicInteger()
    private val otherP2p = AtomicInteger()

    fun counts(): String {
        val torrent = torrents.get()
        val magnet = magnets.get()
        return "p2p=${torrent + magnet + otherP2p.get()} torrent=$torrent magnet=$magnet"
    }

    suspend fun <T> trace(
        phase: String,
        query: String,
        options: String,
        summary: (T) -> String,
        action: suspend () -> T
    ): T {
        val call = Call("$label fase=$phase query=\"${safe(query)}\" $options")
        active.set(call)
        Log.d(TAG, "${call.info} inicioMs=${System.currentTimeMillis()}")
        try {
            val result = action()
            finish(call, summary(result))
            return result
        } catch (e: Throwable) {
            val status = if (e is CancellationException) "cancelado" else "error"
            finish(call, "estado=$status error=${e.javaClass.simpleName}${indicator(e.message.orEmpty())}")
            throw e
        }
    }

    fun closePending(status: String) {
        active.get()?.let { finish(it, "estado=$status") }
    }

    private fun finish(call: Call, result: String) {
        if (!active.compareAndSet(call, null)) return
        val elapsed = (System.nanoTime() - call.start) / 1_000_000L
        Log.d(TAG, "${call.info} finMs=${System.currentTimeMillis()} duracionMs=$elapsed $result")
    }

    // Solo diagnóstico. Nunca incluir URL, infohash, cabeceras ni mensajes externos.
    fun linkInfo(link: ExtractorLink): String {
        val path = link.url.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        val kind = when {
            link.type == ExtractorLinkType.MAGNET || path.startsWith("magnet:", true) -> {
                magnets.incrementAndGet()
                "MAGNET"
            }
            link.type == ExtractorLinkType.TORRENT || path.endsWith(".torrent", true) ||
                path.startsWith("torrent:", true) -> {
                torrents.incrementAndGet()
                "TORRENT"
            }
            path.startsWith("p2p:", true) || path.startsWith("acestream:", true) -> {
                otherP2p.incrementAndGet()
                "P2P"
            }
            else -> null
        }
        val marker = indicator("${link.name} ${link.source} $path")
        return "tipoSDK=${link.type}$marker" + if (kind == null) "" else " claseP2P=$kind ${counts()}"
    }

    companion object {
        private const val TAG = BaseCatalogProvider.TAG
        private val marker = Regex("""altcha|captcha|webview|turnstile|cloudflare|verificaci[oó]n|verification|\bbot\b|xxx""", RegexOption.IGNORE_CASE)
        private fun indicator(text: String) = marker.find(text)?.let { " indicio=${it.value}" }.orEmpty()

        fun safe(text: String): String = if (text.contains("://") || text.startsWith("magnet:", true)) {
            "[URL omitida]"
        } else text.replace('\n', ' ').replace('\r', ' ')
    }
}
