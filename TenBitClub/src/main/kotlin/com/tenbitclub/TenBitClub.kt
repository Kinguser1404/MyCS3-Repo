package com.tenbitclub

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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class TenBitClub : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "10bit Club"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://10bitclub.site"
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
            "filebee.",
            "vegadrive.",
            "vcloud.my",
            "drivehub.",
            "winexch",
            "tinyurl",
            "t.me/",
            "/tg/",
            "telegram",
            "shrinkme.",
            "gplinks.",
            "hypershort.",
            "href.li",
            "katb.in",
            "tmbcloud."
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
                val remote = json.optString("tenbitclub").trim().trimEnd('/')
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
        "movies" to "Movies",
        "tvshows" to "TV Shows",
        "tag/Tamil" to "Tamil",
        "tag/Malayalam" to "Malayalam",
        "tag/Telugu" to "Telugu",
        "tag/Hindi" to "Hindi",
        "tag/Kannada" to "Kannada",
        "tag/English" to "Hollywood",
        "tag/Korean" to "Korean",
        "tag/Japanese" to "Japanese"
    )

    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val seasonRegex = Regex("""\b(?:season|s)\s*0*(\d{1,2})\b""", RegexOption.IGNORE_CASE)
    private val seRegex = Regex("""\bS0*(\d{1,2})\s*E0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)
    private val epOnlyRegex = Regex("""\b(?:ep|episode)\s*0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)
    private val packJsonRegex = Regex("""const\s+packData\s*=\s*JSON\.parse\(`(\{.*?\})`\s*\);""", RegexOption.DOT_MATCHES_ALL)

    private fun extractBaseUrl(url: String): String {
        return try {
            val uri = URI(url)
            val scheme = uri.scheme ?: "https"
            val host = uri.host ?: return url
            "$scheme://$host"
        } catch (_: Throwable) {
            url
        }
    }

    private fun fixUrlAbs(raw: String, base: String): String {
        val u = raw.trim()
        return when {
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$base$u"
            else -> "$base/$u"
        }
    }

    private fun cleanText(raw: String): String {
        return Jsoup.parse(raw).text().replace(Regex("""\s+"""), " ").trim()
    }

    private fun isArchiveFilename(text: String): Boolean {
        val lower = text.lowercase().trim()
        return lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z")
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
            lower.contains("gofile.io") ||
            lower.contains("vcloud.")
    }

    private fun isPackUrl(url: String): Boolean {
        val lower = url.lowercase()
        return (lower.contains("hubcloud.") && (lower.contains("/drive/packs/") || lower.contains("/video/packs/"))) ||
            (lower.contains("gdflix.") && lower.contains("/pack/"))
    }

    private fun Element.toArchiveSearchResult(base: String): SearchResponse? {
        val linkEl = this.selectFirst("div.data h3 a[href], div.poster a[href], a[href]") ?: return null
        val href = linkEl.attr("href").trim()
        if (href.isEmpty() || href == "#") return null
        val absUrl = fixUrlAbs(href, base)
        if (!absUrl.contains("/movies/") && !absUrl.contains("/tvshows/")) return null

        val titleText = this.selectFirst("div.data h3 a")?.text()?.trim().orEmpty()
        val imgEl = this.selectFirst("div.poster img, img")
        val altText = imgEl?.attr("alt")?.trim().orEmpty()
        val fullTitle = titleText.ifBlank { altText }.ifBlank { return null }

        val posterRaw = imgEl?.attr("data-src")?.ifBlank { null }
            ?: imgEl?.attr("src")?.ifBlank { null }
            ?: ""
        val poster = if (posterRaw.isNotEmpty() && !posterRaw.startsWith("data:")) {
            fixUrlAbs(posterRaw, base)
        } else null

        val dateText = this.selectFirst("div.data span")?.text()?.trim().orEmpty()
        val year = yearRegex.find(dateText)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: yearRegex.find(fullTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val ratingVal = this.selectFirst("div.rating")?.text()?.trim()?.toDoubleOrNull()
        val isSeries = this.hasClass("tvshows") || absUrl.contains("/tvshows/")

        return if (isSeries) {
            newTvSeriesSearchResponse(fullTitle, absUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                if (ratingVal != null && ratingVal > 0.0) this.score = Score.from10(ratingVal)
            }
        } else {
            newMovieSearchResponse(fullTitle, absUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                if (ratingVal != null && ratingVal > 0.0) this.score = Score.from10(ratingVal)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val path = request.data.trim('/')
        val pageUrl = if (page <= 1) "$base/$path/" else "$base/$path/page/$page/"

        val html = fetchWithRetry(pageUrl, "$base/")
        val doc = Jsoup.parse(html, base)

        val nodes = doc.select("#archive-content article.item, div.items.normal article.item")
            .ifEmpty { doc.select("article.item") }

        val items = nodes
            .mapNotNull { it.toArchiveSearchResult(base) }
            .distinctBy { it.url }

        val hasNext = doc.selectFirst("div.pagination a.arrow_pag, div.pagination a[href*=/page/${page + 1}/]") != null ||
            items.size >= 25
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val base = getLatestMainUrl()
        mainUrl = base
        val encoded = URLEncoder.encode(q, "UTF-8")
        val searchUrl = "$base/?s=$encoded"

        val html = try {
            fetchWithRetry(searchUrl, "$base/", timeoutSec = 20L)
        } catch (_: Throwable) {
            return emptyList()
        }
        val doc = Jsoup.parse(html, base)

        val results = doc.select("div.result-item article").mapNotNull { art ->
            val a = art.selectFirst("div.details div.title a[href], div.thumbnail a[href]") ?: return@mapNotNull null
            val absUrl = fixUrlAbs(a.attr("href"), base)
            if (!absUrl.contains("/movies/") && !absUrl.contains("/tvshows/")) return@mapNotNull null
            val title = art.selectFirst("div.details div.title a")?.text()?.trim()
                ?.ifBlank { art.selectFirst("img")?.attr("alt")?.trim() }
                ?.ifBlank { null } ?: return@mapNotNull null
            val img = art.selectFirst("img")
            val posterRaw = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src").orEmpty()
            val poster = if (posterRaw.startsWith("http") || posterRaw.startsWith("//")) {
                fixUrlAbs(posterRaw, base)
            } else null
            val year = art.selectFirst("span.year")?.text()?.trim()?.let { yearRegex.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                ?: yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val rating = art.selectFirst("span.rating")?.text()
                ?.replace("IMDb", "", ignoreCase = true)?.trim()?.toDoubleOrNull()
            val isSeries = art.selectFirst("span.tvshows") != null || absUrl.contains("/tvshows/")

            if (isSeries) {
                newTvSeriesSearchResponse(title, absUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                    if (rating != null && rating > 0.0) this.score = Score.from10(rating)
                }
            } else {
                newMovieSearchResponse(title, absUrl, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                    if (rating != null && rating > 0.0) this.score = Score.from10(rating)
                }
            }
        }
        return results.distinctBy { it.url }
    }

    private data class EpisodeMirror(
        val season: Int,
        val episode: Int,
        val url: String,
        val meta: String
    )

    private fun extractCineStreamMovieMirrors(doc: Document, rawTitle: String): List<Pair<String, String>> {
        val wrapper = doc.selectFirst("#cinestream-downloads") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (acc in wrapper.select(".cs-accordion-item")) {
            val qLabel = acc.selectFirst(".cs-q-badge")?.text()?.trim().orEmpty()
            for (card in acc.select(".cs-file-card")) {
                val fileName = card.selectFirst(".cs-file-name")?.text()?.trim().orEmpty()
                if (isArchiveFilename(fileName)) continue
                val badges = card.select(".cs-dl-badges-group .cs-badge").joinToString(" ") { it.text().trim() }
                val meta = "$rawTitle $qLabel $fileName $badges".trim()
                for (a in card.select(".cs-mirrors-grid a[href]")) {
                    val href = a.attr("href").trim()
                    if (href.startsWith("http") && isSupportedMirror(href) && !isPackUrl(href)) {
                        out.add(href to meta)
                    }
                }
            }
        }
        return out.distinctBy { it.first }
    }

    private fun extractCineStreamSeriesEpisodes(
        doc: Document,
        rawTitle: String,
        defaultSeason: Int
    ): List<EpisodeMirror> {
        val epPane = doc.selectFirst("#cs-series-ep-pane") ?: return emptyList()
        val out = mutableListOf<EpisodeMirror>()
        for (seasonBox in epPane.select(".cs-season-box")) {
            val seasonHeading = seasonBox.selectFirst(".cs-season-title")?.text()?.trim().orEmpty()
            val seasonNum = seasonRegex.find(seasonHeading)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: defaultSeason
            for (group in seasonBox.select(".cs-quality-group-card")) {
                val groupBadges = group.select(".cs-quality-banner .cs-badge").joinToString(" ") { it.text().trim() }
                for (row in group.select(".cs-series-item-row")) {
                    val epTag = row.selectFirst(".cs-season-tag-orange.is-ep-tag, .cs-season-tag-orange")?.text()?.trim().orEmpty()
                    val fileName = row.selectFirst(".cs-series-filename-title")?.text()?.trim().orEmpty()
                    if (isArchiveFilename(fileName) || epTag.contains("ZIP", ignoreCase = true)) continue
                    val rowBadges = row.select(".cs-series-badges-bar .cs-badge").joinToString(" ") { it.text().trim() }

                    val seMatch = seRegex.find(epTag) ?: seRegex.find(fileName)
                    val sVal = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: seasonNum
                    val eVal = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: epOnlyRegex.find("$epTag $fileName")?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: continue
                    if (eVal !in 1..1000) continue

                    val meta = "$rawTitle $groupBadges $fileName $rowBadges".trim()
                    for (a in row.select(".cs-series-mirrors-dropdown a[href]")) {
                        val href = a.attr("href").trim()
                        if (href.startsWith("http") && isSupportedMirror(href) && !isPackUrl(href)) {
                            out.add(EpisodeMirror(sVal, eVal, href, meta))
                        }
                    }
                }
            }
        }
        return out
    }

    private fun extractLegacyMovieMirrors(doc: Document, rawTitle: String): List<Pair<String, String>> {
        val content = doc.selectFirst("div.wp-content") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        var currentHeading = ""

        for (el in content.select("h2, h3, h4, h5, a[href]")) {
            val tag = el.tagName().lowercase()
            if (tag != "a") {
                val txt = cleanText(el.html())
                if (txt.isNotEmpty() && !txt.equals("Download Links", true)) {
                    currentHeading = txt
                }
            } else {
                val href = el.attr("href").trim()
                val lbl = el.text().trim()
                if (!href.startsWith("http") || !isSupportedMirror(href) || isPackUrl(href)) continue
                if (lbl.contains("ZIP", true) || lbl.contains("TG-FILE", true) || isArchiveFilename(currentHeading)) continue
                val meta = "$rawTitle $currentHeading $lbl".trim()
                out.add(href to meta)
            }
        }
        return out.distinctBy { it.first }
    }

    private suspend fun expandPackUrl(
        packUrl: String,
        referer: String,
        defaultSeason: Int,
        packMeta: String
    ): List<EpisodeMirror> {
        val packBase = extractBaseUrl(packUrl)
        val html = try {
            fetchWithRetry(packUrl, referer, timeoutSec = 20L, useCache = true)
        } catch (_: Throwable) {
            return emptyList()
        }
        val out = mutableListOf<EpisodeMirror>()
        val lower = packUrl.lowercase()

        if (lower.contains("hubcloud.")) {
            val jsonRaw = packJsonRegex.find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
            val packObj = try {
                JSONObject(jsonRaw)
            } catch (_: Throwable) {
                try {
                    JSONObject(jsonRaw.replace("\\\"", "\"").replace("\\\\", "\\"))
                } catch (_: Throwable) {
                    null
                }
            } ?: return emptyList()
            val files = packObj.optJSONArray("files") ?: return emptyList()
            val pathPrefix = if (lower.contains("/video/packs/")) "/video/" else "/drive/"
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val shareId = f.optString("share_id").trim()
                val fileName = f.optString("file_name").trim()
                if (shareId.isEmpty() || isArchiveFilename(fileName)) continue
                val seMatch = seRegex.find(fileName)
                val sVal = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: defaultSeason
                val eVal = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: epOnlyRegex.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (i + 1)
                val epUrl = "$packBase$pathPrefix$shareId"
                out.add(EpisodeMirror(sVal, eVal, epUrl, "$packMeta $fileName".trim()))
            }
        } else if (lower.contains("gdflix.")) {
            val doc = Jsoup.parse(html, packBase)
            var idx = 0
            for (a in doc.select("a[href*=/file/]")) {
                val href = fixUrlAbs(a.attr("href"), packBase)
                val fileName = a.text().trim()
                if (isArchiveFilename(fileName)) continue
                idx++
                val seMatch = seRegex.find(fileName)
                val sVal = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: defaultSeason
                val eVal = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: epOnlyRegex.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: idx
                out.add(EpisodeMirror(sVal, eVal, href, "$packMeta $fileName".trim()))
            }
        }
        return out
    }

    private suspend fun extractLegacySeriesEpisodes(
        doc: Document,
        pageUrl: String,
        rawTitle: String,
        defaultSeason: Int
    ): List<EpisodeMirror> {
        val content = doc.selectFirst("div.wp-content") ?: return emptyList()
        val packEntries = mutableListOf<Pair<String, String>>()
        val directEpEntries = mutableListOf<EpisodeMirror>()
        var currentHeading = ""
        var currentSeason = defaultSeason

        for (el in content.select("h2, h3, h4, h5, a[href]")) {
            val tag = el.tagName().lowercase()
            if (tag != "a") {
                val txt = cleanText(el.html())
                if (txt.isNotEmpty() && !txt.equals("Download Links", true)) {
                    currentHeading = txt
                    seasonRegex.find(txt)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { s ->
                        if (s in 1..40) currentSeason = s
                    }
                }
            } else {
                val href = el.attr("href").trim()
                val lbl = el.text().trim()
                if (!href.startsWith("http") || isHostDisabled(href)) continue
                if (lbl.contains("ZIP", true) || lbl.contains("TG-FILE", true)) continue
                val meta = "$rawTitle $currentHeading $lbl".trim()
                if (isPackUrl(href)) {
                    packEntries.add(href to meta)
                } else if (isSupportedMirror(href)) {
                    val seMatch = seRegex.find("$currentHeading $lbl")
                    val eVal = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: epOnlyRegex.find("$currentHeading $lbl")?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (eVal != null && eVal in 1..1000) {
                        val sVal = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: currentSeason
                        directEpEntries.add(EpisodeMirror(sVal, eVal, href, meta))
                    }
                }
            }
        }

        val expandedPacks = packEntries.distinctBy { it.first }.take(6).amap { (packUrl, meta) ->
            expandPackUrl(packUrl, pageUrl, currentSeason, meta)
        }.flatten()

        return directEpEntries + expandedPacks
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val pageUrl = fixUrlAbs(url, base)
        val html = fetchWithRetry(pageUrl, "$base/", useCache = true)
        val doc = Jsoup.parse(html, base)

        val rawTitle = doc.selectFirst("div.sheader div.data h1, h1")?.text()?.trim()
            ?.ifBlank { doc.title().substringBefore("»").trim() }
            ?: "10bit Club"

        val year = doc.selectFirst("div.sheader span.date")?.text()?.trim()
            ?.let { yearRegex.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: yearRegex.find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val posterRaw = doc.selectFirst("div.sheader div.poster img")?.attr("src")?.trim()
            ?.ifBlank { doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim() }
            .orEmpty()
        val poster = if (posterRaw.startsWith("http") || posterRaw.startsWith("//")) {
            fixUrlAbs(posterRaw, base)
        } else null

        val plot = doc.selectFirst("div.wp-content > p")?.text()?.trim()
            ?.ifBlank { doc.selectFirst("meta[name=description]")?.attr("content")?.trim() }

        val ratingEl: Element? = doc.selectFirst("span.dt_rating_vgs, meta[itemprop=ratingValue]")
        val rating = if (ratingEl != null) {
            (if (ratingEl.tagName() == "meta") ratingEl.attr("content") else ratingEl.text()).trim().toDoubleOrNull()
        } else null

        val defaultSeason = seasonRegex.find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val isSeriesPage = pageUrl.contains("/tvshows/") || doc.selectFirst("#cinestream-series-downloads") != null

        if (isSeriesPage) {
            val csEpisodes = extractCineStreamSeriesEpisodes(doc, rawTitle, defaultSeason)
            val allEpMirrors = csEpisodes.ifEmpty {
                extractLegacySeriesEpisodes(doc, pageUrl, rawTitle, defaultSeason)
            }
            val episodes = allEpMirrors
                .groupBy { it.season to it.episode }
                .entries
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

            return newTvSeriesLoadResponse(rawTitle, pageUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                if (rating != null && rating > 0.0) this.score = Score.from10(rating)
            }
        }

        val movieMirrors = extractCineStreamMovieMirrors(doc, rawTitle)
            .ifEmpty { extractLegacyMovieMirrors(doc, rawTitle) }

        val moviePayload = JSONArray().apply {
            movieMirrors.forEach { (u, meta) ->
                put(JSONObject().put("url", u).put("meta", meta))
            }
        }.toString()

        return newMovieLoadResponse(rawTitle, pageUrl, TvType.Movie, moviePayload) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            if (rating != null && rating > 0.0) this.score = Score.from10(rating)
        }
    }

    private fun linkPriority(name: String): Int {
        return when {
            name.contains("[FSLv2]", true) -> 0
            name.contains("[FSL]", true) -> 1
            name.contains("[Direct]", true) -> 2
            name.contains("[GDFlix R2]", true) -> 3
            name.contains("[GDFlix Direct]", true) -> 4
            name.contains("[GDFlix Quick]", true) -> 5
            name.contains("[GDFlix Cloud]", true) -> 6
            name.contains("PixelDrain", true) -> 7
            name.contains("[Fast Cloud]", true) -> 8
            name.contains("[FastDL]", true) -> 9
            else -> 10
        }
    }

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
        val uniqueMirrors = items.distinctBy { it.first }.filter { !isHostDisabled(it.first) }
        if (uniqueMirrors.isEmpty()) return false

        val emitted = Collections.synchronizedSet(mutableSetOf<String>())
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())

        uniqueMirrors.amap { (mirrorUrl, meta) ->
            try {
                resolveTenBitClubMirror(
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
            .sortedWith(compareByDescending<ExtractorLink> { it.quality }.thenBy { linkPriority(it.name) })
            .forEach { callback.invoke(it) }

        return true
    }
}
