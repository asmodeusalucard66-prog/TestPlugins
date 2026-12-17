package com.Gashita

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GashitaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(GashitaProvider())
    }
}
