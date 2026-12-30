package com.duafile

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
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
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class DuaFile : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "DuaFile"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://download.duafile.com"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val RESOLVE_PRIMARY = "https://movilax.lol/api/resolve"
        private const val RESOLVE_FALLBACK = "https://v2.movilax.lol/api/resolve"
        private const val RESOLVE_REFERER = "https://flaxmovies.xyz/"
        private const val RESOLVE_ORIGIN = "https://flaxmovies.xyz"
        private const val SUBTITLE_API = "https://sub.vdrk.site/v1"
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val HTML_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private val JSON_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private val RESOLVE_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json",
            "Origin" to RESOLVE_ORIGIN,
            "Referer" to RESOLVE_REFERER
        )

        @Volatile
        private var resolvedBaseUrl: String? = null

        @Volatile
        private var remoteDisabledHosts: List<String> = emptyList()

        @Volatile
        private var configFetched = false

        private val pageCache = ConcurrentHashMap<String, Pair<Long, String>>()

        private suspend fun ensureRemoteConfig() {
            if (configFetched) return
            configFetched = true
            try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 6).text
                val json = JSONObject(text)
                val remote = json.optString("duafile").trim().trimEnd('/')
                if (remote.startsWith("http")) resolvedBaseUrl = remote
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

        suspend fun getLatestMainUrl(): String {
            ensureRemoteConfig()
            return resolvedBaseUrl ?: FALLBACK_MAIN_URL
        }

        private fun isHostDisabled(url: String): Boolean {
            val lower = url.lowercase()
            return remoteDisabledHosts.any { lower.contains(it) }
        }

        private suspend fun fetchWithRetry(
            url: String,
            headers: Map<String, String>,
            timeoutSec: Long = 20L,
            useCache: Boolean = true
        ): String {
            if (useCache) {
                val cached = pageCache[url]
                if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) {
                    return cached.second
                }
            }
            var lastErr: Throwable? = null
            for (attempt in 1..2) {
                try {
                    val res = app.get(url, headers = headers, timeout = timeoutSec)
                    if (res.code in 200..299) {
                        val body = res.text
                        if (body.isNotBlank()) {
                            if (useCache) {
                                if (pageCache.size > 60) pageCache.clear()
                                pageCache[url] = System.currentTimeMillis() to body
                            }
                            return body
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

        private fun extractYear(raw: String?): Int? {
            if (raw.isNullOrBlank()) return null
            return Regex("(19|20)\\d{2}").find(raw)?.value?.toIntOrNull()
        }

        private fun isSeriesType(type: String?): Boolean {
            val t = (type ?: "").trim().lowercase()
            return t in setOf("series", "tv", "show", "drama", "anime")
        }

        private fun parseQualityInt(label: String?): Int {
            val l = (label ?: "").lowercase()
            return when {
                l.contains("2160") || l.contains("4k") -> Qualities.P2160.value
                l.contains("1440") -> Qualities.P1440.value
                l.contains("1080") -> Qualities.P1080.value
                l.contains("720") -> Qualities.P720.value
                l.contains("480") -> Qualities.P480.value
                l.contains("360") -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
        }
    }

    override val mainPage = mainPageOf(
        "/api/trending?type=movie&period=week&limit=24" to "Trending Movies",
        "/api/trending?type=series&period=week&limit=24" to "Trending Series",
        "/api/trending?type=movie&period=day&limit=24" to "Trending Today",
        "/browse?type=movie" to "Latest Movies",
        "/browse?type=series" to "Latest Series",
        "/browse?sort=views" to "Most Viewed",
        "/browse?category=action&type=movie" to "Action",
        "/browse?category=thriller&type=movie" to "Thriller",
        "/browse?category=science-fiction&type=movie" to "Sci-Fi",
        "/browse?category=horror&type=movie" to "Horror",
        "/browse?category=comedy&type=movie" to "Comedy",
        "/browse?category=drama&type=movie" to "Drama",
        "/browse?category=animation" to "Animation",
        "/browse?category=crime" to "Crime",
        "/browse?category=documentary" to "Documentary"
    )

    private fun jsonItemToSearchResponse(baseUrl: String, obj: JSONObject): SearchResponse? {
        val slug = obj.optString("slug").trim()
        val title = obj.optString("title").trim()
        if (slug.isBlank() || title.isBlank()) return null

        val href = "$baseUrl/post/$slug"
        val poster = obj.optString("poster_url").trim().takeIf { it.startsWith("http") }
        val year = obj.optInt("year", 0).takeIf { it in 1901..2100 }
        val score = obj.optDouble("imdb_rating", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }
            ?.let { Score.from10(it) }

        return if (isSeriesType(obj.optString("type"))) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val baseUrl = getLatestMainUrl()
        val path = request.data
        val isTrendingApi = path.startsWith("/api/trending")

        if (isTrendingApi) {
            if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val body = fetchWithRetry("$baseUrl$path", JSON_HEADERS, timeoutSec = 20L, useCache = true)
            val arr = JSONArray(body)
            val list = mutableListOf<SearchResponse>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                jsonItemToSearchResponse(baseUrl, obj)?.let { list.add(it) }
            }
            return newHomePageResponse(request.name, list, hasNext = false)
        }

        val sep = if (path.contains("?")) "&" else "?"
        val html = fetchWithRetry("$baseUrl$path${sep}page=$page", HTML_HEADERS, timeoutSec = 20L, useCache = true)
        val doc = Jsoup.parse(html, baseUrl)
        val cards = doc.select("a.card[href*='/post/']")
        val seen = HashSet<String>()
        val list = mutableListOf<SearchResponse>()

        for (el in cards) {
            val href = el.absUrl("href").trim().ifBlank { continue }
            if (!seen.add(href)) continue
            val title = el.selectFirst(".card-title")?.text()?.trim()
                ?.ifBlank { el.selectFirst("img")?.attr("alt")?.trim() }
                .orEmpty()
            if (title.isBlank()) continue

            val poster = el.selectFirst("img")?.attr("src")?.trim()?.takeIf { it.startsWith("http") }
            val year = extractYear(el.selectFirst(".card-year")?.text())
            val badge = el.selectFirst(".card-type-badge")?.text()?.trim().orEmpty()

            val item = if (isSeriesType(badge)) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                }
            }
            list.add(item)
        }

        val hasNext = list.isNotEmpty() && doc.select("a[href*='page=${page + 1}']").isNotEmpty()
        return newHomePageResponse(request.name, list, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val baseUrl = getLatestMainUrl()
        val body = fetchWithRetry(
            "$baseUrl/api/search?q=${encodeQuery(q)}",
            JSON_HEADERS,
            timeoutSec = 20L,
            useCache = true
        )
        val arr = JSONArray(body)
        val list = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            jsonItemToSearchResponse(baseUrl, obj)?.let { list.add(it) }
        }
        return list
    }

    override suspend fun load(url: String): LoadResponse? {
        val baseUrl = getLatestMainUrl()
        val fullUrl = when {
            url.startsWith("http") -> url
            url.startsWith("/") -> "$baseUrl$url"
            else -> "$baseUrl/post/$url"
        }

        val html = fetchWithRetry(fullUrl, HTML_HEADERS, timeoutSec = 25L, useCache = true)
        val doc = Jsoup.parse(html, baseUrl)

        val tmdbId = Regex("""var\s+postId\s*=\s*"(\d+)"""").find(html)?.groupValues?.getOrNull(1)
            ?: doc.selectFirst(".ep-row[data-tmdb-id]")?.attr("data-tmdb-id")
                ?.takeIf { it.all(Char::isDigit) && it.isNotBlank() }
            ?: return null

        val postType = Regex("""var\s+postType\s*=\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
            ?.trim()?.lowercase()
            ?: "movie"

        val imdbId = doc.selectFirst("[data-imdb-id]")?.attr("data-imdb-id")
            ?.takeIf { it.startsWith("tt") }
            ?: Regex("""\b(tt\d{6,10})\b""").find(html)?.groupValues?.getOrNull(1)

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?.ifBlank { doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - DuaFile")?.trim() }
            .orEmpty()
        if (title.isBlank()) return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("http") }
        val backdrop = Regex("""https://image\.tmdb\.org/t/p/(?:original|w1280)/[^"'\s)]+""")
            .find(html)?.value

        val plot = doc.selectFirst("#synopsisText")?.text()?.trim()
            ?.ifBlank { doc.selectFirst("meta[name=description]")?.attr("content")?.trim() }
            ?.takeIf { it.isNotBlank() }

        val year = extractYear(doc.title())
            ?: extractYear(fullUrl)

        val rating = Regex("""(?i)(?:IMDb|rating)[^<\n]{0,40}(\d\.\d)""")
            .find(html)?.groupValues?.getOrNull(1)
            ?.toDoubleOrNull()
            ?.takeIf { it in 0.1..10.0 }
            ?.let { Score.from10(it) }

        val tags = mutableListOf<String>()
        val catJson = Regex("""var\s+postCategories\s*=\s*(\[[^\n]+\]);""").find(html)?.groupValues?.getOrNull(1)
        if (!catJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(catJson)
                for (i in 0 until arr.length()) {
                    val nameStr = arr.optJSONObject(i)?.optString("name")?.trim()
                    if (!nameStr.isNullOrBlank()) tags.add(nameStr)
                }
            } catch (_: Throwable) {
            }
        }

        val epRows = doc.select("div.ep-row[data-season][data-episode]")
        if (isSeriesType(postType) || epRows.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()
            val seenEp = HashSet<String>()
            for (row in epRows) {
                val seasonNum = row.attr("data-season").toIntOrNull() ?: continue
                val epNum = row.attr("data-episode").toIntOrNull() ?: continue
                val key = "${seasonNum}x${epNum}"
                if (!seenEp.add(key)) continue

                val rowTmdb = row.attr("data-tmdb-id").takeIf { it.all(Char::isDigit) && it.isNotBlank() }
                    ?: tmdbId
                val rowImdb = row.attr("data-imdb-id").takeIf { it.startsWith("tt") } ?: imdbId
                val epTitle = row.attr("data-episode-title").trim().ifBlank { "Episode $epNum" }
                val airDate = row.attr("data-air-date").trim().takeIf { it.isNotBlank() }

                val payload = JSONObject()
                    .put("type", "tv")
                    .put("tmdbId", rowTmdb)
                    .put("imdbId", rowImdb ?: "")
                    .put("season", seasonNum)
                    .put("episode", epNum)
                    .toString()

                episodes.add(
                    newEpisode(payload) {
                        this.name = epTitle
                        this.season = seasonNum
                        this.episode = epNum
                        this.description = airDate?.let { "Aired: $it" }
                    }
                )
            }

            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, fullUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.year = year
                    this.plot = plot
                    this.tags = tags.ifEmpty { null }
                    this.score = rating
                }
            }
        }

        val moviePayload = JSONObject()
            .put("type", "movie")
            .put("tmdbId", tmdbId)
            .put("imdbId", imdbId ?: "")
            .toString()

        return newMovieLoadResponse(title, fullUrl, TvType.Movie, moviePayload) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.tags = tags.ifEmpty { null }
            this.score = rating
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

        val type = payload.optString("type").ifBlank { "movie" }
        val tmdbId = payload.optString("tmdbId").trim()
        if (tmdbId.isBlank()) return false
        val season = payload.optInt("season", 1)
        val episode = payload.optInt("episode", 1)

        val resolveQuery = if (type == "tv") {
            "?type=tv&id=$tmdbId&season=$season&episode=$episode"
        } else {
            "?type=movie&id=$tmdbId"
        }

        val subUrl = if (type == "tv") {
            "$SUBTITLE_API/tv/$tmdbId/$season/$episode"
        } else {
            "$SUBTITLE_API/movie/$tmdbId"
        }

        val results = listOf("subs", "v1", "v2").amap { task ->
            when (task) {
                "subs" -> {
                    try {
                        val res = app.get(subUrl, headers = JSON_HEADERS, timeout = 8)
                        if (res.code in 200..299 && res.text.trimStart().startsWith("[")) {
                            task to JSONArray(res.text)
                        } else null
                    } catch (_: Throwable) {
                        null
                    }
                }
                else -> {
                    val endpoint = if (task == "v1") RESOLVE_PRIMARY else RESOLVE_FALLBACK
                    try {
                        val res = app.get("$endpoint$resolveQuery", headers = RESOLVE_HEADERS, timeout = 22)
                        if (res.code in 200..299) {
                            val json = JSONObject(res.text)
                            val arr = json.optJSONArray("sources")
                            if (arr != null && arr.length() > 0) task to json else null
                        } else null
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }

        val subsArr = results.firstOrNull { it?.first == "subs" }?.second as? JSONArray
        val resolvedJsons = results.filter { it?.first == "v1" || it?.first == "v2" }
            .mapNotNull { it?.second as? JSONObject }

        val seenSubLabels = HashSet<String>()
        var emittedSubs = 0

        if (subsArr != null) {
            // Prioritize English first, then other unique languages (cap at 25 to avoid clutter).
            val ordered = (0 until subsArr.length()).mapNotNull { subsArr.optJSONObject(it) }
                .sortedByDescending { it.optString("label").startsWith("English", ignoreCase = true) }
            for (sub in ordered) {
                if (emittedSubs >= 25) break
                val label = sub.optString("label").trim().ifBlank { continue }
                val file = sub.optString("file").ifBlank { sub.optString("url") }.trim()
                if (!file.startsWith("http") || isHostDisabled(file)) continue
                val key = label.replace(Regex("\\d+$"), "").trim().lowercase()
                if (!seenSubLabels.add(key)) continue
                subtitleCallback.invoke(newSubtitleFile(label, file))
                emittedSubs++
            }
        }

        if (resolvedJsons.isEmpty()) return false

        // Fallback to movilax subtitles only if sub.vdrk.site returned none.
        if (emittedSubs == 0) {
            for (rj in resolvedJsons) {
                val fallbackSubs = rj.optJSONArray("subtitles") ?: continue
                for (i in 0 until fallbackSubs.length()) {
                    if (emittedSubs >= 25) break
                    val sub = fallbackSubs.optJSONObject(i) ?: continue
                    val label = sub.optString("label").trim().ifBlank { continue }
                    val file = sub.optString("file").ifBlank { sub.optString("url") }.trim()
                    if (!file.startsWith("http") || isHostDisabled(file)) continue
                    val key = label.replace(Regex("\\d+$"), "").trim().lowercase()
                    if (!seenSubLabels.add(key)) continue
                    subtitleCallback.invoke(newSubtitleFile(label, file))
                    emittedSubs++
                }
            }
        }

        val merged = mutableListOf<JSONObject>()
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        for (rj in resolvedJsons) {
            val sources = rj.optJSONArray("sources") ?: continue
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val streamUrl = src.optString("url").trim()
                if (!streamUrl.startsWith("http") || isHostDisabled(streamUrl)) continue
                if (seenUrls.add(streamUrl)) merged.add(src)
            }
        }

        if (merged.isEmpty()) return false

        val sorted = merged.sortedWith(
            compareByDescending<JSONObject> { src -> parseQualityInt(src.optString("quality")) }
                .thenByDescending { src ->
                    val lang = src.optString("language").ifBlank { src.optString("lang") }.lowercase()
                    val q = src.optString("quality").lowercase()
                    when {
                        lang.contains("tamil") || q.contains("tamil") -> 3
                        lang.contains("multi") || q.contains("multi") -> 2
                        lang.contains("english") || lang.contains("original") -> 1
                        else -> 0
                    }
                }
        )

        var emitted = false
        for (src in sorted) {
            val streamUrl = src.optString("url").trim()
            val provider = src.optString("provider")
                .ifBlank { src.optString("server") }
                .ifBlank { src.optString("label") }
                .trim()
                .ifBlank { "Server" }
            val qualityLabel = src.optString("quality").trim().ifBlank { "Auto" }
            val langTag = src.optString("language")
                .ifBlank { src.optString("lang") }
                .trim()
            val fullLabel = buildString {
                append("$name • $provider • $qualityLabel")
                if (langTag.isNotBlank() && !qualityLabel.contains(langTag, ignoreCase = true)) {
                    append(" • $langTag")
                }
            }
            val rawType = src.optString("type").trim().lowercase()
            val isHls = rawType == "hls" || rawType == "m3u8" || streamUrl.contains(".m3u8")

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = fullLabel,
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = parseQualityInt(qualityLabel)
                    this.referer = RESOLVE_REFERER
                }
            )
            emitted = true
        }

        return emitted
    }
}
