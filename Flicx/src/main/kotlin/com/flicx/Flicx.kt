package com.flicx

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
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class Flicx : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "Flicx"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    companion object {
        private const val FALLBACK_MAIN_URL = "https://fli.cx"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val PAGE_SIZE = 48
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val JSON_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        private val HTML_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private val seasonCache = ConcurrentHashMap<String, Pair<Long, List<Episode>>>()

        @Volatile
        private var resolvedBaseUrl: String? = null

        suspend fun getLatestMainUrl(): String {
            resolvedBaseUrl?.let { return it }
            return try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 8).text
                val remote = JSONObject(text).optString("flicx").trim().trimEnd('/')
                val chosen = if (remote.startsWith("http")) remote else FALLBACK_MAIN_URL
                resolvedBaseUrl = chosen
                chosen
            } catch (_: Throwable) {
                FALLBACK_MAIN_URL
            }
        }

        private suspend fun fetchTextWithRetry(
            url: String,
            referer: String,
            headers: Map<String, String> = JSON_HEADERS
        ): String {
            var lastError: Throwable? = null
            for (attempt in 1..2) {
                try {
                    val res = app.get(url, referer = referer, headers = headers, timeout = 30)
                    if (res.code in 200..299) return res.text
                    lastError = RuntimeException("HTTP ${res.code} from $url")
                } catch (e: Throwable) {
                    lastError = e
                }
            }
            throw lastError ?: RuntimeException("Failed to fetch $url")
        }
    }

    override val mainPage = mainPageOf(
        "sort=popular" to "Popular",
        "sort=added" to "Recently Added",
        "lang=ta&type=movie&sort=popular" to "Tamil Movies",
        "lang=ta&type=tv&sort=popular" to "Tamil Series",
        "lang=ta&sort=new" to "Tamil New",
        "lang=ml&sort=popular" to "Malayalam",
        "lang=te&sort=popular" to "Telugu",
        "lang=hi&sort=popular" to "Hindi",
        "type=movie&sort=popular" to "All Movies",
        "type=tv&sort=popular" to "All Series",
        "sort=rating" to "Top Rated"
    )

    private val idFromUrlRegex = Regex("""/title/([a-zA-Z0-9]+)""")
    private val seasonPathRegex = Regex("""/title/[^/]+/season/(\d+)/?""")
    private val dataEpRegex = Regex("""s(\d+)e(\d+)""", RegexOption.IGNORE_CASE)
    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")

    private fun extractId(url: String): String {
        return idFromUrlRegex.find(url)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun buildPosterFromJson(item: JSONObject, base: String): String? {
        val p = item.optJSONObject("p") ?: return null
        val x = p.optString("x").trim()
        val u = p.optString("u").trim()
        if (x == "tm" && u.startsWith("/")) {
            return "https://image.tmdb.org/t/p/w500$u"
        }
        val b = p.optString("b").trim()
        if (b.isNotEmpty()) {
            return "$base/img/$b-480.jpg"
        }
        return null
    }

    private fun parseSearchItem(item: JSONObject, base: String): SearchResponse? {
        val id = item.optString("id").trim()
        val title = item.optString("t").trim()
        if (id.isEmpty() || title.isEmpty()) return null
        val kind = item.optString("kind").trim().lowercase()
        val tvType = when {
            kind.contains("series") || kind.contains("tv") || kind.contains("mini") -> TvType.TvSeries
            kind.contains("anime") -> TvType.Anime
            else -> TvType.Movie
        }
        val poster = buildPosterFromJson(item, base)
        val year = item.optInt("y", 0).takeIf { it in 1900..2100 }
        val url = "$base/title/$id/"

        return if (tvType == TvType.Movie) {
            newMovieSearchResponse(title, url, tvType) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, url, tvType) {
                this.posterUrl = poster
                this.year = year
            }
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

    private fun qualityLabel(height: Int): String {
        return when {
            height >= 1800 -> "4K"
            height >= 900 -> "1080p"
            height >= 600 -> "720p"
            height >= 400 -> "480p"
            height > 0 -> "${height}p"
            else -> "Auto"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val offset = ((page - 1).coerceAtLeast(0)) * PAGE_SIZE
        val url = "$base/api/browse?${request.data}&offset=$offset"
        val text = fetchTextWithRetry(url, "$base/", JSON_HEADERS)
        val root = JSONObject(text)
        val total = root.optInt("total", 0)
        val arr = root.optJSONArray("items")
        val items = mutableListOf<SearchResponse>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseSearchItem(obj, base)?.let { items.add(it) }
            }
        }
        val hasNext = (offset + items.size) < total && items.isNotEmpty()
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val base = getLatestMainUrl()
        mainUrl = base
        val encoded = URLEncoder.encode(q, "UTF-8")
        val text = fetchTextWithRetry("$base/api/search?q=$encoded", "$base/", JSON_HEADERS)
        val arr = JSONObject(text).optJSONArray("items") ?: return emptyList()
        val results = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parseSearchItem(obj, base)?.let { results.add(it) }
        }
        return results.distinctBy { it.url }
    }

    private suspend fun fetchSeasonEpisodes(base: String, id: String, seasonNum: Int): List<Episode> {
        val cacheKey = "$id:s$seasonNum"
        val cached = seasonCache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) {
            return cached.second
        }

        val url = "$base/title/$id/season/$seasonNum/"
        val html = fetchTextWithRetry(url, "$base/title/$id/", HTML_HEADERS)
        val doc = Jsoup.parse(html, base)
        val list = mutableListOf<Episode>()
        val epEls = doc.select("li.ep")
        for ((idx, el) in epEls.withIndex()) {
            val dataEp = el.attr("data-ep").trim()
            val m = dataEpRegex.find(dataEp)
            val s = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: seasonNum
            val e = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: (idx + 1)
            val nameEl = el.selectFirst("span.ep__name")
            val epName = if (nameEl != null) nameEl.text().trim() else ""
            val plotEl = el.selectFirst("span.ep__text")
            val epPlot = if (plotEl != null) plotEl.text().trim().ifBlank { null } else null
            val imgEl = el.selectFirst("img")
            val epPoster = if (imgEl != null) imgEl.attr("src").trim().ifBlank { null } else null
            val payload = JSONObject().put("id", id).put("s", s).put("e", e).toString()

            list.add(
                newEpisode(payload) {
                    this.name = epName.ifBlank { "Episode $e" }
                    this.season = s
                    this.episode = e
                    this.description = epPlot
                    this.posterUrl = epPoster
                }
            )
        }
        if (list.isNotEmpty()) {
            if (seasonCache.size > 60) seasonCache.clear()
            seasonCache[cacheKey] = System.currentTimeMillis() to list
        }
        return list
    }

    override suspend fun load(url: String): LoadResponse {
        val base = getLatestMainUrl()
        mainUrl = base
        val id = extractId(url)
        val pageUrl = if (id.isNotEmpty()) "$base/title/$id/" else url
        val html = fetchTextWithRetry(pageUrl, "$base/", HTML_HEADERS)
        val doc = Jsoup.parse(html, base)

        val h1Name = doc.selectFirst("h1 span.titleart__name, h1")?.text()?.trim().orEmpty()
        val titleTag = doc.title().substringBefore(" | Flicx").trim()
        val cleanTitle = h1Name.ifBlank {
            titleTag.replace(Regex("""\s*\(\d{4}[–\-]?\d*\)\s*$"""), "").trim()
        }.ifBlank { "Flicx" }

        val ogImg = doc.selectFirst("meta[property=og:image]")
        val poster = if (ogImg != null) {
            val raw = ogImg.attr("content").trim()
            if (raw.startsWith("http")) raw else if (raw.startsWith("/")) "$base$raw" else null
        } else null

        val descMeta = doc.selectFirst("meta[name=description]")
        val plot = if (descMeta != null) descMeta.attr("content").trim().ifBlank { null } else null
        val year = yearRegex.find(titleTag)?.groupValues?.getOrNull(1)?.toIntOrNull()

        var score: Score? = null
        val scoreEl = doc.selectFirst("span.score")
        if (scoreEl != null) {
            val sTxt = scoreEl.text().trim()
            if (sTxt.isNotEmpty()) score = Score.from10(sTxt)
        }

        val seasonNums = doc.select("a[href*=/season/]")
            .mapNotNull { seasonPathRegex.find(it.attr("href"))?.groupValues?.getOrNull(1)?.toIntOrNull() }
            .distinct()
            .sorted()
            .take(20)

        if (id.isNotEmpty() && seasonNums.isNotEmpty()) {
            val allEpisodes = seasonNums.amap { sNum ->
                try {
                    fetchSeasonEpisodes(base, id, sNum)
                } catch (_: Throwable) {
                    emptyList()
                }
            }.flatten().sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))

            if (allEpisodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(cleanTitle, pageUrl, TvType.TvSeries, allEpisodes) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plot
                    this.score = score
                }
            }
        }

        val moviePayload = JSONObject().put("id", id).put("s", 0).put("e", 0).toString()
        return newMovieLoadResponse(cleanTitle, pageUrl, TvType.Movie, moviePayload) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.score = score
        }
    }

    private fun subPriority(lang: String): Int {
        return when (lang.lowercase()) {
            "ta" -> 0
            "en" -> 1
            "hi" -> 2
            "ml" -> 3
            "te" -> 4
            "kn" -> 5
            else -> 10
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = getLatestMainUrl()
        val obj = try {
            JSONObject(data)
        } catch (_: Throwable) {
            return false
        }
        val id = obj.optString("id").trim()
        val s = obj.optInt("s", 0)
        val e = obj.optInt("e", 0)
        if (id.isEmpty()) return false

        val query = if (s > 0 && e > 0) "id=$id&s=$s&e=$e" else "id=$id"
        val playUrl = "$base/api/play?$query"
        val subsUrl = "$base/api/subs?$query"
        val streamHeaders = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to "$base/",
            "Origin" to base
        )

        val responses = listOf(playUrl, subsUrl).amap { u ->
            u to try {
                fetchTextWithRetry(u, "$base/title/$id/", JSON_HEADERS)
            } catch (_: Throwable) {
                ""
            }
        }.toMap()

        // 1. Subtitles (.vtt)
        val subsRaw = responses[subsUrl].orEmpty()
        if (subsRaw.isNotEmpty()) {
            try {
                val tracks = JSONObject(subsRaw).optJSONArray("tracks")
                if (tracks != null) {
                    val parsedSubs = mutableListOf<Triple<Int, String, String>>()
                    for (i in 0 until tracks.length()) {
                        val t = tracks.optJSONObject(i) ?: continue
                        val src = t.optString("src").trim()
                        if (src.isEmpty()) continue
                        val absSrc = if (src.startsWith("http")) src else "$base$src"
                        val langCode = t.optString("language").trim()
                        val label = t.optString("label").trim().ifBlank { langCode }
                        val sdh = if (t.optBoolean("sdh", false)) " (SDH)" else ""
                        parsedSubs.add(Triple(subPriority(langCode), "$label$sdh", absSrc))
                    }
                    parsedSubs.sortedBy { it.first }.forEach { (_, label, subUrl) ->
                        subtitleCallback.invoke(newSubtitleFile(label, subUrl))
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // 2. HLS Sources + backup CDN mirrors from "also"
        val playRaw = responses[playUrl].orEmpty()
        if (playRaw.isEmpty()) return false

        val sources = try {
            JSONObject(playRaw).optJSONArray("sources")
        } catch (_: Throwable) {
            null
        } ?: return false

        var emittedCount = 0
        val seenUrls = mutableSetOf<String>()

        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val fileUrl = src.optString("file").trim()
            if (!fileUrl.startsWith("http")) continue
            val height = src.optInt("height", 0)
            val qVal = heightToQuality(height)
            val qLabel = qualityLabel(height)
            val isHls = src.optString("type").equals("hls", true) ||
                fileUrl.substringBefore("?").endsWith(".m3u8", true)
            val linkType = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO

            if (seenUrls.add(fileUrl)) {
                emittedCount++
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "Flicx [$qLabel]",
                        url = fileUrl,
                        type = linkType
                    ) {
                        this.quality = qVal
                        this.headers = streamHeaders
                        this.referer = "$base/"
                    }
                )
            }

            // Backup CDN hosts listed in "also"
            val alsoArr = src.optJSONArray("also")
            if (alsoArr != null) {
                val pathAndQuery = try {
                    val uri = URI(fileUrl)
                    val q = if (!uri.rawQuery.isNullOrBlank()) "?${uri.rawQuery}" else ""
                    "${uri.rawPath}$q"
                } catch (_: Throwable) {
                    ""
                }
                if (pathAndQuery.isNotEmpty()) {
                    for (j in 0 until alsoArr.length()) {
                        val altHost = alsoArr.optString(j).trim().trimEnd('/')
                        if (!altHost.startsWith("http")) continue
                        val altUrl = "$altHost$pathAndQuery"
                        if (seenUrls.add(altUrl)) {
                            emittedCount++
                            callback.invoke(
                                newExtractorLink(
                                    source = name,
                                    name = "Flicx [$qLabel Backup ${j + 1}]",
                                    url = altUrl,
                                    type = linkType
                                ) {
                                    this.quality = qVal
                                    this.headers = streamHeaders
                                    this.referer = "$base/"
                                }
                            )
                        }
                    }
                }
            }
        }

        return emittedCount > 0
    }
}
