package com.flicx

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FlicxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Flicx())
    }
}
