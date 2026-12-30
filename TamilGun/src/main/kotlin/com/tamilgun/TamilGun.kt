package com.tamilgun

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
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class TamilGun : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "TamilGun"
    override val hasMainPage = true
    override var lang = "ta"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://tamilgun.now"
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

        private val DEFAULT_DISABLED_HOSTS = listOf(
            "ads.hitstamil",
            "doubleclick",
            "googlesyndication",
            "t.me/",
            "telegram"
        )

        @Volatile
        private var resolvedBaseUrl: String? = null

        @Volatile
        private var remoteDisabledHosts: List<String> = emptyList()

        @Volatile
        private var configFetched = false

        private val pageCache = ConcurrentHashMap<String, Pair<Long, String>>()
        private val streamCache = ConcurrentHashMap<String, Pair<Long, List<ResolvedStream>>>()

        private suspend fun ensureRemoteConfig() {
            if (configFetched) return
            configFetched = true
            try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 6).text
                val json = JSONObject(text)
                val remote = json.optString("tamilgun").trim().trimEnd('/')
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

        private fun isBlockedHost(url: String): Boolean {
            val lower = url.lowercase()
            if (DEFAULT_DISABLED_HOSTS.any { lower.contains(it) }) return true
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

    private data class ResolvedStream(
        val url: String,
        val label: String,
        val height: Int,
        val isHls: Boolean,
        val referer: String,
        val origin: String
    )

    override val mainPage = mainPageOf(
        "video-category/hd-movies" to "Tamil HD Movies",
        "video-category/dubbed-movies" to "Tamil Dubbed",
        "video-category/web-series" to "Web Series",
        "video-category/malayalam" to "Malayalam"
    )

    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val resRegex = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val iframeRegex = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val directMediaRegex =
        Regex("""https?://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""", RegexOption.IGNORE_CASE)
    private val escapedSourceRegex =
        Regex("""\\"label\\":\\"([^\\"]*)\\",\\"isEmbed\\":false,\\"sourceUrl\\":\\"(https?://[^\\"]+)\\"""")
    private val plainSourceRegex =
        Regex(""""label"\s*:\s*"([^"]*)"\s*,\s*"isEmbed"\s*:\s*false\s*,\s*"sourceUrl"\s*:\s*"(https?://[^"]+)"""")

    private fun originOf(url: String, fallback: String): String {
        return try {
            val u = URI(url)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) {
                "${u.scheme}://${u.host}"
            } else fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun fixUrlAbs(raw: String, base: String): String {
        val u = raw.trim().trimEnd('\\')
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

    private fun effectiveResolution(width: Int, height: Int): Int {
        // Handle CinemaScope / ultrawide streams (e.g. 1920x800 -> 1080p, 1280x536 -> 720p).
        return when {
            width >= 3500 || height >= 1800 -> 2160
            width >= 1700 || height >= 900 -> 1080
            width >= 1100 || height >= 600 -> 720
            width >= 700 || height >= 400 -> 480
            height > 0 -> height
            else -> 0
        }
    }

    private fun qualityTag(height: Int): String {
        return when {
            height >= 1800 -> "4K"
            height >= 900 -> "1080p"
            height >= 600 -> "720p"
            height >= 400 -> "480p"
            height > 0 -> "${height}p"
            else -> "Auto"
        }
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val linkEl = this.selectFirst("a.image-link") ?: this.selectFirst("a[href*=/video/]") ?: return null
        val href = linkEl.attr("href").trim()
        if (href.isEmpty()) return null
        val absUrl = fixUrlAbs(href, base)

        val titleEl = this.selectFirst("h3.item-title")
        val imgEl = this.selectFirst("img.item-image") ?: this.selectFirst("img")
        val rawTitle = if (titleEl != null) titleEl.text().trim() else ""
        val altTitle = if (imgEl != null) imgEl.attr("alt").trim() else ""
        val title = rawTitle.ifBlank { altTitle }.ifBlank { return null }

        val posterRaw = if (imgEl != null) {
            imgEl.attr("data-src").ifBlank { imgEl.attr("src") }.trim()
        } else ""
        val poster = if (posterRaw.isNotEmpty() && !posterRaw.contains("gun.gif")) {
            fixUrlAbs(posterRaw, base)
        } else null

        val yearEl = this.selectFirst("span.year")
        val yearText = if (yearEl != null) yearEl.text().trim() else ""
        val year = yearRegex.find(yearText)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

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

        val items = doc.select("div.image-item").mapNotNull { it.toSearchResult(base) }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a[href*=/page/${page + 1}/]") != null || items.size >= 20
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
        return doc.select("div.image-item").mapNotNull { it.toSearchResult(base) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val pageUrl = fixUrlAbs(url, base)
        val html = fetchHtmlWithRetry(pageUrl, "$base/", useCache = true)
        val doc = Jsoup.parse(html, base)

        val ogTitleEl = doc.selectFirst("meta[property=og:title]")
        val ogTitle = if (ogTitleEl != null) ogTitleEl.attr("content").trim() else ""
        val h1El = doc.selectFirst("h1")
        val h1Text = if (h1El != null) h1El.text().trim() else ""
        val title = h1Text.ifBlank {
            ogTitle.substringBefore(" - TamilGun").trim()
        }.ifBlank {
            doc.title().substringBefore(" - TamilGun").trim()
        }.ifBlank { "TamilGun" }

        val ogImgEl = doc.selectFirst("meta[property=og:image]")
        var poster: String? = if (ogImgEl != null) {
            val c = ogImgEl.attr("content").trim()
            if (c.isNotEmpty() && !c.contains("gun.gif")) fixUrlAbs(c, base) else null
        } else null
        if (poster == null) {
            val imgs = doc.select("img[src*=wp-content/uploads]")
            for (img in imgs) {
                val s = img.attr("src").trim()
                if (s.contains("gun.gif") || s.contains("logo", ignoreCase = true)) continue
                poster = fixUrlAbs(s.replace(Regex("""-\d+x\d+(?=\.\w+$)"""), ""), base)
                break
            }
        }

        val descEl = doc.selectFirst("meta[property=og:description]")
            ?: doc.selectFirst("meta[name=description]")
        val rawDesc = if (descEl != null) descEl.attr("content").trim() else ""
        val plot = rawDesc
            .replace(Regex("""^[^.]{0,180}(?:Watch Online|Tamil Gun|Tamil MV|watch on Tamil Gun)[^,]*,\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { rawDesc.ifBlank { null } }

        val year = yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: yearRegex.find(rawDesc)?.groupValues?.getOrNull(1)?.toIntOrNull()

        return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
        }
    }

    private suspend fun verifyAndMeasureStream(
        streamUrl: String,
        referer: String,
        origin: String,
        serverLabel: String
    ): ResolvedStream? {
        if (isBlockedHost(streamUrl)) return null
        val isHls = streamUrl.substringBefore("?").endsWith(".m3u8", ignoreCase = true)
        val headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to referer,
            "Origin" to origin,
            "Accept" to "*/*"
        )
        return if (isHls) {
            try {
                val res = app.get(streamUrl, referer = referer, headers = headers, timeout = 6)
                if (res.code !in 200..299) return null
                val body = res.text
                if (!body.contains("#EXTM3U")) return null
                val maxHeight = resRegex.findAll(body)
                    .mapNotNull {
                        val w = it.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
                        val h = it.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
                        effectiveResolution(w, h).takeIf { r -> r > 0 }
                    }
                    .maxOrNull() ?: 0
                ResolvedStream(
                    url = streamUrl.trimEnd('\\'),
                    label = serverLabel,
                    height = maxHeight,
                    isHls = true,
                    referer = referer,
                    origin = origin
                )
            } catch (_: Throwable) {
                null
            }
        } else {
            ResolvedStream(
                url = streamUrl,
                label = serverLabel,
                height = 0,
                isHls = false,
                referer = referer,
                origin = origin
            )
        }
    }

    private suspend fun resolveIframe(iframeUrl: String, pageUrl: String): List<ResolvedStream> {
        if (isBlockedHost(iframeUrl)) return emptyList()
        val lower = iframeUrl.lowercase()
        // Only handle direct/embed players we can cleanly extract without anti-bot bypass
        if (!lower.contains("spirituallifewell") && !lower.contains("arivumani") && !lower.contains("vembz")) {
            return emptyList()
        }
        val html = try {
            fetchHtmlWithRetry(iframeUrl, pageUrl, timeoutSec = 10L)
        } catch (_: Throwable) {
            return emptyList()
        }

        val origin = originOf(iframeUrl, "https://player4.spirituallifewell.com")
        val ref = "$origin/"
        val candidates = linkedMapOf<String, String>()

        for (m in escapedSourceRegex.findAll(html)) {
            val lbl = m.groupValues[1].trim().ifBlank { "Server" }
            val u = m.groupValues[2].replace("\\/", "/").trim()
            if (u.startsWith("http")) candidates.putIfAbsent(u, lbl)
        }
        for (m in plainSourceRegex.findAll(html)) {
            val lbl = m.groupValues[1].trim().ifBlank { "Server" }
            val u = m.groupValues[2].replace("\\/", "/").trim()
            if (u.startsWith("http")) candidates.putIfAbsent(u, lbl)
        }
        for (m in directMediaRegex.findAll(html)) {
            val u = m.value.replace("\\/", "/").trim()
            if (u.startsWith("http") && !u.contains(".jpg") && !u.contains(".png")) {
                candidates.putIfAbsent(u, "Server")
            }
        }

        return candidates.entries.take(6).amap { (u, lbl) ->
            verifyAndMeasureStream(u, ref, origin, lbl)
        }.filterNotNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = getLatestMainUrl()
        val pageUrl = fixUrlAbs(data, base)

        val cached = streamCache[pageUrl]
        val resolvedList = if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) {
            cached.second
        } else {
            val html = try {
                fetchHtmlWithRetry(pageUrl, "$base/", useCache = true)
            } catch (_: Throwable) {
                return false
            }

            val iframes = iframeRegex.findAll(html)
                .map { fixUrlAbs(it.groupValues[1], base) }
                .filter { !isBlockedHost(it) }
                .distinct()
                .toList()

            val fromIframes = iframes.amap { ifr ->
                resolveIframe(ifr, pageUrl)
            }.flatten()

            val directUrls = directMediaRegex.findAll(html)
                .map { it.value.trim() }
                .filter { !isBlockedHost(it) }
                .distinct()
                .take(4)
                .toList()
            val fromDirect = directUrls.amap { u ->
                verifyAndMeasureStream(u, "$base/", base, "Direct")
            }.filterNotNull()

            val combined = (fromIframes + fromDirect)
                .distinctBy { it.url }
                .sortedByDescending { it.height }

            if (combined.isNotEmpty()) {
                if (streamCache.size > 40) streamCache.clear()
                streamCache[pageUrl] = System.currentTimeMillis() to combined
            }
            combined
        }

        if (resolvedList.isEmpty()) return false

        resolvedList.forEachIndexed { idx, s ->
            val qTag = qualityTag(s.height)
            val srvName = if (resolvedList.size > 1) {
                "TamilGun [${s.label} #${idx + 1} - $qTag]"
            } else {
                "TamilGun [$qTag]"
            }
            val linkHeaders = mapOf(
                "User-Agent" to BROWSER_UA,
                "Referer" to s.referer,
                "Origin" to s.origin
            )
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = srvName,
                    url = s.url,
                    type = if (s.isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = heightToQuality(s.height)
                    this.headers = linkHeaders
                    this.referer = s.referer
                }
            )
        }

        return true
    }
}
