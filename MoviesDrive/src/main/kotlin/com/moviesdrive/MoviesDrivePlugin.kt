package com.moviesdrive

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviesDrivePlugin : Plugin() {
    override fun load(context: Context) {
        // Keep extractors strictly internal so other installed plugins never hijack or get hijacked.
        registerMainAPI(MoviesDrive())
    }
}
