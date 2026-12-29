package com.moviesdrive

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
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class MoviesDrive : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "MoviesDrive"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://new8.moviesdrive.cyou"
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
        private val JSON_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private val DEFAULT_DISABLED_HOSTS = listOf(
            "filebee.",
            "vegadrive.",
            "vcloud.my",
            "drivehub.",
            "winexch",
            "tinyurl",
            "t.me/",
            "/tg/",
            "telegram"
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
                val remote = json.optString("moviesdrive").trim().trimEnd('/')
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
            if (DEFAULT_DISABLED_HOSTS.any { lower.contains(it) }) return true
            return remoteDisabledHosts.any { lower.contains(it) }
        }

        private suspend fun fetchWithRetry(
            url: String,
            referer: String,
            headers: Map<String, String> = HTML_HEADERS,
            timeoutSec: Long = 30L,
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
                    val res = app.get(url, referer = referer, headers = headers, timeout = timeoutSec)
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
        "" to "Latest",
        "category/south" to "South / Tamil",
        "category/2160p-4k" to "4K 2160p",
        "category/dual-audio" to "Dual Audio",
        "category/netflix" to "Netflix",
        "category/amzn-prime-video" to "Prime Video",
        "category/hotstar" to "Hotstar",
        "category/k-drama" to "K-Drama",
        "category/anime" to "Anime"
    )

    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val seasonRegex = Regex("""\b(?:season|s)\s*(\d{1,2})\b""", RegexOption.IGNORE_CASE)
    private val epSingleRegex = Regex("""\b(?:ep|episode)\s*0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)
    private val epRangeRegex = Regex("""\b(?:ep|episode)\s*0*\d{1,3}\s*[-–—to]+\s*0*\d{1,3}\b""", RegexOption.IGNORE_CASE)

    private fun fixUrlAbs(raw: String, base: String): String {
        val u = raw.trim()
        return when {
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$base$u"
            else -> "$base/$u"
        }
    }

    private fun cleanDisplayTitle(raw: String): String {
        return raw
            .replace(Regex("""&#8211;|&#8212;|&ndash;|&mdash;"""), "-")
            .replace("&#038;", "&")
            .replace("&amp;", "&")
            .replace(Regex("""\s*\|\s*Full\s*Movie.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\b(?:480p|720p|1080p|2160p|4K|WEB-DL|BluRay|HDRip|HDTC|DS4K).*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun isSeriesTitle(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("season ") ||
            lower.contains("complete series") ||
            lower.contains("single episode") ||
            Regex("""\bs\d{1,2}\s*ep?\s*\d{1,3}\b""").containsMatchIn(lower)
    }

    private fun isBatchOrZipLabel(label: String): Boolean {
        val lower = label.lowercase()
        return lower.contains("zip") ||
            lower.contains("batch") ||
            lower.contains("rar") ||
            epRangeRegex.containsMatchIn(lower)
    }

    private fun isSupportedMirror(url: String): Boolean {
        if (isHostDisabled(url)) return false
        val lower = url.lowercase()
        return lower.contains("hubcloud.") ||
            lower.contains("gdflix.") ||
            lower.contains("gdlink.") ||
            lower.contains("hubdrive.") ||
            lower.contains("pixeldrain.") ||
            lower.contains("fastdl.") ||
            lower.contains("gofile.io")
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val href = this.attr("href").trim()
        if (href.isEmpty() || !href.startsWith("http") && !href.startsWith("/")) return null
        val absUrl = fixUrlAbs(href, base)

        val titleEl = this.selectFirst("p.poster-title, .entry-title, h3, h2")
        val imgEl = this.selectFirst("img")
        val rawTitle = if (titleEl != null) titleEl.text().trim() else ""
        val altTitle = if (imgEl != null) imgEl.attr("alt").trim() else ""
        val fullTitle = rawTitle.ifBlank { altTitle }.ifBlank { return null }

        val posterRaw = if (imgEl != null) {
            imgEl.attr("data-src").ifBlank { imgEl.attr("src") }.trim()
        } else ""
        val poster = if (posterRaw.isNotEmpty() && !posterRaw.startsWith("data:")) {
            fixUrlAbs(posterRaw, base)
        } else null

        val year = yearRegex.find(fullTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val displayTitle = cleanDisplayTitle(fullTitle).ifBlank { fullTitle }
        val isSeries = isSeriesTitle(fullTitle)

        return if (isSeries) {
            newTvSeriesSearchResponse(displayTitle, absUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(displayTitle, absUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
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
        val html = fetchWithRetry(pageUrl, "$base/")
        val doc = Jsoup.parse(html, base)

        val items = doc.select("div.movies-grid a[href]:has(div.poster-card), a:has(div.poster-card)")
            .mapNotNull { it.toSearchResult(base) }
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

        // 1. Primary: fast Typesense JSON search (/search.php)
        try {
            val jsonText = fetchWithRetry("$base/search.php?q=$encoded&page=1", "$base/", JSON_HEADERS, timeoutSec = 15L)
            val hits = JSONObject(jsonText).optJSONArray("hits")
            if (hits != null && hits.length() > 0) {
                val results = mutableListOf<SearchResponse>()
                for (i in 0 until hits.length()) {
                    val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: continue
                    val permalink = doc.optString("permalink").trim()
                    val fullTitle = doc.optString("post_title").trim()
                    if (permalink.isEmpty() || fullTitle.isEmpty()) continue
                    val absUrl = fixUrlAbs(permalink, base)
                    val thumb = doc.optString("post_thumbnail").trim().ifBlank { null }
                    val year = yearRegex.find(fullTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val displayTitle = cleanDisplayTitle(fullTitle).ifBlank { fullTitle }
                    if (isSeriesTitle(fullTitle)) {
                        results.add(
                            newTvSeriesSearchResponse(displayTitle, absUrl, TvType.TvSeries) {
                                this.posterUrl = thumb
                                this.year = year
                            }
                        )
                    } else {
                        results.add(
                            newMovieSearchResponse(displayTitle, absUrl, TvType.Movie) {
                                this.posterUrl = thumb
                                this.year = year
                            }
                        )
                    }
                }
                if (results.isNotEmpty()) return results.distinctBy { it.url }
            }
        } catch (_: Throwable) {
        }

        // 2. Fallback: WordPress REST search
        return try {
            val wpText = fetchWithRetry(
                "$base/wp-json/wp/v2/posts?search=$encoded&per_page=20",
                "$base/",
                JSON_HEADERS,
                timeoutSec = 15L
            )
            val arr = JSONArray(wpText)
            val results = mutableListOf<SearchResponse>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val link = p.optString("link").trim()
                val titleRaw = Jsoup.parse(p.optJSONObject("title")?.optString("rendered").orEmpty()).text().trim()
                if (link.isEmpty() || titleRaw.isEmpty()) continue
                val year = yearRegex.find(titleRaw)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val displayTitle = cleanDisplayTitle(titleRaw).ifBlank { titleRaw }
                if (isSeriesTitle(titleRaw)) {
                    results.add(newTvSeriesSearchResponse(displayTitle, link, TvType.TvSeries) { this.year = year })
                } else {
                    results.add(newMovieSearchResponse(displayTitle, link, TvType.Movie) { this.year = year })
                }
            }
            results.distinctBy { it.url }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun extractArchiveEntries(doc: Document): List<Pair<String, String>> {
        val entries = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        for (a in doc.select("a[href*=mdrive.], a[href*=hubcloud.], a[href*=gdflix.], a[href*=hubdrive.]")) {
            val href = a.attr("href").trim()
            if (!href.startsWith("http")) continue
            val lbl = a.text().trim()
            if (isBatchOrZipLabel(lbl) && !lbl.contains("single", ignoreCase = true)) continue
            if (!seen.add(href)) continue

            // Include preceding heading text so quality/audio/codec metadata travels to player labels
            var heading = ""
            var node: Element? = a.parent()
            var steps = 0
            while (node != null && steps < 3) {
                val prev = node.previousElementSibling()
                if (prev != null && prev.tagName().lowercase() in setOf("h2", "h3", "h4", "h5", "h6")) {
                    heading = prev.text().trim()
                    break
                }
                node = node.parent()
                steps++
            }
            val meta = "$heading $lbl".trim()
            entries.add(href to meta)
        }
        return entries
    }

    private data class EpisodeMirror(
        val season: Int,
        val episode: Int,
        val url: String,
        val meta: String
    )

    private fun parseSeriesArchiveHtml(html: String, defaultSeason: Int, archiveMeta: String): List<EpisodeMirror> {
        val doc = Jsoup.parse(html)
        val out = mutableListOf<EpisodeMirror>()
        val content = doc.selectFirst("div.entry-content") ?: doc.body()
        var currentSeason = defaultSeason
        var currentEp = -1
        var currentEpMeta = archiveMeta

        for (el in content.select("h2, h3, h4, h5, p, a[href]")) {
            val tag = el.tagName().lowercase()
            if (tag != "a") {
                val txt = el.text().trim()
                if (txt.isEmpty()) continue
                val sMatch = seasonRegex.find(txt)
                if (sMatch != null) {
                    val sVal = sMatch.groupValues[1].toIntOrNull()
                    if (sVal != null && sVal in 1..30) currentSeason = sVal
                }
                // Skip episode range packs (e.g. EP01-EP08)
                if (epRangeRegex.containsMatchIn(txt)) {
                    currentEp = -1
                    continue
                }
                val eMatch = epSingleRegex.find(txt)
                if (eMatch != null) {
                    val eVal = eMatch.groupValues[1].toIntOrNull()
                    if (eVal != null && eVal in 1..500) {
                        currentEp = eVal
                        currentEpMeta = "$archiveMeta $txt".trim()
                    }
                }
            } else {
                val href = el.attr("href").trim()
                if (!href.startsWith("http") || !isSupportedMirror(href)) continue
                if (currentEp > 0) {
                    out.add(EpisodeMirror(currentSeason, currentEp, href, currentEpMeta))
                }
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val pageUrl = fixUrlAbs(url, base)
        val html = fetchWithRetry(pageUrl, "$base/", useCache = true)
        val doc = Jsoup.parse(html, base)

        val h1El = doc.selectFirst("h1.entry-title, h1")
        val rawTitle = if (h1El != null) h1El.text().trim() else doc.title().trim()
        val displayTitle = cleanDisplayTitle(rawTitle).ifBlank { rawTitle }
        val year = yearRegex.find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val ogImgEl = doc.selectFirst("meta[property=og:image]")
        var poster: String? = if (ogImgEl != null) {
            ogImgEl.attr("content").trim().ifBlank { null }
        } else null
        if (poster == null) {
            val contentImg = doc.selectFirst("img[src*=image.tmdb.org], div.entry-content img[src]")
            if (contentImg != null) {
                poster = contentImg.attr("src").trim().ifBlank { null }
            }
        }

        val descEl = doc.selectFirst("meta[property=og:description]") ?: doc.selectFirst("meta[name=description]")
        val plot = if (descEl != null) descEl.attr("content").trim().ifBlank { null } else null

        val archiveEntries = extractArchiveEntries(doc)
        val defaultSeason = seasonRegex.find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val looksLikeSeries = isSeriesTitle(rawTitle) ||
            archiveEntries.any { it.second.contains("single episode", ignoreCase = true) }

        if (looksLikeSeries && archiveEntries.isNotEmpty()) {
            val mdriveArchives = archiveEntries.filter { it.first.contains("mdrive.", ignoreCase = true) }
                .take(6)

            val allEpMirrors = mdriveArchives.amap { (archUrl, archMeta) ->
                try {
                    val archHtml = fetchWithRetry(archUrl, pageUrl, timeoutSec = 20L, useCache = true)
                    parseSeriesArchiveHtml(archHtml, defaultSeason, "$rawTitle $archMeta")
                } catch (_: Throwable) {
                    emptyList()
                }
            }.flatten()

            if (allEpMirrors.isNotEmpty()) {
                val grouped = allEpMirrors.groupBy { it.season to it.episode }
                val episodes = grouped.entries
                    .sortedWith(compareBy({ it.key.first }, { it.key.second }))
                    .map { (key, mirrors) ->
                        val (sNum, eNum) = key
                        val payload = JSONArray().apply {
                            mirrors.distinctBy { it.url }.forEach { m ->
                                put(JSONObject().put("url", m.url).put("meta", m.meta))
                            }
                        }.toString()
                        newEpisode(payload) {
                            this.name = "Episode $eNum"
                            this.season = sNum
                            this.episode = eNum
                        }
                    }

                return newTvSeriesLoadResponse(displayTitle, pageUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plot
                }
            }
        }

        // Movie payload: list of mdrive archives + direct mirrors with full title metadata
        val moviePayload = JSONArray().apply {
            archiveEntries.forEach { (u, meta) ->
                put(JSONObject().put("url", u).put("meta", "$rawTitle $meta"))
            }
        }.toString()

        return newMovieLoadResponse(displayTitle, pageUrl, TvType.Movie, moviePayload) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
        }
    }

    private fun linkPriority(name: String): Int {
        return when {
            name.contains("[FSLv2]", true) -> 0
            name.contains("[FSL]", true) -> 1
            name.contains("[Direct]", true) -> 2
            name.contains("[Fast Cloud]", true) -> 3
            name.contains("[GDFlix Direct]", true) -> 4
            name.contains("[FastDL]", true) -> 5
            name.contains("PixelDrain", true) -> 6
            else -> 9
        }
    }

    private fun linkQualityScore(link: ExtractorLink): Int = link.quality

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val items = try {
            val arr = JSONArray(data)
            val list = mutableListOf<Pair<String, String>>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val u = obj.optString("url").trim()
                val m = obj.optString("meta").trim()
                if (u.startsWith("http")) list.add(u to m)
            }
            list
        } catch (_: Throwable) {
            return false
        }
        if (items.isEmpty()) return false

        val base = getLatestMainUrl()
        val mirrorTargets = mutableListOf<Pair<String, String>>()

        // Expand any mdrive.lol/archive/... links in parallel first
        val mdriveItems = items.filter { it.first.contains("mdrive.", ignoreCase = true) }
        val directMirrors = items.filter { !it.first.contains("mdrive.", ignoreCase = true) }
        mirrorTargets.addAll(directMirrors)

        if (mdriveItems.isNotEmpty()) {
            val expanded = mdriveItems.amap { (archUrl, meta) ->
                try {
                    val archHtml = fetchWithRetry(archUrl, "$base/", timeoutSec = 20L, useCache = true)
                    val doc = Jsoup.parse(archHtml, archUrl)
                    doc.select("a[href]").mapNotNull { a ->
                        val href = a.attr("href").trim()
                        if (href.startsWith("http") && isSupportedMirror(href)) href to meta else null
                    }.distinctBy { it.first }
                } catch (_: Throwable) {
                    emptyList()
                }
            }.flatten()
            mirrorTargets.addAll(expanded)
        }

        val uniqueMirrors = mirrorTargets.distinctBy { it.first }.filter { !isHostDisabled(it.first) }
        if (uniqueMirrors.isEmpty()) return false

        val emitted = Collections.synchronizedSet(mutableSetOf<String>())
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())

        uniqueMirrors.amap { (mirrorUrl, meta) ->
            try {
                resolveMoviesDriveMirror(
                    url = mirrorUrl,
                    labelHint = meta,
                    referer = "$base/",
                    subtitleCallback = subtitleCallback,
                    callback = { link -> collected.add(link) },
                    emitted = emitted
                )
            } catch (_: Throwable) {
            }
        }

        if (collected.isEmpty()) return false

        collected
            .sortedWith(compareByDescending<ExtractorLink> { linkQualityScore(it) }.thenBy { linkPriority(it.name) })
            .forEach { callback.invoke(it) }

        return true
    }
}
