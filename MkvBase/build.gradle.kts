version = 3

android {
    namespace = "com.mkv"
}

cloudstream {
    description = "MkvBase v3 (mkvbase.site) — Strict target-episode filtering inside packs & file headers (fixes wrong episodes like E50-E68 playing), episode tag labels, isolated extractors, domains.json."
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
