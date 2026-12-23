package com.catalogos.doramas

import android.content.Context
import com.catalogos.catalogodoramas.BuildConfig
import com.catalogos.core.BaseCatalogProvider
import com.catalogos.core.CatalogSettingsDialog
import com.catalogos.core.DefaultCatalogProfiles
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CatalogoDoramasPlugin : Plugin() {
    override fun load(context: Context) {
        val provider = BaseCatalogProvider(
            profile = DefaultCatalogProfiles.DORAMAS,
            defaultTmdbKey = BuildConfig.TMDB_API_KEY
        )
        registerMainAPI(provider)
        openSettings = { ctx ->
            CatalogSettingsDialog.show(ctx, provider)
        }
    }
}
