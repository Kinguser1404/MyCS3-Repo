version = 3

cloudstream {
    description = "Movies4u v3 — Connection timeout fix (30s timeout + auto retry + parallel mdrive episode fetch), auto domain updater, range-pack fix, fastdl.beer, HDR/HEVC/4K/Tamil tags."
    authors = listOf("Custom")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    requiresResources = false
    language = "en"
    iconUrl = "https://movies4u.fan/wp-content/uploads/2025/09/cropped-faviconV2-300x300.png"
}

android {
    namespace = "com.movies4u"
}
