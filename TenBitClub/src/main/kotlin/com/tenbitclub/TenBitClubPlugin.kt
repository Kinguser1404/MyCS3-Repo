package com.tenbitclub

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TenBitClubPlugin : Plugin() {
    override fun load(context: Context) {
        // Keep extractors strictly internal so other installed plugins never hijack or get hijacked.
        registerMainAPI(TenBitClub())
    }
}
