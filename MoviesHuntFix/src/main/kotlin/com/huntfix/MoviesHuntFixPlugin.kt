package com.huntfix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviesHuntFixPlugin : Plugin() {
    override fun load(context: Context) {
        // Only register MainAPI; mirror extractors are called directly inside MoviesHuntFixProvider
        // so this plugin never hijacks stream labels from ExtraFlix or other plugins.
        registerMainAPI(MoviesHuntFixProvider())
    }
}
