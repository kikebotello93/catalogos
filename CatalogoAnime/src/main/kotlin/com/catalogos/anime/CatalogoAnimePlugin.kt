package com.catalogos.anime

import android.content.Context
import com.catalogos.core.BaseCatalogProvider
import com.catalogos.core.CatalogSettingsDialog
import com.catalogos.core.DefaultCatalogProfiles
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CatalogoAnimePlugin : Plugin() {
    override fun load(context: Context) {
        val provider = BaseCatalogProvider(profile = DefaultCatalogProfiles.ANIME)
        registerMainAPI(provider)
        openSettings = { ctx ->
            CatalogSettingsDialog.show(ctx, provider)
        }
    }
}
