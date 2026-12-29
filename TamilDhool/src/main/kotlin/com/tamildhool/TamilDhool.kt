package com.tamildhool

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class TamilDhool : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "TamilDhool"
    override val hasMainPage = true
    override var lang = "ta"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://www.tamildhool.tech"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val HTML_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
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
                val remote = json.optString("tamildhool").trim().trimEnd('/')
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

        private suspend fun fetchHtmlWithRetry(
            url: String,
            referer: String,
            timeoutSec: Long = 20L,
            useCache: Boolean = false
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
                    val res = app.get(url, referer = referer, headers = HTML_HEADERS, timeout = timeoutSec)
                    if (res.code in 200..299) {
                        val body = res.text
                        if (useCache && body.isNotEmpty()) {
                            if (pageCache.size > 60) pageCache.clear()
                            pageCache[url] = System.currentTimeMillis() to body
                        }
                        return body
                    }
                    lastErr = RuntimeException("HTTP ${res.code} from $url")
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
            throw lastErr ?: RuntimeException("Failed to fetch $url")
        }
    }

    override val mainPage = mainPageOf(
        "" to "Latest Episodes",
        "vijay-tv" to "Vijay TV",
        "vijay-tv/vijay-tv-show" to "Vijay TV Shows",
        "sun-tv" to "Sun TV",
        "sun-tv/sun-tv-show" to "Sun TV Shows",
        "zee-tamil" to "Zee Tamil"
    )

    private val yearRegex = Regex("""\b(20\d{2})\b""")
    private val dateSlugRegex = Regex("""\d{2}-\d{2}-\d{4}""")
    private val resRegex = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
    private val bunnyThumbRegex =
        Regex("""(https://vz-[a-z0-9\-]+\.b-cdn\.net/[a-f0-9\-]+)/thumbnail\.(?:jpg|webp|png)""", RegexOption.IGNORE_CASE)
    private val vplThumbRegex =
        Regex("""(https://media\.vibrantpulselab\.com)/thumbs/([a-f0-9]+)\.(?:webp|jpg|png)""", RegexOption.IGNORE_CASE)
    private val directM3u8Regex =
        Regex("""https?://[^"'\s<>\\]+\.m3u8(?:\?[^"'\s<>\\]*)?""", RegexOption.IGNORE_CASE)

    private fun fixUrlAbs(raw: String, base: String): String {
        val u = raw.trim()
        return when {
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$base$u"
            else -> "$base/$u"
        }
    }

    private fun heightToQuality(height: Int): Int {
        return when {
            height >= 1800 -> Qualities.P2160.value
            height >= 900 -> Qualities.P1080.value
            height >= 600 -> Qualities.P720.value
            height >= 400 -> Qualities.P480.value
            height > 0 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun qualityTag(height: Int): String {
        return when {
            height >= 1800 -> "4K"
            height >= 900 -> "1080p"
            height >= 600 -> "720p HD"
            height >= 400 -> "480p"
            height > 0 -> "${height}p"
            else -> "Auto"
        }
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val linkEl = this.selectFirst("div.post-thumb a[href]")
            ?: this.selectFirst("h2 a[href], h3 a[href], a[href]")
            ?: return null
        val href = linkEl.attr("href").trim()
        if (href.isEmpty()) return null
        val absUrl = fixUrlAbs(href, base)

        val titleAttr = linkEl.attr("title").trim()
        val headingEl = this.selectFirst("h2, h3, .entry-title")
        val headingTxt = if (headingEl != null) headingEl.text().trim() else ""
        val title = titleAttr.ifBlank { headingTxt }.ifBlank { linkEl.text().trim() }.ifBlank { return null }

        val imgEl = this.selectFirst("img")
        val posterRaw = if (imgEl != null) {
            imgEl.attr("data-src").ifBlank { imgEl.attr("src") }.trim()
        } else ""
        val poster = if (posterRaw.isNotEmpty() && !posterRaw.startsWith("data:")) {
            fixUrlAbs(posterRaw, base)
        } else null

        val year = yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return newMovieSearchResponse(title, absUrl, TvType.TvSeries) {
            this.posterUrl = poster
            this.year = year
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val path = request.data.trim('/')
        val pageUrl = when {
            path.isEmpty() && page <= 1 -> "$base/"
            path.isEmpty() -> "$base/page/$page/"
            page <= 1 -> "$base/$path/"
            else -> "$base/$path/page/$page/"
        }
        val html = fetchHtmlWithRetry(pageUrl, "$base/")
        val doc = Jsoup.parse(html, base)

        val items = doc.select("article.regular-post, article")
            .mapNotNull { it.toSearchResult(base) }
            .distinctBy { it.url }

        val hasNext = doc.selectFirst("a[href*=/page/${page + 1}/]") != null || items.size >= 10
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val base = getLatestMainUrl()
        mainUrl = base
        val encoded = URLEncoder.encode(q, "UTF-8")
        val html = fetchHtmlWithRetry("$base/?s=$encoded", "$base/")
        val doc = Jsoup.parse(html, base)
        return doc.select("article.regular-post, article")
            .mapNotNull { it.toSearchResult(base) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val pageUrl = fixUrlAbs(url, base)
        val html = fetchHtmlWithRetry(pageUrl, "$base/", useCache = true)
        val doc = Jsoup.parse(html, base)

        val h1El = doc.selectFirst("h1.entry-title, h1")
        val ogTitleEl = doc.selectFirst("meta[property=og:title]")
        val rawTitle = if (h1El != null) h1El.text().trim() else ""
        val ogTitle = if (ogTitleEl != null) ogTitleEl.attr("content").trim() else ""
        val title = rawTitle.ifBlank { ogTitle.substringBefore(" - TamilDhool").trim() }.ifBlank { "TamilDhool" }

        val ogImgEl = doc.selectFirst("meta[property=og:image]")
        var poster: String? = if (ogImgEl != null) {
            ogImgEl.attr("content").trim().ifBlank { null }
        } else null
        if (poster == null) {
            val contentImg = doc.selectFirst("figure.td-featured-thumb img[src], div.post-thumb img[src], img.wp-post-image[src]")
            if (contentImg != null) {
                poster = contentImg.attr("src").trim().ifBlank { null }
            }
        }

        val descEl = doc.selectFirst("meta[property=og:description]") ?: doc.selectFirst("meta[name=description]")
        val plot = if (descEl != null) descEl.attr("content").trim().ifBlank { null } else null
        val year = yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

        // If this is a show hub page without a specific episode date or direct video thumbs, list episodes
        val hasDirectStream = bunnyThumbRegex.containsMatchIn(html) || vplThumbRegex.containsMatchIn(html)
        if (!hasDirectStream && !dateSlugRegex.containsMatchIn(pageUrl)) {
            val articles = doc.select("article.regular-post, article")
            val eps = mutableListOf<Episode>()
            articles.forEachIndexed { idx, art ->
                val a = art.selectFirst("div.post-thumb a[href], h2 a[href], a[href]") ?: return@forEachIndexed
                val epUrl = fixUrlAbs(a.attr("href"), base)
                val epName = a.attr("title").ifBlank { a.text() }.trim().ifBlank { "Episode ${idx + 1}" }
                val img = art.selectFirst("img")
                val epPoster = if (img != null) img.attr("src").trim().ifBlank { null } else null
                eps.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.episode = idx + 1
                        this.posterUrl = epPoster
                    }
                )
            }
            if (eps.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, eps) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plot
                }
            }
        }

        return newMovieLoadResponse(title, pageUrl, TvType.TvSeries, pageUrl) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
        }
    }

    private data class VerifiedStream(
        val url: String,
        val server: String,
        val height: Int
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = getLatestMainUrl()
        val pageUrl = fixUrlAbs(data, base)
        val html = try {
            fetchHtmlWithRetry(pageUrl, "$base/", useCache = true)
        } catch (_: Throwable) {
            return false
        }

        val candidates = linkedMapOf<String, String>()
        // 1. VibrantPulseLab direct adaptive HLS (usually 720p HD + 480p + 360p)
        for (m in vplThumbRegex.findAll(html)) {
            val host = m.groupValues[1].trimEnd('/')
            val id = m.groupValues[2]
            candidates.putIfAbsent("$host/$id/playlist.m3u8", "HD Server")
        }
        // 2. BunnyCDN direct HLS (fast global edge, usually 480p)
        for (m in bunnyThumbRegex.findAll(html)) {
            val streamBase = m.groupValues[1].trimEnd('/')
            candidates.putIfAbsent("$streamBase/playlist.m3u8", "BunnyCDN")
        }
        // 3. Any direct .m3u8 fallback
        for (m in directM3u8Regex.findAll(html)) {
            candidates.putIfAbsent(m.value.trim(), "Direct")
        }

        val activeCandidates = candidates.entries.filter { !isHostDisabled(it.key) }
        if (activeCandidates.isEmpty()) return false

        val headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to "$base/",
            "Origin" to base,
            "Accept" to "*/*"
        )

        val verified = activeCandidates.amap { (streamUrl, serverName) ->
            try {
                val res = app.get(streamUrl, referer = "$base/", headers = headers, timeout = 6)
                if (res.code !in 200..299) return@amap null
                val body = res.text
                if (!body.contains("#EXTM3U")) return@amap null
                val maxH = resRegex.findAll(body)
                    .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                    .maxOrNull() ?: 0
                VerifiedStream(streamUrl, serverName, maxH)
            } catch (_: Throwable) {
                null
            }
        }.filterNotNull()
            .sortedByDescending { it.height }

        if (verified.isEmpty()) return false

        for (s in verified) {
            val tag = qualityTag(s.height)
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "TamilDhool [$tag - ${s.server}]",
                    url = s.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = heightToQuality(s.height)
                    this.headers = headers
                    this.referer = "$base/"
                }
            )
        }

        return true
    }
}
