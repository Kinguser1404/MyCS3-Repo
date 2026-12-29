package com.tamilyogi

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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class TamilYogi : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "TamilYogi"
    override val hasMainPage = true
    override var lang = "ta"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie)

    companion object {
        private const val FALLBACK_MAIN_URL = "https://tamilyogi.equipment"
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
                val remote = json.optString("tamilyogi").trim().trimEnd('/')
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

        fun isHostDisabled(url: String): Boolean {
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
        "movies" to "Latest Movies",
        "genre/tamil" to "Tamil",
        "genre/tamil-dubbed" to "Tamil Dubbed",
        "genre/tamil-dubbed-anime" to "Tamil Anime",
        "genre/malayalam" to "Malayalam",
        "genre/telugu" to "Telugu",
        "genre/hindi" to "Hindi"
    )

    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")

    private fun fixUrlAbs(raw: String, base: String): String {
        val u = raw.trim()
        return when {
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$base$u"
            else -> "$base/$u"
        }
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val linkEl = this.selectFirst("a[href]") ?: return null
        val href = linkEl.attr("href").trim()
        if (href.isEmpty() || href.contains("/tvshows/")) return null
        val absUrl = fixUrlAbs(href, base)

        val aria = linkEl.attr("aria-label").trim()
        val imgEl = this.selectFirst("img")
        val altTxt = if (imgEl != null) imgEl.attr("alt").replace(" poster", "", ignoreCase = true).trim() else ""
        val titleEl = this.selectFirst("h2, h3, .ty-archive-title, .ty-search-title")
        val titleTxt = if (titleEl != null) titleEl.text().trim() else ""
        val title = aria.ifBlank { titleTxt }.ifBlank { altTxt }.ifBlank { return null }

        val posterRaw = if (imgEl != null) {
            imgEl.attr("data-src").ifBlank { imgEl.attr("src") }.trim()
        } else ""
        val poster = if (posterRaw.isNotEmpty() && !posterRaw.startsWith("data:")) {
            fixUrlAbs(posterRaw, base)
        } else null

        val year = yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return newMovieSearchResponse(title, absUrl, TvType.Movie) {
            this.posterUrl = poster
            this.year = year
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val path = request.data.trim('/')
        val pageUrl = if (page <= 1) "$base/$path/" else "$base/$path/page/$page/"
        val html = fetchHtmlWithRetry(pageUrl, "$base/")
        val doc = Jsoup.parse(html, base)

        val items = doc.select("article.ty-archive-card, article.ty-search-card")
            .mapNotNull { it.toSearchResult(base) }
            .distinctBy { it.url }

        val hasNext = doc.selectFirst("a[href*=/page/${page + 1}/]") != null || items.size >= 16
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
        return doc.select("article.ty-search-card, article.ty-archive-card")
            .mapNotNull { it.toSearchResult(base) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val pageUrl = fixUrlAbs(url, base)
        val html = fetchHtmlWithRetry(pageUrl, "$base/", useCache = true)
        val doc = Jsoup.parse(html, base)

        val h1El = doc.selectFirst("h1")
        val h1Txt = if (h1El != null) h1El.text().trim() else ""
        val title = h1Txt.ifBlank {
            doc.title().substringBefore(" - Tamilyogi").substringBefore(" | ").trim()
        }.ifBlank { "TamilYogi" }

        val ogImgEl = doc.selectFirst("meta[property=og:image]")
        var poster: String? = if (ogImgEl != null) ogImgEl.attr("content").trim().ifBlank { null } else null
        if (poster == null) {
            val tmdbPoster = doc.selectFirst("img[src*=image.tmdb.org/t/p/w500], img[src*=image.tmdb.org]")
            if (tmdbPoster != null) {
                poster = tmdbPoster.attr("src").trim().ifBlank { null }
            }
        }

        val descEl = doc.selectFirst("meta[property=og:description]") ?: doc.selectFirst("meta[name=description]")
        val plot = if (descEl != null) descEl.attr("content").trim().ifBlank { null } else null
        val year = yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

        // Collect all server buttons (prioritize Tamil first)
        val servers = JSONArray()
        val seen = mutableSetOf<String>()
        for (btn in doc.select("button.cpx-server[data-url], [data-url]")) {
            val sUrl = btn.attr("data-url").trim()
            if (!sUrl.startsWith("http") || !seen.add(sUrl)) continue
            val sLang = btn.attr("data-lang").trim()
            servers.put(JSONObject().put("url", sUrl).put("lang", sLang))
        }

        val payload = JSONObject()
            .put("page", pageUrl)
            .put("servers", servers)
            .toString()

        return newMovieLoadResponse(title, pageUrl, TvType.Movie, payload) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val obj = try {
            JSONObject(data)
        } catch (_: Throwable) {
            return false
        }
        val pageRef = obj.optString("page").ifBlank { getLatestMainUrl() }
        val arr = obj.optJSONArray("servers") ?: return false
        val serverList = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val u = s.optString("url").trim()
            val l = s.optString("lang").trim()
            if (u.startsWith("http") && !isHostDisabled(u)) serverList.add(u to l)
        }
        if (serverList.isEmpty()) return false

        // Put Tamil servers first
        val sortedServers = serverList.sortedBy { if (it.second.contains("tamil", true)) 0 else 1 }
        val fallbackLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())

        val resolved = sortedServers.amap { (embedUrl, langName) ->
            resolveTamilYogiServer(
                embedUrl = embedUrl,
                langName = langName,
                pageRef = pageRef,
                subtitleCallback = subtitleCallback,
                fallbackCallback = { link -> fallbackLinks.add(link) }
            )
        }.flatten()
            .distinctBy { it.url }
            .sortedWith(compareByDescending<TyResolvedStream> { it.height }.thenBy { if (it.label.contains("Tamil", true)) 0 else 1 })

        resolved.forEach { emitTyStream(name, it, callback) }
        fallbackLinks.distinctBy { it.url }.forEach { callback.invoke(it) }

        return resolved.isNotEmpty() || fallbackLinks.isNotEmpty()
    }
}
