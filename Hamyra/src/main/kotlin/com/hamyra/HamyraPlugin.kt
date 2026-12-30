package com.hamyra

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HamyraPlugin : Plugin() {
    override fun load(context: Context) {
        // Keep extractors strictly internal so other installed plugins never hijack or get hijacked.
        registerMainAPI(Hamyra())
    }
}
