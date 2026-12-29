package com.movies4u

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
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
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Movies4u : MainAPI() {
    override var mainUrl = "https://movies4u.fan"
    override var name = "Movies4u"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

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
    private val episodeRegex = Regex("""(?:Episodes?|Ep\.?|E)\s*[:\-–]*\s*0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^\s*Download\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Full\s+Movie\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+480p\s*\|\s*720p.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+720p\s*\|\s*1080p.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun absoluteUrl(raw: String, base: String = mainUrl): String {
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
            l.contains("pixeldrain.") ||
            l.contains("gofile.io")
    }

    private fun isPackOrArchiveLabel(label: String): Boolean {
        val l = label.lowercase()
        return l.contains("batch") || l.contains("zip") || l.contains("complete pack")
    }

    private fun parseCard(article: Element): SearchResponse? {
        val titleAnchor = article.selectFirst("h2.entry-title a[href]")
            ?: article.selectFirst("a[href]")
            ?: return null
        val href = absoluteUrl(titleAnchor.attr("href"))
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
            val resolved = absoluteUrl(rawSrc)
            if (resolved.isNotBlank()) poster = resolved
        }

        return newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
            this.posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trimEnd('/')
        val url = when {
            path.isEmpty() && page <= 1 -> "$mainUrl/"
            path.isEmpty() -> "$mainUrl/page/$page/"
            page <= 1 -> "$mainUrl$path/"
            else -> "$mainUrl$path/page/$page/"
        }
        val doc = app.get(url, timeout = 15).document
        val items = doc.select("article.entry-card, article")
            .mapNotNull { parseCard(it) }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a.next, a.page-numbers.next") != null || items.size >= 12
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", timeout = 15).document
        return doc.select("article.entry-card, article")
            .mapNotNull { parseCard(it) }
            .distinctBy { it.url }
    }

    private fun extractEntryLinks(doc: Document): List<Pair<String, String>> {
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
            val href = absoluteUrl(el.attr("href"))
            val btnText = el.text().trim()
            val lower = href.lowercase()
            if (!href.startsWith("http")) continue
            if (lower.contains("movies4u.fan") || lower.contains("1movies4u.") ||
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
        pageTitle: String
    ): List<Episode> {
        val grouped = LinkedHashMap<Pair<Int, Int>, MutableList<Pair<String, String>>>()

        // Cap mdrive pages expanded during load() to avoid slow timeouts on huge multi-season shows.
        val nonZipLinks = links.filterNot { isPackOrArchiveLabel(it.second) }.take(12)

        for ((linkUrl, label) in nonZipLinks) {
            val lowerUrl = linkUrl.lowercase()
            val seasonFromLabel = seasonRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: seasonRegex.find(pageTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 1

            if (lowerUrl.contains("mdrive.")) {
                try {
                    val mDoc = app.get(linkUrl, referer = "$mainUrl/", timeout = 15).document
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
                    for (el in mDoc.select("h1, h2, h3, h4, h5, a[href]")) {
                        val tag = el.tagName().lowercase()
                        if (tag.startsWith("h")) {
                            val hText = el.text().trim()
                            val epMatch = episodeRegex.find(hText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            if (epMatch != null && epMatch > 0 && epMatch < 500) {
                                currentEp = epMatch
                            }
                            continue
                        }
                        if (currentEp <= 0) continue
                        val href = absoluteUrl(el.attr("href"))
                        if (!isSupportedMirror(href)) continue
                        val key = mSeason to currentEp
                        val bucket = grouped.getOrPut(key) { mutableListOf() }
                        bucket.add(href to fullHint)
                    }
                } catch (_: Throwable) {
                }
            } else if (isSupportedMirror(linkUrl)) {
                val epNum = episodeRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val key = seasonFromLabel to epNum
                grouped.getOrPut(key) { mutableListOf() }.add(linkUrl to label)
            }
        }

        val sortedKeys = grouped.keys.sortedWith(compareBy({ it.first }, { it.second }))
        return sortedKeys.map { (season, ep) ->
            val mirrors = grouped[season to ep].orEmpty().distinctBy { it.first }
            val arr = JSONArray()
            for ((u, lbl) in mirrors) {
                arr.put(JSONObject().put("url", u).put("label", lbl))
            }
            newEpisode(arr.toString()) {
                this.name = "Episode $ep"
                this.season = season
                this.episode = ep
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, timeout = 15).document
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

        val allLinks = extractEntryLinks(doc)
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
            val episodes = buildSeriesEpisodes(allLinks, rawTitle)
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

        val emitted = mutableSetOf<String>()
        val initialCount = emitted.size

        for ((entryUrl, entryLabel) in entries.distinctBy { it.first }) {
            val lower = entryUrl.lowercase()
            if (lower.contains("mdrive.")) {
                try {
                    val mDoc = app.get(entryUrl, referer = "$mainUrl/", timeout = 15).document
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
                        val href = absoluteUrl(el.attr("href"))
                        if (!isSupportedMirror(href)) continue
                        val combinedLabel = listOf(entryLabel, mTitle, currentQuality)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                        mirrors.add(href to combinedLabel)
                    }
                    for ((mUrl, mLbl) in mirrors.distinctBy { it.first }) {
                        try {
                            resolveMovies4uMirror(mUrl, mLbl, entryUrl, subtitleCallback, callback, emitted)
                        } catch (_: Throwable) {
                        }
                    }
                } catch (_: Throwable) {
                }
            } else {
                try {
                    resolveMovies4uMirror(entryUrl, entryLabel, "$mainUrl/", subtitleCallback, callback, emitted)
                } catch (_: Throwable) {
                }
            }
        }

        return emitted.size > initialCount
    }
}
