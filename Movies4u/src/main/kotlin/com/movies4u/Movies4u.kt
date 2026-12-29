package com.movies4u

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.amap
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Collections

class Movies4u : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "Movies4u"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://movies4u.fan"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"

        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private val docCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Document>>()

        private fun streamPriority(link: ExtractorLink): Int {
            val n = link.name.lowercase()
            return when {
                n.contains("fslv2") -> 0
                n.contains("[fsl]") -> 1
                n.contains("[direct]") || n.contains("fastdl") -> 2
                n.contains("fast cloud") -> 3
                n.contains("pixeldrain") -> 5
                else -> 6
            }
        }

        @Volatile
        private var resolvedBaseUrl: String? = null

        @Volatile
        var disabledHosts: Set<String> = setOf(
            "filebee.", "vegadrive.", "vcloud.my", "drivehub.",
            "winexch", "tinyurl", "t.me/", "/tg/", "telegram"
        )

        fun isHostDisabled(url: String): Boolean {
            val lower = url.lowercase()
            return disabledHosts.any { it.isNotBlank() && lower.contains(it) }
        }

        private fun applyDisabledHosts(obj: JSONObject) {
            val arr = obj.optJSONArray("disabledHosts") ?: return
            val parsed = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optString(i).trim().lowercase()
                if (item.isNotEmpty()) parsed.add(item)
            }
            if (parsed.isNotEmpty()) disabledHosts = parsed
        }

        suspend fun getLatestMainUrl(): String {
            resolvedBaseUrl?.let { return it }
            return try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 8).text
                val obj = JSONObject(text)
                applyDisabledHosts(obj)
                val remote = obj.optString("movies4u").trim().trimEnd('/')
                val chosen = if (remote.startsWith("http")) remote else FALLBACK_MAIN_URL
                resolvedBaseUrl = chosen
                chosen
            } catch (_: Throwable) {
                FALLBACK_MAIN_URL
            }
        }
    }

    override val mainPage = mainPageOf(
        "" to "Latest",
        "/category/tamil" to "Tamil",
        "/category/dual-audio" to "Dual Audio",
        "/category/web-series" to "Web Series",
        "/category/south-indian" to "South Indian",
        "/category/hindi" to "Hindi",
        "/category/bollywood" to "Bollywood",
        "/category/hollywood" to "Hollywood",
        "/category/english" to "English",
        "/category/telugu" to "Telugu",
        "/category/malayalam" to "Malayalam",
        "/category/kannada-movie" to "Kannada",
        "/category/korean" to "Korean",
        "/category/tv-show" to "TV Shows"
    )

    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val ratingRegex = Regex("""IMDb\s*Rating\s*[:\-–]*\s*([0-9]+(?:\.[0-9]+)?)\s*/\s*10""", RegexOption.IGNORE_CASE)
    private val seasonRegex = Regex("""(?:Season|S)\s*0*(\d{1,2})\b""", RegexOption.IGNORE_CASE)
    private val rangeEpisodeRegex = Regex("""(?:Episodes?|Ep\.?|E)\s*[:\-–—]*\s*0*(\d{1,3})\s*[-–—]\s*0*(\d{1,3})""", RegexOption.IGNORE_CASE)
    private val episodeRegex = Regex("""(?:Episodes?|Ep\.?|E)\s*[:\-–—]*\s*0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^\s*Download\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Full\s+Movie\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+480p\s*\|\s*720p.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+720p\s*\|\s*1080p.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun absoluteUrl(raw: String, base: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$base$trimmed"
            else -> "$base/$trimmed"
        }
    }

    private fun isSupportedMirror(href: String): Boolean {
        val l = href.lowercase()
        return l.contains("hubcloud.") ||
            l.contains("hubdrive.") ||
            l.contains("gdflix.") ||
            l.contains("gdlink.") ||
            l.contains("fastdl.") ||
            l.contains("pixeldrain.") ||
            l.contains("gofile.io")
    }

    private fun isPackOrArchiveLabel(label: String): Boolean {
        val l = label.lowercase()
        return l.contains("batch") || l.contains("zip") || l.contains("complete pack")
    }

    private fun parseCard(article: Element, base: String): SearchResponse? {
        val titleAnchor = article.selectFirst("h2.entry-title a[href]")
            ?: article.selectFirst("a[href]")
            ?: return null
        val href = absoluteUrl(titleAnchor.attr("href"), base)
        if (href.isBlank() || !href.startsWith("http")) return null
        val rawTitle = titleAnchor.text().trim()
            .ifBlank { article.selectFirst("a[aria-label]")?.attr("aria-label")?.trim().orEmpty() }
        if (rawTitle.isBlank()) return null

        val img = article.selectFirst("img")
        var poster: String? = null
        if (img != null) {
            val rawSrc = img.attr("data-src")
                .ifBlank { img.attr("data-lazy-src") }
                .ifBlank { img.attr("src") }
            val resolved = absoluteUrl(rawSrc, base)
            if (resolved.isNotBlank()) poster = resolved
        }

        return newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
            this.posterUrl = poster
        }
    }

    private suspend fun fetchDocWithRetry(url: String, referer: String? = null): Document {
        val cacheable = url.contains("mdrive.", ignoreCase = true)
        if (cacheable) {
            val cached = docCache[url]
            if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) {
                return cached.second
            }
        }
        var lastError: Throwable? = null
        for (attempt in 1..2) {
            try {
                val doc = if (referer != null) {
                    app.get(url, referer = referer, timeout = 30).document
                } else {
                    app.get(url, timeout = 30).document
                }
                if (cacheable) {
                    if (docCache.size > 40) docCache.clear()
                    docCache[url] = System.currentTimeMillis() to doc
                }
                return doc
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw lastError ?: RuntimeException("Failed to load $url")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val path = request.data.trimEnd('/')
        val url = when {
            path.isEmpty() && page <= 1 -> "$base/"
            path.isEmpty() -> "$base/page/$page/"
            page <= 1 -> "$base$path/"
            else -> "$base$path/page/$page/"
        }
        val doc = fetchDocWithRetry(url)
        val items = doc.select("article.entry-card, article")
            .mapNotNull { parseCard(it, base) }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a.next, a.page-numbers.next") != null || items.size >= 12
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val base = getLatestMainUrl()
        mainUrl = base
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc1 = fetchDocWithRetry("$base/?s=$encoded")
        val results = doc1.select("article.entry-card, article")
            .mapNotNull { parseCard(it, base) }
            .toMutableList()
        if (doc1.selectFirst("a.next, a.page-numbers.next") != null) {
            try {
                val doc2 = fetchDocWithRetry("$base/page/2/?s=$encoded")
                results.addAll(doc2.select("article.entry-card, article").mapNotNull { parseCard(it, base) })
            } catch (_: Throwable) {
            }
        }
        return results.distinctBy { it.url }
    }

    private fun extractEntryLinks(doc: Document, base: String): List<Pair<String, String>> {
        val content = doc.selectFirst("div.entry-content") ?: return emptyList()
        val results = mutableListOf<Pair<String, String>>()
        var currentHeading = ""
        val nodes = content.select("h2, h3, h4, h5, a[href]")
        for (el in nodes) {
            val tag = el.tagName().lowercase()
            if (tag == "h2" || tag == "h3" || tag == "h4" || tag == "h5") {
                val txt = el.text().trim()
                if (txt.isNotEmpty() &&
                    !txt.contains("Download Now", true) &&
                    !txt.contains("V-Cloud", true) &&
                    !txt.contains("Batch/Zip", true) &&
                    !txt.contains("Download Episodes", true)
                ) {
                    currentHeading = txt
                }
                continue
            }
            val href = absoluteUrl(el.attr("href"), base)
            val btnText = el.text().trim()
            val lower = href.lowercase()
            if (!href.startsWith("http")) continue
            if (lower.contains("movies4u.") || lower.contains("1movies4u.") ||
                lower.endsWith(".apk") || lower.contains("ibb.co") ||
                lower.contains("pixhost.to") || lower.contains("catimages.org") ||
                lower.contains("t.me/") || lower.contains("telegram")
            ) continue
            if (lower.contains("mdrive.") || isSupportedMirror(href)) {
                val label = "$currentHeading | $btnText".trim(' ', '|')
                results.add(href to label)
            }
        }
        return results.distinctBy { it.first }
    }

    private suspend fun buildSeriesEpisodes(
        links: List<Pair<String, String>>,
        pageTitle: String,
        base: String
    ): List<Episode> {
        val singles = LinkedHashMap<Pair<Int, Int>, MutableList<Pair<String, String>>>()
        val ranges = LinkedHashMap<Triple<Int, Int, Int>, MutableList<Pair<String, String>>>()

        val nonZipLinks = links.filterNot { isPackOrArchiveLabel(it.second) }.take(12)

        // Fetch mdrive.mom pages in parallel so multi-quality series load in ~1s instead of timing out.
        val fetched = nonZipLinks.amap { (linkUrl, label) ->
            val lowerUrl = linkUrl.lowercase()
            val seasonFromLabel = seasonRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: seasonRegex.find(pageTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 1
            if (lowerUrl.contains("mdrive.")) {
                try {
                    val mDoc = fetchDocWithRetry(linkUrl, "$base/")
                    Triple(linkUrl, label, mDoc to seasonFromLabel)
                } catch (_: Throwable) {
                    null
                }
            } else {
                Triple(linkUrl, label, null to seasonFromLabel)
            }
        }.filterNotNull()

        for ((linkUrl, label, docAndSeason) in fetched) {
            val (mDoc, seasonFromLabel) = docAndSeason
            if (mDoc != null) {
                val mTitle = mDoc.selectFirst("h1, h2")?.text()?.trim().orEmpty()
                val mSeason = seasonRegex.find(mTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: seasonFromLabel
                val qualityHint = when {
                    mTitle.contains("2160p", true) || mTitle.contains("4K", true) -> "2160p"
                    mTitle.contains("1080p", true) -> "1080p"
                    mTitle.contains("720p", true) -> "720p"
                    mTitle.contains("480p", true) -> "480p"
                    else -> ""
                }
                val fullHint = "$mTitle $label $qualityHint".trim()

                var currentEp = 0
                var currentRange: Pair<Int, Int>? = null
                for (el in mDoc.select("h1, h2, h3, h4, h5, a[href]")) {
                    val tag = el.tagName().lowercase()
                    if (tag.startsWith("h")) {
                        val hText = el.text().trim()
                        val rMatch = rangeEpisodeRegex.find(hText)
                        if (rMatch != null) {
                            val startEp = rMatch.groupValues[1].toIntOrNull() ?: 0
                            val endEp = rMatch.groupValues[2].toIntOrNull() ?: 0
                            if (startEp > 0 && endEp > startEp && endEp < 500) {
                                currentEp = 0
                                currentRange = startEp to endEp
                                continue
                            }
                        }
                        val epMatch = episodeRegex.find(hText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        if (epMatch != null && epMatch > 0 && epMatch < 500) {
                            currentEp = epMatch
                            currentRange = null
                        }
                        continue
                    }
                    val href = absoluteUrl(el.attr("href"), base)
                    if (!isSupportedMirror(href)) continue
                    if (currentEp > 0) {
                        singles.getOrPut(mSeason to currentEp) { mutableListOf() }.add(href to fullHint)
                    } else if (currentRange != null) {
                        val r = currentRange
                        ranges.getOrPut(Triple(mSeason, r.first, r.second)) { mutableListOf() }
                            .add(href to fullHint)
                    }
                }
            } else if (isSupportedMirror(linkUrl)) {
                val rMatch = rangeEpisodeRegex.find(label)
                if (rMatch != null) {
                    val startEp = rMatch.groupValues[1].toIntOrNull() ?: 0
                    val endEp = rMatch.groupValues[2].toIntOrNull() ?: 0
                    if (startEp > 0 && endEp > startEp) {
                        ranges.getOrPut(Triple(seasonFromLabel, startEp, endEp)) { mutableListOf() }
                            .add(linkUrl to label)
                        continue
                    }
                }
                val epNum = episodeRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                singles.getOrPut(seasonFromLabel to epNum) { mutableListOf() }.add(linkUrl to label)
            }
        }

        // Prefer real single episodes whenever available; only expose clearly labeled range entries
        // for episode numbers not already covered by singles.
        val out = mutableListOf<Episode>()
        val coveredSingleEps = singles.keys.toSet()

        for ((season, ep) in singles.keys.sortedWith(compareBy({ it.first }, { it.second }))) {
            val mirrors = singles[season to ep].orEmpty().distinctBy { it.first }
            val arr = JSONArray()
            for ((u, lbl) in mirrors) {
                arr.put(JSONObject().put("url", u).put("label", lbl))
            }
            out.add(
                newEpisode(arr.toString()) {
                    this.name = "Episode $ep"
                    this.season = season
                    this.episode = ep
                }
            )
        }

        if (singles.isEmpty()) {
            for ((s, startEp, endEp) in ranges.keys.sortedWith(compareBy({ it.first }, { it.second }))) {
                if (coveredSingleEps.contains(s to startEp)) continue
                val mirrors = ranges[Triple(s, startEp, endEp)].orEmpty().distinctBy { it.first }
                val arr = JSONArray()
                for ((u, lbl) in mirrors) {
                    arr.put(JSONObject().put("url", u).put("label", lbl))
                }
                out.add(
                    newEpisode(arr.toString()) {
                        this.name = "Episodes $startEp-$endEp (Pack)"
                        this.season = s
                        this.episode = startEp
                    }
                )
            }
        }

        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val doc = fetchDocWithRetry(url)
        val rawTitle = doc.selectFirst("h1.page-title, h1.entry-title, h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle.ifBlank { "Movies4u" })
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("div.entry-content img")?.attr("src")?.trim()?.ifBlank { null }

        val contentText = doc.selectFirst("div.entry-content")?.text().orEmpty()
        val year = yearRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: yearRegex.find(contentText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val score = ratingRegex.find(contentText)?.groupValues?.getOrNull(1)?.let { Score.from10(it) }

        var plot: String? = null
        val contentEl = doc.selectFirst("div.entry-content")
        if (contentEl != null) {
            var foundHeader = false
            for (el in contentEl.select("h3, h4, p")) {
                val tag = el.tagName().lowercase()
                val t = el.text().trim()
                if ((tag == "h3" || tag == "h4") && (t.contains("Storyline", true) || t.contains("Plot", true))) {
                    foundHeader = true
                    continue
                }
                if (foundHeader && tag == "p" && t.length > 20) {
                    plot = t
                    break
                }
            }
            if (plot == null) {
                plot = contentEl.selectFirst("p")?.text()?.trim()?.takeIf { it.length > 20 }
            }
        }

        val allLinks = extractEntryLinks(doc, base)
        val hasSeriesMarker = rawTitle.contains("Season", true) ||
            rawTitle.contains("WEB Series", true) ||
            rawTitle.contains("TV Show", true) ||
            url.contains("web-series", true) ||
            url.contains("season-", true) ||
            allLinks.any {
                it.second.contains("Single Episodes", true) ||
                    it.second.contains("Download Episodes", true) ||
                    it.second.contains("Batch/Zip", true)
            }

        if (hasSeriesMarker) {
            val episodes = buildSeriesEpisodes(allLinks, rawTitle, base)
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plot
                    this.score = score
                }
            }
        }

        val payload = JSONArray()
        for ((href, label) in allLinks) {
            if (!isPackOrArchiveLabel(label)) {
                payload.put(JSONObject().put("url", href).put("label", label))
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, payload.toString()) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.score = score
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = getLatestMainUrl()
        val trimmed = data.trim()
        val entries = mutableListOf<Pair<String, String>>()
        if (trimmed.startsWith("[")) {
            try {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val u = obj.optString("url").trim()
                    val lbl = obj.optString("label").trim()
                    if (u.startsWith("http")) entries.add(u to lbl)
                }
            } catch (_: Throwable) {
            }
        } else if (trimmed.startsWith("http")) {
            entries.add(trimmed to "")
        }

        if (entries.isEmpty()) return false

        val emitted = Collections.synchronizedSet(mutableSetOf<String>())
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val collector: (ExtractorLink) -> Unit = { collected.add(it) }

        entries.distinctBy { it.first }.amap { (entryUrl, entryLabel) ->
            val lower = entryUrl.lowercase()
            if (lower.contains("mdrive.")) {
                try {
                    val mDoc = fetchDocWithRetry(entryUrl, "$base/")
                    val mTitle = mDoc.selectFirst("h1, h2")?.text()?.trim().orEmpty()
                    var currentQuality = ""
                    val mirrors = mutableListOf<Pair<String, String>>()
                    for (el in mDoc.select("h1, h2, h3, h4, h5, a[href]")) {
                        val tag = el.tagName().lowercase()
                        if (tag.startsWith("h")) {
                            val txt = el.text().trim()
                            if (txt.contains("480p", true) || txt.contains("720p", true) ||
                                txt.contains("1080p", true) || txt.contains("2160p", true) ||
                                txt.contains("4K", true)
                            ) {
                                currentQuality = txt
                            }
                            continue
                        }
                        val href = absoluteUrl(el.attr("href"), base)
                        if (!isSupportedMirror(href)) continue
                        val combinedLabel = listOf(entryLabel, mTitle, currentQuality)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                        mirrors.add(href to combinedLabel)
                    }
                    mirrors.distinctBy { it.first }.amap { (mUrl, mLbl) ->
                        try {
                            resolveMovies4uMirror(mUrl, mLbl, entryUrl, subtitleCallback, collector, emitted)
                        } catch (_: Throwable) {
                        }
                    }
                } catch (_: Throwable) {
                }
            } else {
                try {
                    resolveMovies4uMirror(entryUrl, entryLabel, "$base/", subtitleCallback, collector, emitted)
                } catch (_: Throwable) {
                }
            }
        }

        collected.sortedWith(compareBy({ streamPriority(it) }, { -it.quality }))
            .forEach { callback.invoke(it) }
        return collected.isNotEmpty()
    }
}
