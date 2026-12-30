version = 2

android {
    namespace = "com.mkv"
}

cloudstream {
    description = "MkvBase v2 (mkvbase.site) — Isolated internal extractors (HubCloud/VCloud/GDFlix/HubDrive), remote domains.json + dead-host blocklist, safe cookie/URL decoding, optimized PoW, fixed sequel/year/multi-episode matching."
    authors = listOf("CustomFix")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    requiresResources = false
    language = "hi"
}

dependencies {
    val compileOnly by configurations
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
