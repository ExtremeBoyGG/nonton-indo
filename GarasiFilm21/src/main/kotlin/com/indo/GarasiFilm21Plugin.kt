package com.indo

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GarasiFilm21Plugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(GarasiFilm21())
    }
}
