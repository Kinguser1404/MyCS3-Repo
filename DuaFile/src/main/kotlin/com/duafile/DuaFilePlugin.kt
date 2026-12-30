package com.duafile

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DuaFilePlugin : Plugin() {
    override fun load(context: Context) {
        // Keep extractors strictly internal so other installed plugins never hijack or get hijacked.
        registerMainAPI(DuaFile())
    }
}
