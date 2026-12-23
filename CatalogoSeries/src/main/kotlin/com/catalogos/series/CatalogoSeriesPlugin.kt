package com.catalogos.series

import android.content.Context
import com.catalogos.catalogoseries.BuildConfig
import com.catalogos.core.BaseCatalogProvider
import com.catalogos.core.CatalogSettingsDialog
import com.catalogos.core.DefaultCatalogProfiles
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CatalogoSeriesPlugin : Plugin() {
    override fun load(context: Context) {
        val provider = BaseCatalogProvider(
            profile = DefaultCatalogProfiles.SERIES,
            defaultTmdbKey = BuildConfig.TMDB_API_KEY
        )
        registerMainAPI(provider)
        openSettings = { ctx ->
            CatalogSettingsDialog.show(ctx, provider)
        }
    }
}
