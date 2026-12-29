package com.mirrorplayer

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MirrorPlayerPlugin : Plugin() {
    override fun load(context: Context) {
        // Keep all resolvers isolated inside this plugin (no global extractor hijacking).
        registerMainAPI(MirrorPlayer())
    }
}
