version = 2

cloudstream {
    description = "Flicx v2 (fli.cx) — Fixes 403/Retry connection (browser UA + Accept-Language headers, 30s timeout + auto retry), 2.9M titles (Tamil, Malayalam, Telugu, Hindi, 4K HLS, VTT subs)."
    authors = listOf("Custom")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    requiresResources = false
    language = "en"
    iconUrl = "https://fli.cx/favicon.png"
}

android {
    namespace = "com.flicx"
}
