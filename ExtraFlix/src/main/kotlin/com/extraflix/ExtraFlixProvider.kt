package com.extraflix

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class ExtraFlixProvider : MainAPI() {
    override var mainUrl: String = "https://e16.extraflix.mobi"
    override var name: String = "ExtraFlix"
    override val hasMainPage: Boolean = true
    override var lang: String = "en"
    override val hasDownloadSupport: Boolean = true
    override val supportedTypes: Set<TvType> = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://e16.extraflix.mobi"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"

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
            return try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 8).text
                val obj = JSONObject(text)
                applyDisabledHosts(obj)
                val remote = obj.optString("extraflix").trim().trimEnd('/')
                val chosen = if (remote.startsWith("http")) remote else FALLBACK_MAIN_URL
                resolvedBaseUrl = chosen
                chosen
            } catch (_: Throwable) {
                FALLBACK_MAIN_URL
            }
        }

        private val SEASON_REGEX = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val EPISODE_NUM_REGEX = Regex("""Episodes?\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val HOST_LINK_REGEX = Regex(
            """https?://(?:[\w-]+\.)?(?:linkshub|gdflix|gdlink|hubcloud|hubdrive|vcloud|gofile|pixeldrain|lncd-gdflix)\.""",
            RegexOption.IGNORE_CASE
        )
    }

    override val mainPage = mainPageOf(
        "/page/" to "Latest Releases",
        "/category/movies/page/" to "Movies",
        "/category/movies/tamil-movies/page/" to "Tamil Movies",
        "/category/web-series/page/" to "Web Series",
        "/category/animes/page/" to "Anime",
        "/category/4k-uhd-2160p/page/" to "4K Ultra HD",
        "/category/movies/south-indian-movies/page/" to "South Indian",
        "/category/movies/hindi-dubbed-movies/page/" to "Hindi Dubbed",
        "/category/movies/bollywood-movies/page/" to "Bollywood",
        "/category/movies/hollywood-movies/page/" to "Hollywood"
    )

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

    private fun normalizeSearchQuery(raw: String): String {
        return raw.lowercase()
            .replace(Regex("""[()\[\]!?&'"]"""), " ")
            .replace(Regex("""[:,.\-_]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun detectTvType(title: String, href: String, tags: List<String> = emptyList()): TvType {
        val lowerTitle = title.lowercase()
        val lowerHref = href.lowercase()
        return when {
            tags.any { it.contains("Anime", ignoreCase = true) } ||
                lowerHref.contains("/anime") -> TvType.Anime
            lowerTitle.contains("season ") ||
                lowerTitle.contains("season-") ||
                Regex("""\bs\d{1,2}\b""").containsMatchIn(lowerTitle) ||
                lowerTitle.contains("episode") ||
                lowerHref.contains("season-") ||
                tags.any { it.contains("Web-Series", ignoreCase = true) || it.contains("Web Series", ignoreCase = true) } -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val linkEl = selectFirst("h2.entry-title a") ?: return null
        val title = linkEl.text().trim()
        val href = toAbsoluteUrl(linkEl.attr("href"), base)
        if (title.isEmpty() || href.isEmpty()) return null

        val poster = normalizePoster(
            selectFirst("a.ct-media-container img")?.attr("src")
                ?.ifBlank { selectFirst("img.wp-post-image")?.attr("src").orEmpty() }
        )
        val badge = children().firstOrNull { it.tagName() == "span" }?.text()?.trim().orEmpty()
        val qualityHint = badge.ifBlank {
            when {
                title.contains("2160p", true) || title.contains("4K", true) -> "4K"
                title.contains("1080p", true) -> "1080p"
                title.contains("720p", true) -> "720p"
                else -> ""
            }
        }
        val tvType = detectTvType(title, href)

        return if (tvType == TvType.Movie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                if (qualityHint.isNotEmpty()) addQuality(qualityHint)
            }
        } else {
            newTvSeriesSearchResponse(title, href, tvType) {
                this.posterUrl = poster
                if (qualityHint.isNotEmpty()) addQuality(qualityHint)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val url = "$base${request.data}$page/"
        val doc = app.get(url, referer = "$base/").document
        val items = doc.select("article.entry-card").mapNotNull { it.toSearchResult(base) }
        return newHomePageResponse(request.name, items)
    }

    /**
     * Uses ExtraFlix's open Typesense-backed JSON endpoint: /api/search.php?q=<q>&page=<p>
     */
    override suspend fun search(query: String): List<SearchResponse> {
        val normalized = normalizeSearchQuery(query)
        if (normalized.isEmpty()) return emptyList()

        val base = getLatestMainUrl()
        mainUrl = base
        val encoded = URLEncoder.encode(normalized, "UTF-8")
        val jsonText = app.get(
            "$base/api/search.php?q=$encoded&page=1",
            referer = "$base/search.html?q=$encoded",
            headers = mapOf("Accept" to "application/json")
        ).text

        val root = JSONObject(jsonText)
        val hits = root.optJSONArray("hits") ?: return emptyList()
        val results = mutableListOf<SearchResponse>()

        for (i in 0 until hits.length()) {
            val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: continue
            val title = doc.optString("t").trim()
            val href = toAbsoluteUrl(doc.optString("u"), base)
            if (title.isEmpty() || href.isEmpty()) continue

            val poster = normalizePoster(doc.optString("i"))
            val quality = doc.optString("q").trim()
            val tvType = detectTvType(title, href)

            val item = if (tvType == TvType.Movie) {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                    if (quality.isNotEmpty()) addQuality(quality)
                }
            } else {
                newTvSeriesSearchResponse(title, href, tvType) {
                    this.posterUrl = poster
                    if (quality.isNotEmpty()) addQuality(quality)
                }
            }
            results.add(item)
        }

        return results
    }

    private fun extractMetaField(doc: Document, label: String): String? {
        for (p in doc.select("main article .entry-content p")) {
            val text = p.text().trim()
            if (text.startsWith("$label:", ignoreCase = true)) {
                return text.substringAfter(":").trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun extractDownloadButtons(doc: Document): List<Pair<String, String>> {
        val pairs = mutableListOf<Pair<String, String>>()
        val sections = doc.select(
            "div.download-options-section, div.Untouched-download-links-section, div.direct-links-section"
        )

        if (sections.isNotEmpty()) {
            for (section in sections) {
                val sectionHeader = if (section.hasClass("Untouched-download-links-section")) {
                    doc.selectFirst("div.Untouched-links-heading")
                        ?.text()
                        ?.substringBefore("Note:")
                        ?.trim()
                        .orEmpty()
                } else {
                    ""
                }

                for (a in section.select("a.fasc-button[href], a[href*=linkshub]")) {
                    val href = a.attr("href").trim()
                    if (!href.startsWith("http")) continue
                    if (!HOST_LINK_REGEX.containsMatchIn(href)) continue

                    val parentEl = a.parent()
                    val prevEl = if (parentEl != null && parentEl.tagName() == "p") {
                        parentEl.previousElementSibling()
                    } else {
                        null
                    }
                    val prevText = prevEl?.text()?.trim().orEmpty()
                    val itemLabel = if (prevText.isNotEmpty() && !prevText.contains("Download Link", true)) {
                        prevText
                    } else {
                        a.text().trim()
                    }

                    val combinedLabel = if (
                        sectionHeader.isNotBlank() &&
                        !itemLabel.contains("HQ", true) &&
                        !itemLabel.contains("Tam", true)
                    ) {
                        "$sectionHeader | $itemLabel"
                    } else {
                        itemLabel
                    }
                    pairs.add(combinedLabel to href)
                }
            }
        } else {
            for (a in doc.select("a.fasc-button[href], a[href*=linkshub]")) {
                val href = a.attr("href").trim()
                if (!href.startsWith("http")) continue
                if (!HOST_LINK_REGEX.containsMatchIn(href)) continue
                pairs.add(a.text().trim() to href)
            }
        }

        return pairs.distinctBy { it.second }
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val targetUrl = toAbsoluteUrl(url, base)
        val doc = app.get(targetUrl, referer = "$base/").document

        val title = doc.selectFirst("h1.page-title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: "ExtraFlix"

        val poster = doc.selectFirst("main article .entry-content img[alt=Poster]")?.attr("src")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()

        val releaseDate = extractMetaField(doc, "Release Date")
        val year = YEAR_REGEX.find(releaseDate ?: "")?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: YEAR_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val plot = extractMetaField(doc, "Plot")
        val genresFromMeta = extractMetaField(doc, "Genres")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        val categoryTags = doc.select("ul.entry-meta li.meta-categories a[rel=tag]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }

        val tags = (genresFromMeta + categoryTags).distinct()
        val actors = extractMetaField(doc, "Actors")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it.length < 60 }
            ?.map { ActorData(Actor(it)) }
            .orEmpty()

        val buttons = extractDownloadButtons(doc)
        val tvType = detectTvType(title, targetUrl, tags)
        val hasEpisodeArchiveLinks = buttons.any { (_, href) ->
            href.contains("/archives/", ignoreCase = true)
        }
        val isSeries = tvType != TvType.Movie || hasEpisodeArchiveLinks

        if (!isSeries) {
            val payload = JSONObject().apply {
                put("type", "movie")
                put("referer", targetUrl)
                put("urls", JSONArray(buttons.map { it.second }))
            }.toString()

            return newMovieLoadResponse(title, targetUrl, TvType.Movie, payload) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                if (actors.isNotEmpty()) this.actors = actors
            }
        }

        val seasonNum = SEASON_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val episodes = mutableListOf<Episode>()

        if (hasEpisodeArchiveLinks) {
            var epIndex = 1
            for ((label, href) in buttons) {
                val parsedEp = EPISODE_NUM_REGEX.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: epIndex
                val epName = if (label.contains("Episode", ignoreCase = true) && label.length < 60) {
                    label
                } else {
                    "Episode $parsedEp"
                }

                val epPayload = JSONObject().apply {
                    put("type", "episode")
                    put("referer", targetUrl)
                    put("urls", JSONArray(listOf(href)))
                }.toString()

                episodes.add(
                    newEpisode(epPayload) {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epIndex
                    }
                )
                epIndex++
            }
        } else {
            val packPayload = JSONObject().apply {
                put("type", "pack")
                put("referer", targetUrl)
                put("urls", JSONArray(buttons.map { it.second }))
            }.toString()

            episodes.add(
                newEpisode(packPayload) {
                    this.name = "Complete Season $seasonNum"
                    this.season = seasonNum
                    this.episode = 1
                }
            )
        }

        return newTvSeriesLoadResponse(title, targetUrl, tvType, episodes) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            if (actors.isNotEmpty()) this.actors = actors
        }
    }

    private suspend fun expandLinksHubArchive(url: String, referer: String): List<String> {
        return try {
            val doc = fetchCachedDoc(url, referer)
            doc.select("div.entry-content a.fasc-button[href], a[href*=links.linkshub]")
                .map { it.attr("href").trim() }
                .filter { it.startsWith("http") }
                .distinct()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private suspend fun expandLinksHubView(url: String, referer: String): List<String> {
        return try {
            val doc = fetchCachedDoc(url, referer)
            val container = doc.selectFirst("section.content-wrapper") ?: doc
            container.select("a[href]")
                .map { it.attr("href").trim() }
                .filter { href ->
                    if (!href.startsWith("http")) return@filter false
                    val lower = href.lowercase()
                    !lower.contains("/save/") &&
                        !lower.contains("t.me/") &&
                        !lower.contains("telegram") &&
                        !lower.contains("drivehub.") &&
                        !lower.contains("linkshub.fun")
                }
                .distinct()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val rawUrls = mutableListOf<String>()
        var referer = mainUrl

        if (data.trim().startsWith("{")) {
            val payload = JSONObject(data)
            referer = payload.optString("referer").ifBlank { mainUrl }
            val arr = payload.optJSONArray("urls") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim()
                if (u.startsWith("http")) rawUrls.add(u)
            }
        } else if (data.startsWith("http")) {
            rawUrls.add(data.trim())
        }

        val viewUrls = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        val finalLinks = java.util.Collections.synchronizedSet(linkedSetOf<String>())

        rawUrls.amap { u ->
            when {
                u.contains("linkshub", true) && u.contains("/archives/", true) -> {
                    viewUrls.addAll(expandLinksHubArchive(u, referer))
                }
                u.contains("linkshub", true) && u.contains("/view/", true) -> {
                    viewUrls.add(u)
                }
                else -> finalLinks.add(u)
            }
        }

        viewUrls.toList().amap { viewUrl ->
            finalLinks.addAll(expandLinksHubView(viewUrl, referer))
        }

        if (finalLinks.isEmpty()) return false

        val collected = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val collector: (ExtractorLink) -> Unit = { collected.add(it) }

        finalLinks.toList().filterNot { isHostDisabled(it) }.amap { link ->
            try {
                resolveExtraFlixMirror(link, referer, subtitleCallback, collector)
            } catch (_: Throwable) {
            }
        }

        collected.sortedWith(compareBy({ streamPriority(it) }, { -it.quality }))
            .forEach { callback.invoke(it) }
        return collected.isNotEmpty()
    }
}
