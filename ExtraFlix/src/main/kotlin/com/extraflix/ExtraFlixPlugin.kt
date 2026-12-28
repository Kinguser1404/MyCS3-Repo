package com.extraflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ExtraFlixPlugin : Plugin() {
    override fun load(context: Context) {
        // Only register MainAPI; mirror extractors are called directly inside ExtraFlixProvider
        // so other plugins' global extractors never hijack ExtraFlix stream labels or logic.
        registerMainAPI(ExtraFlixProvider())
    }
}
