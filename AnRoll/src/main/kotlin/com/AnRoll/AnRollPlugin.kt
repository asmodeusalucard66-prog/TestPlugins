package com.AnRoll
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
@CloudstreamPlugin
class AnRollPlugin : Plugin() {
override fun load(context: Context) {
registerMainAPI(AnRollProvider())
}
}
