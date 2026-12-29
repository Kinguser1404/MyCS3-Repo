package com.huntfix

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MoviesHuntFixProvider : MainAPI() {
    override var mainUrl: String = FALLBACK_MAIN_URL
    override var name: String = "MoviesHunt Fix"
    override val hasMainPage: Boolean = true
    // Set to "en" so it appears in the default Home source selector alongside MkvBase
    override var lang: String = "en"
    override val hasDownloadSupport: Boolean = true
    override val supportedTypes: Set<TvType> = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://movieshunt.cam"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val UPSTREAM_DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Faisal0786/test/main/urls.json"

        private val SEASON_REGEX = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val EPISODE_REGEX = Regex(
            """(?:Episodes?|Ep)[:.\s-]*0*(\d+)\b""",
            RegexOption.IGNORE_CASE
        )
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val EXTRACTOR_HOST_REGEX = Regex(
            """https?://(?:[\w-]+\.)?(?:hubcloud|vcloud|gdflix|gdlink|gofile|pixeldrain|lncd-gdflix)\.""",
            RegexOption.IGNORE_CASE
        )

        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private val docCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Document>>()

        private fun cachePut(url: String, doc: Document) {
            if (docCache.size > 40) docCache.clear()
            docCache[url] = System.currentTimeMillis() to doc
        }

        private suspend fun fetchCachedDoc(url: String, referer: String): Document {
            val now = System.currentTimeMillis()
            val cached = docCache[url]
            if (cached != null && now - cached.first < CACHE_TTL_MS) return cached.second
            val doc = app.get(url, referer = referer, timeout = 20).document
            cachePut(url, doc)
            return doc
        }

        private fun streamPriority(link: ExtractorLink): Int {
            val n = link.name.lowercase()
            return when {
                n.contains("fslv2") -> 0
                n.contains("[fsl]") -> 1
                n.contains("play4u") || n.contains("[direct]") -> 2
                n.contains("10gbps") || n.contains("fast cloud") -> 3
                n.contains("cloud") -> 4
                n.contains("buzz") -> 5
                n.contains("pixeldrain") -> 6
                else -> 7
            }
        }

        @Volatile
        private var resolvedBaseUrl: String? = null

        @Volatile
        var disabledHosts: Set<String> = setOf(
            "filebee.", "vegadrive.", "vcloud.my", "drivehub.",
            "winexch", "tinyurl", "t.me/", "/tg/", "telegram"
        )

        private fun isHostDisabled(url: String): Boolean {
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
            for (jsonUrl in listOf(DOMAINS_JSON_URL, UPSTREAM_DOMAINS_JSON_URL)) {
                try {
                    val text = app.get(jsonUrl, timeout = 8).text
                    val obj = JSONObject(text)
                    applyDisabledHosts(obj)
                    val remote = obj.optString("movieshunt").trim().trimEnd('/')
                    if (remote.startsWith("http")) {
                        resolvedBaseUrl = remote
                        return remote
                    }
                } catch (_: Throwable) {
                }
            }
            return FALLBACK_MAIN_URL
        }
    }

    override val mainPage = mainPageOf(
        "/page/" to "Latest Releases",
        "/category/bollywood/page/" to "Bollywood",
        "/category/hollywood/page/" to "Hollywood",
        "/category/web-series/page/" to "Web Series",
        "/category/hindi-dubbed/page/" to "Hindi Dubbed"
    )

    private fun ensureBaseUrl(activeUrl: String): String {
        val base = activeUrl.trim().trimEnd('/')
        return if (base.startsWith("http")) base else FALLBACK_MAIN_URL
    }

    private fun toAbsoluteUrl(raw: String?, base: String): String {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return ""
        return when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> "$base$value"
            else -> "$base/$value"
        }
    }

    private fun normalizePoster(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return value.replace("/t/p/original/", "/t/p/w500/")
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val linkEl = selectFirst("h3.entry-title a") ?: return null
        val title = linkEl.text().trim()
        val href = toAbsoluteUrl(linkEl.attr("href"), base)
        if (title.isEmpty() || href.isEmpty()) return null

        val poster = normalizePoster(selectFirst("figure img")?.attr("src"))
        val label = selectFirst("span.video-label")?.text()?.trim().orEmpty()
        val isSeries = title.contains("Season", ignoreCase = true) ||
            title.contains("WEB Series", ignoreCase = true) ||
            title.contains("Complete Series", ignoreCase = true) ||
            href.contains("season-", ignoreCase = true)

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                if (label.isNotEmpty()) addQuality(label)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                if (label.isNotEmpty()) addQuality(label)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = ensureBaseUrl(getLatestMainUrl())
        mainUrl = base
        val url = "$base${request.data}$page/"
        val doc = app.get(url, referer = "$base/").document
        val items = doc.select("article.post").mapNotNull { it.toSearchResult(base) }
        return newHomePageResponse(request.name, items)
    }

    /**
     * Live movieshunt.cam renders /search.html client-side using /lookup.php JSON API.
     */
    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val base = ensureBaseUrl(getLatestMainUrl())
        mainUrl = base
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val results = mutableListOf<SearchResponse>()

        val jsonText = app.get(
            "$base/lookup.php?q=$encoded&page=1",
            referer = "$base/search.html?q=$encoded",
            headers = mapOf("Accept" to "application/json")
        ).text

        val root = JSONObject(jsonText)
        if (!root.optBoolean("ok", false)) return emptyList()

        val hits = root.optJSONArray("hits") ?: return emptyList()
        for (i in 0 until hits.length()) {
            val hit = hits.optJSONObject(i) ?: continue
            val title = hit.optString("post_title").trim()
            val href = toAbsoluteUrl(hit.optString("permalink"), base)
            if (title.isEmpty() || href.isEmpty()) continue

            val poster = normalizePoster(hit.optString("post_thumbnail"))
            val qualityLabel = hit.optString("movie_quality").trim()
            val isSeries = title.contains("Season", ignoreCase = true) ||
                title.contains("WEB Series", ignoreCase = true) ||
                href.contains("season-", ignoreCase = true)

            val item = if (isSeries) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                    if (qualityLabel.isNotEmpty()) addQuality(qualityLabel)
                }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                    if (qualityLabel.isNotEmpty()) addQuality(qualityLabel)
                }
            }
            results.add(item)
        }

        return results
    }

    private fun extractTitle(doc: Document): String {
        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
        if (!ogTitle.isNullOrBlank()) return ogTitle
        return doc.select("h1").firstOrNull { it.text().isNotBlank() }?.text()?.trim().orEmpty()
    }

    private fun extractYear(doc: Document, title: String): Int? {
        val bodyText = doc.select(".single-service-content").text()
        val yearLine = Regex("""(?:Released?\s*Year|Year)\s*:\s*([^\n|]+)""", RegexOption.IGNORE_CASE)
            .find(bodyText)?.groupValues?.getOrNull(1)
        return YEAR_REGEX.find(yearLine ?: "")?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: YEAR_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun extractActors(doc: Document): List<ActorData> {
        val bodyText = doc.select(".single-service-content").text()
        val starsLine = Regex("""Stars\s*:\s*([^\n|]+)""", RegexOption.IGNORE_CASE)
            .find(bodyText)?.groupValues?.getOrNull(1)
            ?.substringBefore("Storyline")
            ?.substringBefore("Download")
            .orEmpty()
        return starsLine.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length < 60 }
            .map { ActorData(Actor(it)) }
    }

    private fun extractPlot(doc: Document): String? {
        val paragraphs = doc.select(".single-service-content p")
            .map { it.text().trim() }
            .filter {
                it.length > 35 &&
                    !it.contains("Download", ignoreCase = true) &&
                    !it.contains("Released Year:", ignoreCase = true) &&
                    !it.contains("Stars:", ignoreCase = true) &&
                    !it.contains("IMDb Rating:", ignoreCase = true)
            }
        return paragraphs.firstOrNull()
    }

    private fun extractHeadingLinkPairs(container: Element): List<Pair<String, Element>> {
        val pairs = mutableListOf<Pair<String, Element>>()
        val headings = container.select("h4, h5")
        for (h in headings) {
            var next = h.nextElementSibling()
            while (next != null && next.tagName() !in listOf("h4", "h5")) {
                if (next.hasClass("downloads-btns-div")) {
                    pairs.add(h.text().trim() to next)
                    break
                }
                next = next.nextElementSibling()
            }
        }
        return pairs
    }

    private fun isUsefulHostLink(href: String): Boolean {
        if (!href.startsWith("http")) return false
        val lower = href.lowercase()
        if (lower.contains("t.me/") ||
            lower.contains("telegram") ||
            lower.contains("how-to-download") ||
            lower.contains("/login")
        ) return false
        return true
    }

    override suspend fun load(url: String): LoadResponse {
        val base = ensureBaseUrl(getLatestMainUrl())
        mainUrl = base
        val targetUrl = toAbsoluteUrl(url, base)
        val doc = app.get(targetUrl, referer = "$base/").document

        val title = extractTitle(doc)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("div.post-thumbnail img")?.attr("src")?.trim()
        val year = extractYear(doc, title)
        val actors = extractActors(doc)
        val plot = extractPlot(doc)
        val tags = doc.select("meta[property=article:section]")
            .map { it.attr("content").trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val dlDivs = doc.select("div.download-links-div")
        val allPairs = dlDivs.flatMap { extractHeadingLinkPairs(it) }

        val isSeries = title.contains("Season", ignoreCase = true) ||
            title.contains("WEB Series", ignoreCase = true) ||
            allPairs.any { (h, _) ->
                h.contains("Season", ignoreCase = true) || h.contains("Episode", ignoreCase = true)
            }

        if (!isSeries) {
            val movieUrls = linkedSetOf<String>()
            for ((_, btnsDiv) in allPairs) {
                for (a in btnsDiv.select("a.btn[href], a[href]")) {
                    val href = a.attr("href").trim()
                    if (isUsefulHostLink(href) &&
                        (href.contains("abhilinks", true) || EXTRACTOR_HOST_REGEX.containsMatchIn(href))
                    ) {
                        movieUrls.add(href)
                    }
                }
            }

            val payload = JSONObject().apply {
                put("type", "movie")
                put("referer", targetUrl)
                put("urls", JSONArray(movieUrls.toList()))
            }.toString()

            return newMovieLoadResponse(title, targetUrl, TvType.Movie, payload) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                if (actors.isNotEmpty()) this.actors = actors
            }
        }

        // Series: group abhilinks URLs by season (separating single-episode pages vs batch/zip pages)
        val seasonSingleUrls = linkedMapOf<Int, MutableSet<String>>()
        val seasonBatchUrls = linkedMapOf<Int, MutableSet<String>>()

        for ((heading, btnsDiv) in allPairs) {
            val seasonNum = SEASON_REGEX.find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val headingIsBatch = heading.contains("ZIP", true) ||
                heading.contains("BATCH", true) ||
                heading.contains("Complete", true)

            for (a in btnsDiv.select("a.btn[href], a[href]")) {
                val href = a.attr("href").trim()
                val btnText = a.text().trim()
                if (!isUsefulHostLink(href) || !href.contains("abhilinks", true)) continue

                val isBatch = headingIsBatch ||
                    btnText.contains("ZIP", true) ||
                    btnText.contains("BATCH", true)

                val bucket = if (isBatch) seasonBatchUrls else seasonSingleUrls
                bucket.getOrPut(seasonNum) { linkedSetOf() }.add(href)
            }
        }

        val episodes = mutableListOf<Episode>()
        val allSeasons = (seasonSingleUrls.keys + seasonBatchUrls.keys).toSortedSet()

        for (seasonNum in allSeasons) {
            val singlePages = seasonSingleUrls[seasonNum].orEmpty().toList()
            val batchPages = seasonBatchUrls[seasonNum].orEmpty().toList()
            val discoveredEpisodes = sortedSetOf<Int>()
            val epToUrls = mutableMapOf<Int, MutableSet<String>>()

            val fetchedSingleDocs = singlePages.amap { pageUrl ->
                val pageDoc = try {
                    fetchCachedDoc(pageUrl, targetUrl)
                } catch (_: Throwable) {
                    null
                }
                pageUrl to pageDoc
            }

            for ((pageUrl, pageDoc) in fetchedSingleDocs) {
                if (pageDoc == null) continue
                val pairs = pageDoc.select("div.download-links-div")
                    .flatMap { extractHeadingLinkPairs(it) }
                for ((h, _) in pairs) {
                    val epNum = EPISODE_REGEX.find(h)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (epNum != null && epNum > 0) {
                        discoveredEpisodes.add(epNum)
                        epToUrls.getOrPut(epNum) { linkedSetOf() }.add(pageUrl)
                    }
                }
            }

            if (discoveredEpisodes.isNotEmpty()) {
                for (epNum in discoveredEpisodes) {
                    val epUrls = epToUrls[epNum].orEmpty().toList()
                    val epPayload = JSONObject().apply {
                        put("type", "episode")
                        put("season", seasonNum)
                        put("episode", epNum)
                        put("referer", targetUrl)
                        put("urls", JSONArray(epUrls))
                    }.toString()

                    episodes.add(
                        newEpisode(epPayload) {
                            this.name = "Episode $epNum"
                            this.season = seasonNum
                            this.episode = epNum
                        }
                    )
                }
            } else if (batchPages.isNotEmpty() || singlePages.isNotEmpty()) {
                val fallbackUrls = (batchPages + singlePages).distinct()
                val batchPayload = JSONObject().apply {
                    put("type", "batch")
                    put("season", seasonNum)
                    put("referer", targetUrl)
                    put("urls", JSONArray(fallbackUrls))
                }.toString()

                episodes.add(
                    newEpisode(batchPayload) {
                        this.name = "Complete Season $seasonNum"
                        this.season = seasonNum
                        this.episode = 1
                    }
                )
            }
        }

        return newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            if (actors.isNotEmpty()) this.actors = actors
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val extractedLinks = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        var referer = mainUrl

        if (data.trim().startsWith("{")) {
            val payload = JSONObject(data)
            val type = payload.optString("type", "movie")
            val targetEp = payload.optInt("episode", -1)
            referer = payload.optString("referer").ifBlank { mainUrl }
            val urlsArr = payload.optJSONArray("urls") ?: JSONArray()
            val urls = (0 until urlsArr.length()).mapNotNull {
                urlsArr.optString(it).takeIf(String::isNotBlank)
            }

            urls.amap { pageUrl ->
                try {
                    if (!pageUrl.contains("abhilinks", ignoreCase = true)) {
                        extractedLinks.add(pageUrl)
                    } else {
                        val doc = fetchCachedDoc(pageUrl, referer)
                        val pairs = doc.select("div.download-links-div")
                            .flatMap { extractHeadingLinkPairs(it) }
                        var matched = false

                        if (type == "episode" && targetEp > 0 && pairs.isNotEmpty()) {
                            for ((heading, btnsDiv) in pairs) {
                                val epNum = EPISODE_REGEX.find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                if (epNum == targetEp) {
                                    for (a in btnsDiv.select("a.btn[href], a[href]")) {
                                        val href = a.attr("href").trim()
                                        if (isUsefulHostLink(href)) {
                                            extractedLinks.add(href)
                                            matched = true
                                        }
                                    }
                                }
                            }
                        }

                        if (!matched) {
                            for (a in doc.select("div.downloads-btns-div a.btn[href], div.downloads-btns-div a[href]")) {
                                val href = a.attr("href").trim()
                                if (isUsefulHostLink(href)) extractedLinks.add(href)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        } else if (data.startsWith("http")) {
            if (data.contains("abhilinks", ignoreCase = true)) {
                val doc = fetchCachedDoc(data, mainUrl)
                for (a in doc.select("div.downloads-btns-div a.btn[href], div.downloads-btns-div a[href]")) {
                    val href = a.attr("href").trim()
                    if (isUsefulHostLink(href)) extractedLinks.add(href)
                }
            } else {
                extractedLinks.add(data)
            }
        }

        if (extractedLinks.isEmpty()) return false

        val collected = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val collector: (ExtractorLink) -> Unit = { collected.add(it) }

        extractedLinks.toList().filterNot { isHostDisabled(it) }.amap { link ->
            try {
                resolveMoviesHuntMirror(link, referer, subtitleCallback, collector)
            } catch (_: Throwable) {
            }
        }

        collected.sortedWith(compareBy({ streamPriority(it) }, { -it.quality }))
            .forEach { callback.invoke(it) }
        return collected.isNotEmpty()
    }
}
