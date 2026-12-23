package com.catalogos.peliculas

import android.content.Context
import com.catalogos.catalogopeliculas.BuildConfig
import com.catalogos.core.BaseCatalogProvider
import com.catalogos.core.CatalogSettingsDialog
import com.catalogos.core.DefaultCatalogProfiles
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CatalogoPeliculasPlugin : Plugin() {
    override fun load(context: Context) {
        val provider = BaseCatalogProvider(
            profile = DefaultCatalogProfiles.PELICULAS,
            defaultTmdbKey = BuildConfig.TMDB_API_KEY
        )
        registerMainAPI(provider)
        openSettings = { ctx ->
            CatalogSettingsDialog.show(ctx, provider)
        }
    }
}
