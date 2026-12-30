package com.hamyra

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class Hamyra : MainAPI() {
    override var mainUrl = SITE_URL
    override var name = "Hamyra"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val SITE_URL = "https://www.hamyra.xyz"
        private const val FALLBACK_API_URL = "https://api.hamyra.xyz"
        private const val DEFAULT_STREAM_REFERER = "https://watch.movielink.tv/"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val CACHE_TTL_MS = 5 * 60 * 1000L

        private val JSON_HEADERS = mapOf(
            "Accept" to "application/json",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        @Volatile
        private var resolvedApiUrl: String? = null

        @Volatile
        private var remoteDisabledHosts: List<String> = emptyList()

        @Volatile
        private var configFetched = false

        private val jsonCache = ConcurrentHashMap<String, Pair<Long, String>>()

        private suspend fun ensureRemoteConfig() {
            if (configFetched) return
            configFetched = true
            try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 6).text
                val json = JSONObject(text)
                val remote = json.optString("hamyra").trim().trimEnd('/')
                if (remote.startsWith("http")) resolvedApiUrl = remote
                val arr = json.optJSONArray("disabledHosts")
                if (arr != null) {
                    val list = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim().lowercase()
                        if (s.isNotEmpty()) list.add(s)
                    }
                    remoteDisabledHosts = list
                }
            } catch (_: Throwable) {
            }
        }

        suspend fun getApiBaseUrl(): String {
            ensureRemoteConfig()
            return resolvedApiUrl ?: FALLBACK_API_URL
        }

        private fun isHostDisabled(url: String): Boolean {
            val lower = url.lowercase()
            return remoteDisabledHosts.any { lower.contains(it) }
        }

        private suspend fun fetchJsonWithRetry(
            url: String,
            timeoutSec: Long = 20L,
            useCache: Boolean = true
        ): JSONObject {
            if (useCache) {
                val cached = jsonCache[url]
                if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) {
                    return JSONObject(cached.second)
                }
            }
            var lastErr: Throwable? = null
            for (attempt in 1..2) {
                try {
                    val res = app.get(url, headers = JSON_HEADERS, timeout = timeoutSec)
                    if (res.code in 200..299) {
                        val body = res.text
                        if (body.isNotBlank()) {
                            if (useCache) {
                                if (jsonCache.size > 60) jsonCache.clear()
                                jsonCache[url] = System.currentTimeMillis() to body
                            }
                            return JSONObject(body)
                        }
                    }
                    lastErr = RuntimeException("HTTP ${res.code} from $url")
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
            throw lastErr ?: RuntimeException("Failed to fetch $url")
        }

        private fun encodeQuery(value: String): String =
            URLEncoder.encode(value, "UTF-8")

        private fun cleanTitle(raw: String): String =
            raw.replace(Regex("\\s+"), " ").trim()

        private fun extractYear(raw: String?): Int? {
            if (raw.isNullOrBlank()) return null
            return Regex("(19|20)\\d{2}").find(raw)?.value?.toIntOrNull()
        }

        private fun extractSlug(urlOrSlug: String): String {
            val trimmed = urlOrSlug.trim()
            val querySlug = Regex("[?&]slug=([^&]+)").find(trimmed)?.groupValues?.getOrNull(1)
            if (!querySlug.isNullOrBlank()) return querySlug
            val pathSlug = Regex("/watch/mlbd/([^/?#]+)").find(trimmed)?.groupValues?.getOrNull(1)
            if (!pathSlug.isNullOrBlank()) return pathSlug
            return trimmed.trimEnd('/').substringAfterLast('/')
        }

        private fun isSeriesKind(kind: String?, typeBadge: String? = null): Boolean {
            val k = (kind ?: "").lowercase()
            val t = (typeBadge ?: "").lowercase()
            return k in setOf("series", "drama", "tv", "show") ||
                t.contains("series") || t.contains("drama")
        }

        private fun parseSearchQuality(badge: String?, tag: String?): SearchQuality? {
            val combined = "${badge ?: ""} ${tag ?: ""}".lowercase()
            return when {
                combined.contains("2160") || combined.contains("4k") -> SearchQuality.UHD
                combined.contains("hdts") || combined.contains("cam") -> SearchQuality.Cam
                combined.contains("web-dl") || combined.contains("webrip") ||
                    combined.contains("bluray") || combined.contains("full hd") ||
                    combined.contains("1080") || combined.contains("720") ||
                    combined.contains("hd") -> SearchQuality.HD
                else -> null
            }
        }

        private fun parseQualityInt(quality: String?, label: String?): Int {
            val q = (quality ?: "").trim().lowercase()
            val l = (label ?: "").trim().lowercase()
            return when {
                q == "4" || q.contains("2160") || q.contains("4k") ||
                    l.contains("2160") || l.contains("4k") -> Qualities.P2160.value
                q.contains("1080") || l.contains("1080") -> Qualities.P1080.value
                q.contains("720") || l.contains("720") -> Qualities.P720.value
                q.contains("480") || l.contains("480") -> Qualities.P480.value
                q.contains("360") || l.contains("360") -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
        }

        private fun formatQualityLabel(src: JSONObject): String {
            val rawLabel = src.optString("quality_label")
                .ifBlank { src.optString("quality") }
                .replace("🔥", "")
                .trim()
                .ifBlank { "Auto" }
            val hevc = src.optBoolean("hevc", false)
            val size = src.optString("size").trim()
            val parts = mutableListOf(rawLabel)
            if (hevc && !rawLabel.contains("HEVC", ignoreCase = true)) {
                parts.add("HEVC")
            }
            if (size.isNotBlank()) {
                parts.add(size)
            }
            return parts.joinToString(" • ")
        }
    }

    override val mainPage = mainPageOf(
        "/mlbd/updates" to "Latest Updates",
        "/mlbd/list" to "Latest Releases",
        "/mlbd/category?kind=language&slug=tamil-dubbed" to "Tamil Dubbed",
        "/mlbd/category?kind=language&slug=tamil" to "Tamil",
        "/mlbd/category?kind=language&slug=multi-audio" to "Multi-Audio",
        "/mlbd/category?kind=language&slug=malayalam" to "Malayalam",
        "/mlbd/category?kind=language&slug=telugu" to "Telugu",
        "/mlbd/category?kind=language&slug=hindi" to "Hindi",
        "/mlbd/category?kind=language&slug=hindi-dubbed" to "Hindi Dubbed",
        "/mlbd/category?kind=language&slug=bangla" to "Bangla",
        "/mlbd/category?kind=language&slug=dual-audio" to "Dual Audio",
        "/mlbd/category?kind=language&slug=english" to "English",
        "/mlbd/category?kind=type&slug=movie" to "Movies",
        "/mlbd/category?kind=type&slug=series" to "Web Series",
        "/mlbd/category?kind=type&slug=anime" to "Anime",
        "/mlbd/category?kind=language&slug=korean" to "Korean"
    )

    private fun JSONObject.toSearchResponse(): SearchResponse? {
        val slug = optString("slug").trim()
        val title = cleanTitle(optString("title"))
        if (slug.isBlank() || title.isBlank()) return null

        val poster = optString("poster").trim().takeIf { it.startsWith("http") }
        val year = optInt("year", 0).takeIf { it in 1901..2100 }
        val quality = parseSearchQuality(optString("quality_badge"), optString("quality_tag"))
        val href = "$SITE_URL/watch/mlbd/$slug"

        return if (isSeriesKind(optString("kind"), optString("type_badge"))) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val apiBase = getApiBaseUrl()
        val path = request.data
        val isUpdates = path == "/mlbd/updates"
        if (isUpdates && page > 1) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val url = when {
            isUpdates -> "$apiBase$path"
            path.contains("?") -> "$apiBase$path&page=$page"
            else -> "$apiBase$path?page=$page"
        }

        val json = fetchJsonWithRetry(url, timeoutSec = 20L, useCache = true)
        val items = json.optJSONArray("items") ?: JSONArray()
        val results = mutableListOf<SearchResponse>()
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            obj.toSearchResponse()?.let { results.add(it) }
        }

        val totalPages = json.optInt("total_pages", 1)
        val hasNext = !isUpdates && page < totalPages && results.isNotEmpty()
        return newHomePageResponse(request.name, results, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val apiBase = getApiBaseUrl()
        val url = "$apiBase/mlbd/search?q=${encodeQuery(q)}"
        val json = fetchJsonWithRetry(url, timeoutSec = 20L, useCache = true)
        val items = json.optJSONArray("items") ?: JSONArray()
        val results = mutableListOf<SearchResponse>()
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            obj.toSearchResponse()?.let { results.add(it) }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = extractSlug(url)
        if (slug.isBlank()) return null

        val apiBase = getApiBaseUrl()
        val detail = fetchJsonWithRetry(
            "$apiBase/mlbd/detail?slug=${encodeQuery(slug)}",
            timeoutSec = 25L,
            useCache = true
        )
        if (!detail.optBoolean("ok", true)) return null

        val title = cleanTitle(detail.optString("title"))
        if (title.isBlank()) return null

        val poster = detail.optString("poster").trim().takeIf { it.startsWith("http") }
        val screenshots = detail.optJSONArray("screenshots")
        val backdrop = if (screenshots != null && screenshots.length() > 0) {
            screenshots.optString(0).trim().takeIf { it.startsWith("http") }
        } else null

        val language = detail.optString("language").trim()
        val rawDesc = detail.optString("description").trim()
        val released = detail.optString("released").trim()
        val year = detail.optInt("year", 0).takeIf { it in 1901..2100 }
            ?: extractYear(released)
            ?: extractYear(title)

        val genreRaw = detail.optString("genre").trim()
        val tags = genreRaw
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (language.isNotBlank() && tags.none { it.equals(language, ignoreCase = true) }) {
            tags.add(0, language)
        }

        val score = detail.optDouble("imdb_rating", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }
            ?.let { Score.from10(it) }

        val metaParts = mutableListOf<String>()
        if (language.isNotBlank()) metaParts.add("Audio: $language")
        if (released.isNotBlank()) metaParts.add("Released: $released")
        val plot = buildString {
            if (rawDesc.isNotBlank()) append(rawDesc)
            if (metaParts.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(metaParts.joinToString(" • "))
            }
        }.ifBlank { null }

        val canonicalUrl = "$SITE_URL/watch/mlbd/$slug"
        val episodesArr = detail.optJSONArray("episodes")
        val isSeries = (episodesArr != null && episodesArr.length() > 0) ||
            isSeriesKind(detail.optString("kind"))

        if (isSeries && episodesArr != null && episodesArr.length() > 0) {
            val episodes = mutableListOf<Episode>()
            for (i in 0 until episodesArr.length()) {
                val ep = episodesArr.optJSONObject(i) ?: continue
                val sources = ep.optJSONArray("sources") ?: JSONArray()
                if (sources.length() == 0) continue

                val seasonNum = ep.optInt("season", 1).coerceAtLeast(1)
                val epNum = ep.optInt("number", i + 1).coerceAtLeast(1)
                val epLabel = cleanTitle(ep.optString("label")).ifBlank { "Episode $epNum" }
                val subtitles = ep.optJSONArray("subtitles") ?: JSONArray()

                val summary = (0 until sources.length()).mapNotNull { idx ->
                    val s = sources.optJSONObject(idx) ?: return@mapNotNull null
                    val q = s.optString("quality_label")
                        .ifBlank { s.optString("quality") }
                        .replace("🔥", "")
                        .trim()
                    val sz = s.optString("size").trim()
                    if (q.isBlank() && sz.isBlank()) null
                    else listOf(q, sz).filter { it.isNotBlank() }.joinToString(" ")
                }.take(4).joinToString(" · ")

                val payload = JSONObject()
                    .put("sources", sources)
                    .put("subtitles", subtitles)
                    .toString()

                episodes.add(
                    newEpisode(payload) {
                        this.name = epLabel
                        this.season = seasonNum
                        this.episode = epNum
                        this.description = summary.ifBlank { null }
                    }
                )
            }

            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, canonicalUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.year = year
                    this.plot = plot
                    this.tags = tags.ifEmpty { null }
                    this.score = score
                }
            }
        }

        val watchSources = detail.optJSONArray("watch_sources") ?: JSONArray()
        val finalSources = JSONArray()
        for (i in 0 until watchSources.length()) {
            watchSources.optJSONObject(i)?.let { finalSources.put(it) }
        }
        if (finalSources.length() == 0) {
            val watchUrl = detail.optString("watch_url").trim()
            if (watchUrl.startsWith("http")) {
                finalSources.put(
                    JSONObject()
                        .put("url", watchUrl)
                        .put("quality_label", detail.optString("quality").ifBlank { "Auto" })
                        .put("headers", JSONObject().put("Referer", DEFAULT_STREAM_REFERER))
                )
            }
        }

        val moviePayload = JSONObject()
            .put("sources", finalSources)
            .put("subtitles", detail.optJSONArray("subtitles") ?: JSONArray())
            .toString()

        return newMovieLoadResponse(title, canonicalUrl, TvType.Movie, moviePayload) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.tags = tags.ifEmpty { null }
            this.score = score
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureRemoteConfig()
        val payload = try {
            JSONObject(data)
        } catch (_: Throwable) {
            return false
        }

        val subtitles = payload.optJSONArray("subtitles")
        if (subtitles != null) {
            for (i in 0 until subtitles.length()) {
                val sub = subtitles.optJSONObject(i) ?: continue
                val subUrl = sub.optString("url").trim()
                if (!subUrl.startsWith("http") || isHostDisabled(subUrl)) continue
                val subLang = sub.optString("label")
                    .ifBlank { sub.optString("lang") }
                    .ifBlank { sub.optString("language") }
                    .ifBlank { "Subtitle" }
                subtitleCallback.invoke(newSubtitleFile(subLang, subUrl))
            }
        }

        val sources = payload.optJSONArray("sources") ?: return false
        val orderedSources = (0 until sources.length())
            .mapNotNull { sources.optJSONObject(it) }
            .sortedWith(
                compareByDescending<JSONObject> { src ->
                    val qInt = parseQualityInt(src.optString("quality"), src.optString("quality_label"))
                    if (qInt == Qualities.Unknown.value && src.optBoolean("is_best", false)) Qualities.P1080.value else qInt
                }.thenByDescending { src -> if (src.optBoolean("is_best", false)) 1 else 0 }
            )

        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        var emitted = false

        for (src in orderedSources) {
            val rawUrl = src.optString("url").trim()
            if (!rawUrl.startsWith("http") || isHostDisabled(rawUrl)) continue

            val parsedQuality = parseQualityInt(src.optString("quality"), src.optString("quality_label"))
            val qualityInt = if (parsedQuality == Qualities.Unknown.value && src.optBoolean("is_best", false)) {
                Qualities.P1080.value
            } else parsedQuality
            val label = formatQualityLabel(src)

            val headersObj = src.optJSONObject("headers")
            val referer = headersObj?.optString("Referer")?.trim()?.takeIf { it.isNotBlank() }
                ?: DEFAULT_STREAM_REFERER

            val isHls = rawUrl.contains("/playstream.m3u8") || rawUrl.contains(".m3u8")
            val hlsUrl = when {
                isHls -> rawUrl
                rawUrl.contains("/mlbd/playstream?") ->
                    rawUrl.replace("/mlbd/playstream?", "/mlbd/playstream.m3u8?")
                else -> null
            }
            val mkvUrl = when {
                rawUrl.contains("/mlbd/playstream.m3u8?") ->
                    rawUrl.replace("/mlbd/playstream.m3u8?", "/mlbd/playstream?")
                !isHls -> rawUrl
                else -> null
            }

            // Direct seekable MKV (ideal for downloads & full native audio track switching).
            if (mkvUrl != null && !isHostDisabled(mkvUrl) && seenUrls.add(mkvUrl)) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name • $label [MKV]",
                        url = mkvUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = qualityInt
                        this.referer = referer
                    }
                )
                emitted = true
            }

            // Adaptive HLS master playlist (multi-audio & embedded subtitles).
            if (hlsUrl != null && !isHostDisabled(hlsUrl) && seenUrls.add(hlsUrl)) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name • $label [HLS]",
                        url = hlsUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.quality = qualityInt
                        this.referer = referer
                    }
                )
                emitted = true
            }
        }

        return emitted
    }
}
