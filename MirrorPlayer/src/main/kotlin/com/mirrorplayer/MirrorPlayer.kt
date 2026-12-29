package com.mirrorplayer

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.amap
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Collections
import java.util.Locale

class MirrorPlayer : MainAPI() {
    override var mainUrl = "https://hubcloud.mov"
    override var name = "Mirror Player"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "playlist" to "My Saved Playlist"
    )

    companion object {
        private const val PLAYLIST_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/playlist.json"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val FALLBACK_SAMPLE_URL =
            "https://hubcloud.mov/video/packs/p2i3h3o9mnzzy1h"
        private const val PLAYLIST_CACHE_TTL_MS = 5 * 60 * 1000L

        private data class PlaylistMeta(
            val title: String,
            val url: String,
            val tvType: TvType,
            val poster: String?,
            val plot: String?,
            val year: Int?
        )

        @Volatile
        private var cachedPlaylist: Pair<Long, List<SearchResponse>>? = null

        @Volatile
        private var cachedMetaByUrl: Map<String, PlaylistMeta> = emptyMap()

        @Volatile
        private var blocklistLoaded = false

        @Volatile
        private var disabledHosts: Set<String> = setOf(
            "filebee.", "vegadrive.", "vcloud.my", "drivehub.",
            "winexch", "tinyurl", "t.me/", "/tg/", "telegram"
        )

        private fun isHostDisabled(url: String): Boolean {
            val lower = url.lowercase()
            return disabledHosts.any { it.isNotBlank() && lower.contains(it) }
        }

        private suspend fun ensureBlocklistLoaded() {
            if (blocklistLoaded) return
            blocklistLoaded = true
            try {
                val text = app.get(DOMAINS_JSON_URL, timeout = 4).text
                val arr = JSONObject(text).optJSONArray("disabledHosts") ?: return
                val parsed = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim().lowercase()
                    if (item.isNotEmpty()) parsed.add(item)
                }
                if (parsed.isNotEmpty()) disabledHosts = parsed
            } catch (_: Throwable) {
            }
        }

        private fun streamPriority(link: ExtractorLink): Int {
            val n = link.name.lowercase()
            return when {
                n.contains("fslv2") -> 0
                n.contains("[fsl]") -> 1
                n.contains("[direct]") -> 2
                n.contains("fast cloud") -> 3
                n.contains("pixeldrain") -> 5
                else -> 6
            }
        }
    }

    private val varUrlRegex = Regex("""var\s+url\s*=\s*['"]([^'"]+)['"]""")
    private val reurlRegex = Regex("""var\s+reurl\s*=\s*['"]([^'"]+)['"]""")
    private val doubleAtobRegex = Regex(
        """var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]\s*\)\s*\)"""
    )
    private val packJsonRegex = Regex(
        """const\s+packData\s*=\s*JSON\.parse\s*\(\s*`([\s\S]*?)`\s*\)"""
    )
    private val seRegex = Regex("""[Ss](\d{1,2})\s*[Ee](\d{1,3})""")
    private val epOnlyRegex = Regex("""(?:Episode|Ep\.?|E)\s*0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)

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

    private fun resolveHref(raw: String, base: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$base$trimmed"
            else -> "$base/$trimmed"
        }
    }

    private fun decodeBase64Safe(raw: String): String? {
        var padded = raw.trim().replace('-', '+').replace('_', '/')
        val rem = padded.length % 4
        if (rem != 0) padded += "=".repeat(4 - rem)
        return try {
            base64Decode(padded)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isArchiveUrl(url: String): Boolean {
        val path = url.substringBefore("?").lowercase()
        return path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
    }

    private fun isBlockedHtml(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("<title>just a moment") ||
            lower.contains("cf-turnstile") ||
            lower.contains("challenges.cloudflare.com/turnstile")
    }

    private fun parseQuality(text: String): Int {
        return when {
            text.contains("2160p", true) || text.contains("4K", true) -> Qualities.P2160.value
            text.contains("1080p", true) -> Qualities.P1080.value
            text.contains("720p", true) -> Qualities.P720.value
            text.contains("480p", true) -> Qualities.P480.value
            text.contains("360p", true) -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.0f MB", mb)
        }
    }

    private fun extractTags(text: String): String {
        val parts = mutableListOf<String>()
        when {
            text.contains("2160p", true) || text.contains("4K", true) -> parts.add("4K")
            Regex("""\bHQ[.\s_-]*1080p\b|\b1080p\s*HQ\b""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> parts.add("HQ 1080p")
            text.contains("1080p", true) -> parts.add("1080p")
            text.contains("720p", true) -> parts.add("720p")
            text.contains("480p", true) -> parts.add("480p")
        }
        val lower = text.lowercase()
        if (lower.contains("hdr") || lower.contains("dolby vision") || Regex("""\bdv\b""").containsMatchIn(lower)) {
            parts.add("HDR")
        }
        if (lower.contains("hevc") || lower.contains("h265") || lower.contains("h.265") || lower.contains("x265")) {
            parts.add("HEVC")
        }
        when {
            lower.contains("multi") -> parts.add("MULTi")
            lower.contains("tamil") || Regex("""\btam\b""").containsMatchIn(lower) -> parts.add("TAM")
            lower.contains("dual") -> parts.add("DUAL")
            lower.contains("telugu") || Regex("""\btel\b""").containsMatchIn(lower) -> parts.add("TEL")
            lower.contains("hindi") || Regex("""\bhin\b""").containsMatchIn(lower) -> parts.add("HIN")
        }
        return if (parts.isNotEmpty()) " [${parts.joinToString(" ")}]" else ""
    }

    private fun cleanSeriesTitle(fileName: String): String {
        val match = seRegex.find(fileName)
        val beforeSe = if (match != null) fileName.substring(0, match.range.first) else fileName.substringBeforeLast('.')
        val cleaned = beforeSe.replace('.', ' ').replace('_', ' ').trim(' ', '-', '[', ']')
        return if (cleaned.isNotBlank()) cleaned else "Mirror Pack"
    }

    private fun cleanEpisodeTitle(fileName: String): String {
        val noExt = fileName.substringBeforeLast('.')
        val m = seRegex.find(noExt) ?: return noExt.replace('.', ' ').trim()
        return noExt.substring(m.range.last + 1)
            .replace(Regex("""\b(2160p|1080p|720p|480p|4K|WEB-DL|WEBRip|BluRay|HDRip|JioHotStar|JIOHS|NF|AMZN|MULTi|AAC|DDP|H\.?264|H\.?265|x264|x265|HEVC|HDR).*$""", RegexOption.IGNORE_CASE), "")
            .replace('.', ' ')
            .replace('_', ' ')
            .trim(' ', '-', '[', ']')
    }

    private fun describeUrl(url: String): String {
        val host = try {
            URI(url).host.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return when {
            url.contains("/video/packs/", true) -> "Open HubCloud Pack ($host)"
            url.contains("pixeldrain.", true) && url.contains("/l/", true) -> "Open PixelDrain List ($host)"
            url.contains("hubcloud.", true) -> "Open HubCloud Link ($host)"
            url.contains("gdflix.", true) -> "Open GDFlix Link ($host)"
            url.contains("hubdrive.", true) -> "Open HubDrive Link ($host)"
            url.contains("fastdl.", true) -> "Open FastDL Link ($host)"
            url.contains("pixeldrain.", true) -> "Open PixelDrain Link"
            else -> "Open Direct Stream ($host)"
        }
    }

    private fun dedupeKey(url: String): String {
        return url.substringBefore("?").lowercase()
    }

    private suspend fun resolveValidPixeldrainUrl(rawUrl: String): String? {
        val clean = rawUrl.trim()
        if (!clean.contains("/u/", ignoreCase = true)) return clean
        val base = extractBaseUrl(clean)
        val id = clean.substringAfter("/u/").substringBefore("?").substringBefore("/").trim()
        if (id.isEmpty()) return null
        return try {
            val infoRes = app.get("$base/api/file/$id/info", timeout = 4)
            if (infoRes.code == 404 || infoRes.text.contains("not_found", true)) null
            else "$base/api/file/$id?download"
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), false)

        val now = System.currentTimeMillis()
        val cached = cachedPlaylist
        if (cached != null && now - cached.first < PLAYLIST_CACHE_TTL_MS && cached.second.isNotEmpty()) {
            return newHomePageResponse(request.name, cached.second, false)
        }

        val items = mutableListOf<SearchResponse>()
        val metaMap = mutableMapOf<String, PlaylistMeta>()
        try {
            val raw = app.get(PLAYLIST_JSON_URL, timeout = 6).text
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (!url.startsWith("http")) continue
                val title = obj.optString("title").trim().ifBlank { describeUrl(url) }
                val typeStr = obj.optString("type").trim()
                val tvType = if (typeStr.equals("TvSeries", true) || url.contains("/pack", true) || url.contains("/l/", true)) {
                    TvType.TvSeries
                } else {
                    TvType.Movie
                }
                val poster = obj.optString("poster").trim().ifBlank { null }
                val plot = obj.optString("plot").trim().ifBlank { null }
                val year = obj.optInt("year", 0).takeIf { it in 1900..2100 }
                metaMap[url] = PlaylistMeta(title, url, tvType, poster, plot, year)
                items.add(
                    newMovieSearchResponse(title, url, tvType) {
                        this.posterUrl = poster
                    }
                )
            }
            if (items.isNotEmpty()) {
                cachedPlaylist = now to items.toList()
                cachedMetaByUrl = metaMap.toMap()
            }
        } catch (_: Throwable) {
        }

        if (items.isEmpty()) {
            items.add(
                newMovieSearchResponse(
                    "The Court S01E65-E68 (Sample Pack)",
                    FALLBACK_SAMPLE_URL,
                    TvType.TvSeries
                )
            )
        }
        return newHomePageResponse(request.name, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val urls = Regex("""https?://\S+""")
            .findAll(query.trim())
            .map { it.value.trimEnd(',', ';', ')') }
            .distinct()
            .toList()

        if (urls.isEmpty()) return emptyList()

        return urls.map { u ->
            val meta = cachedMetaByUrl[u]
            val type = meta?.tvType ?: if (u.contains("/pack", true) || (u.contains("pixeldrain.", true) && u.contains("/l/", true))) {
                TvType.TvSeries
            } else {
                TvType.Movie
            }
            val display = meta?.title ?: describeUrl(u)
            newMovieSearchResponse(display, u, type) {
                this.posterUrl = meta?.poster
            }
        }
    }

    private fun extractEpisodeBadge(fileName: String, sizeStr: String): String {
        val tag = extractTags(fileName).trim().trim('[', ']')
        return listOf(tag, sizeStr).filter { it.isNotBlank() }.joinToString(" • ")
    }

    private fun extractYearFromText(text: String): Int? {
        return Regex("""\b(19\d{2}|20\d{2})\b""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = url.trim()
        val pageBase = extractBaseUrl(cleanUrl)
        val meta = cachedMetaByUrl[cleanUrl]

        // 1. HubCloud Video Pack (/video/packs/<id>) -> full TvSeries with real episode list
        if (cleanUrl.contains("/video/packs/", ignoreCase = true)) {
            val res = app.get(cleanUrl, referer = "$pageBase/", timeout = 15)
            val html = res.text
            val jsonRaw = packJsonRegex.find(html)?.groupValues?.getOrNull(1)
            if (!jsonRaw.isNullOrBlank()) {
                val packObj = try {
                    JSONObject(jsonRaw)
                } catch (_: Throwable) {
                    try {
                        JSONObject(jsonRaw.replace("\\\"", "\"").replace("\\\\", "\\"))
                    } catch (_: Throwable) {
                        null
                    }
                }
                val files = packObj?.optJSONArray("files")
                if (files != null && files.length() > 0) {
                    val episodes = mutableListOf<Episode>()
                    var seriesName = meta?.title ?: "HubCloud Pack"
                    var totalBytes = 0L
                    var firstFileName = ""
                    for (i in 0 until files.length()) {
                        val f = files.optJSONObject(i) ?: continue
                        val shareId = f.optString("share_id").trim()
                        if (shareId.isEmpty()) continue
                        val fileName = f.optString("file_name").trim()
                        val rawBytes = f.optLong("file_size", 0L)
                        totalBytes += rawBytes
                        val fileSize = formatBytes(rawBytes)
                        if (i == 0 && fileName.isNotBlank()) {
                            firstFileName = fileName
                            if (meta == null) seriesName = cleanSeriesTitle(fileName)
                        }
                        val seMatch = seRegex.find(fileName)
                        val seasonNum = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                        val epNum = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                            ?: epOnlyRegex.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            ?: (i + 1)
                        val epTitleRaw = cleanEpisodeTitle(fileName).ifBlank { "Episode $epNum" }
                        val badge = extractEpisodeBadge(fileName, fileSize)
                        val epDisplay = if (badge.isNotBlank()) "$epTitleRaw [$badge]" else epTitleRaw
                        val epUrl = "$pageBase/video/$shareId"
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epDisplay
                                this.season = seasonNum
                                this.episode = epNum
                            }
                        )
                    }
                    if (episodes.isNotEmpty()) {
                        val sorted = episodes.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
                        val totalSize = formatBytes(totalBytes)
                        val summaryTag = extractTags(firstFileName).trim()
                        val builtPlot = meta?.plot ?: buildString {
                            append("Direct HubCloud pack (${sorted.size} episodes")
                            if (totalSize.isNotBlank()) append(" • $totalSize total")
                            append(")")
                            if (summaryTag.isNotBlank()) append(" $summaryTag")
                            append(". Edit MyCS3-Repo/playlist.json to pin more links on Home.")
                        }
                        val builtYear = meta?.year ?: extractYearFromText(firstFileName)
                        return newTvSeriesLoadResponse(seriesName, cleanUrl, TvType.TvSeries, sorted) {
                            this.posterUrl = meta?.poster
                            this.year = builtYear
                            this.plot = builtPlot
                        }
                    }
                }
            }
        }

        // 2. Pixeldrain List/Folder (/l/<id>) -> full TvSeries episode list via /api/list/<id>
        if (cleanUrl.contains("pixeldrain.", true) && cleanUrl.contains("/l/", true)) {
            val listId = cleanUrl.substringAfter("/l/").substringBefore("?").substringBefore("/").trim()
            if (listId.isNotEmpty()) {
                try {
                    val res = app.get("$pageBase/api/list/$listId", timeout = 12)
                    val obj = JSONObject(res.text)
                    val files = obj.optJSONArray("files")
                    if (obj.optBoolean("success", false) && files != null && files.length() > 0) {
                        var seriesName = meta?.title ?: obj.optString("title").trim().ifBlank { "PixelDrain List" }
                        val episodes = mutableListOf<Episode>()
                        var totalBytes = 0L
                        var firstFileName = ""
                        for (i in 0 until files.length()) {
                            val f = files.optJSONObject(i) ?: continue
                            val id = f.optString("id").trim()
                            val fName = f.optString("name").trim()
                            if (id.isEmpty() || isArchiveUrl(fName)) continue
                            val rawBytes = f.optLong("size", 0L)
                            totalBytes += rawBytes
                            if (i == 0 && fName.isNotBlank()) {
                                firstFileName = fName
                                if (meta == null && seriesName == "PixelDrain List") {
                                    seriesName = cleanSeriesTitle(fName)
                                }
                            }
                            val sizeStr = formatBytes(rawBytes)
                            val seMatch = seRegex.find(fName)
                            val seasonNum = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                            val epNum = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                                ?: epOnlyRegex.find(fName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                ?: (i + 1)
                            val epTitleRaw = cleanEpisodeTitle(fName).ifBlank { "Episode $epNum" }
                            val badge = extractEpisodeBadge(fName, sizeStr)
                            val epDisplay = if (badge.isNotBlank()) "$epTitleRaw [$badge]" else epTitleRaw
                            episodes.add(
                                newEpisode("$pageBase/api/file/$id?download") {
                                    this.name = epDisplay
                                    this.season = seasonNum
                                    this.episode = epNum
                                }
                            )
                        }
                        if (episodes.isNotEmpty()) {
                            val sorted = episodes.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
                            val totalSize = formatBytes(totalBytes)
                            return newTvSeriesLoadResponse(seriesName, cleanUrl, TvType.TvSeries, sorted) {
                                this.posterUrl = meta?.poster
                                this.year = meta?.year ?: extractYearFromText(firstFileName)
                                this.plot = meta?.plot ?: "PixelDrain list (${sorted.size} playable files${if (totalSize.isNotBlank()) " • $totalSize total" else ""})."
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }

        // 3. GDFlix Pack (/pack/<id>) -> TvSeries of /file/<id> items if non-gated
        if (cleanUrl.contains("gdflix.", true) && cleanUrl.contains("/pack/", true)) {
            val res = app.get(cleanUrl, referer = "$pageBase/", timeout = 15)
            if (res.code == 200 && !isBlockedHtml(res.text)) {
                val doc = res.document
                val episodes = mutableListOf<Episode>()
                var seriesName = meta?.title ?: "GDFlix Pack"
                val titleEl = doc.selectFirst("h5, h4, h3, title")
                if (meta == null && titleEl != null) {
                    val t = titleEl.text().replace("GDFlix |", "").trim()
                    if (t.isNotBlank()) seriesName = cleanSeriesTitle(t)
                }
                val fileLinks = doc.select("a[href*=/file/]").distinctBy { it.attr("href").trim() }
                for ((idx, a) in fileLinks.withIndex()) {
                    val fUrl = resolveHref(a.attr("href"), pageBase)
                    val fName = a.text().trim()
                    if (fUrl.isBlank() || fName.isBlank() || isArchiveUrl(fName)) continue
                    val seMatch = seRegex.find(fName)
                    val seasonNum = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                    val epNum = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: epOnlyRegex.find(fName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: (idx + 1)
                    val epTitle = cleanEpisodeTitle(fName).ifBlank { fName }
                    episodes.add(
                        newEpisode(fUrl) {
                            this.name = epTitle
                            this.season = seasonNum
                            this.episode = epNum
                        }
                    )
                }
                if (episodes.isNotEmpty()) {
                    val sorted = episodes.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
                    return newTvSeriesLoadResponse(seriesName, cleanUrl, TvType.TvSeries, sorted) {
                        this.posterUrl = meta?.poster
                        this.year = meta?.year
                        this.plot = meta?.plot
                    }
                }
            }
        }

        val title = meta?.title ?: try {
            val seg = URI(cleanUrl).path.trimEnd('/').substringAfterLast('/')
            seg.ifBlank { describeUrl(cleanUrl) }
        } catch (_: Throwable) {
            describeUrl(cleanUrl)
        }
        return newMovieLoadResponse(title, cleanUrl, TvType.Movie, cleanUrl) {
            this.posterUrl = meta?.poster
            this.year = meta?.year ?: extractYearFromText(title)
            this.plot = meta?.plot ?: "Direct mirror link. Tap Play to resolve non-gated streams."
        }
    }

    private suspend fun resolveFastDl(
        url: String,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val base = extractBaseUrl(url)
        val res = app.get(url, referer = "$base/", timeout = 15)
        if (res.code == 403 || res.code == 404 || isBlockedHtml(res.text)) return
        val reurl = reurlRegex.find(res.text)?.groupValues?.getOrNull(1)?.trim() ?: return
        val direct = if (reurl.contains("link=")) reurl.substringAfter("link=") else reurl
        if (direct.startsWith("http") && !isArchiveUrl(direct) && emitted.add(dedupeKey(direct))) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "FastDL${extractTags(direct)} [Direct]",
                    url = direct,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = parseQuality(direct)
                }
            )
        }
    }

    private suspend fun resolveHubCloud(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val pageBase = extractBaseUrl(url)
        val firstRes = app.get(url, referer = "$pageBase/", timeout = 15)
        if (firstRes.code == 403 || firstRes.code == 404 || isBlockedHtml(firstRes.text)) return
        val firstHtml = firstRes.text
        val firstDoc = firstRes.document

        var nextHref: String? = null
        val vdLink = firstDoc.selectFirst("div.vd > center > a[href]")
        if (vdLink != null) {
            nextHref = vdLink.attr("href").trim()
        }
        if (nextHref.isNullOrBlank()) {
            for (a in firstDoc.select("a[href]")) {
                val txt = a.text().trim()
                val href = a.attr("href").trim()
                if (txt.contains("Generate Direct Download", true) ||
                    href.contains("hubcloud.php", true) ||
                    href.contains("gamerxyt.com", true) ||
                    (url.contains("/box/", true) && href.contains("?t="))
                ) {
                    nextHref = href
                    break
                }
            }
        }
        val nextUrl = (
            nextHref
                ?: varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
                ?: doubleAtobRegex.find(firstHtml)?.groupValues?.getOrNull(1)?.let { enc ->
                    decodeBase64Safe(enc)?.let { decodeBase64Safe(it) }
                }
            )?.let { resolveHref(it, pageBase) }

        if (nextUrl.isNullOrBlank()) return

        val step2Base = extractBaseUrl(nextUrl)
        val step2Res = app.get(nextUrl, referer = url, timeout = 15)
        if (step2Res.code == 403 || step2Res.code == 404 || isBlockedHtml(step2Res.text)) return
        val doc = step2Res.document

        val header = doc.select("div.card-header, h5.card-title, h1, h4").firstOrNull()?.text()?.trim().orEmpty()
        val fileMeta = if (header.isNotBlank()) header else firstDoc.title()
        val size = doc.select("i#size").text().trim()
        val quality = parseQuality(fileMeta)
        val metaTag = extractTags(fileMeta)
        val sizeSuffix = if (size.isNotBlank()) " [$size]" else ""

        val buttons = doc.select("a.btn[href], h2 a[href], div.downloads-btns-div a[href]")
            .distinctBy { it.attr("href").trim() }

        for (btn in buttons) {
            val text = btn.text().trim()
            val rawHref = btn.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:")) continue
            val link = resolveHref(rawHref, step2Base)
            val linkLower = link.lowercase()

            if (linkLower.contains("/tg/") || linkLower.contains("t.me/") ||
                linkLower.contains("winexch") || linkLower.contains("tinyurl") ||
                isArchiveUrl(link)
            ) continue

            when {
                text.contains("FSLv2", true) -> {
                    if (emitted.add(dedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "HubCloud$metaTag [FSLv2]$sizeSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("FSL", true) -> {
                    if (emitted.add(dedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "HubCloud$metaTag [FSL]$sizeSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Watch Online", true) && linkLower.contains("play4u/index.html?u=") -> {
                    val encoded = link.substringAfter("?u=").substringBefore("&")
                    val decoded = decodeBase64Safe(encoded)
                    if (!decoded.isNullOrBlank() && decoded.startsWith("http") &&
                        !isArchiveUrl(decoded) && emitted.add(dedupeKey(decoded))
                    ) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "HubCloud$metaTag [Direct]$sizeSuffix",
                                url = decoded,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("PixelServer", true) || linkLower.contains("pixeldrain.") -> {
                    val valid = resolveValidPixeldrainUrl(link)
                    if (!valid.isNullOrBlank() && emitted.add(dedupeKey(valid))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "HubCloud$metaTag [PixelDrain]$sizeSuffix",
                                url = valid,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Gofile", true) || linkLower.contains("gofile.io") -> {
                    try {
                        loadExtractor(link, nextUrl, subtitleCallback, callback)
                    } catch (_: Throwable) {
                    }
                }
                text.contains("10Gbps", true) || text.contains("Download File", true) ||
                    linkLower.contains("r2.cloudflarestorage.com") -> {
                    if (emitted.add(dedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "HubCloud$metaTag [Fast Cloud]$sizeSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
            }
        }
    }

    private suspend fun resolveGDFlix(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val base = extractBaseUrl(url)
        val res = app.get(url, referer = "$base/", timeout = 15)
        if (res.code == 403 || res.code == 404 || res.text.contains("<title>just a moment", true)) return
        val doc = res.document
        val header = doc.select("ul.list-group li").firstOrNull()?.text()?.trim().orEmpty()
        val quality = parseQuality(header)
        val metaTag = extractTags(header)

        for (a in doc.select("a.btn[href], div.text-center a[href]")) {
            val txt = a.text().trim()
            val rawHref = a.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:")) continue
            val link = resolveHref(rawHref, base)
            val linkLower = link.lowercase()

            if (isArchiveUrl(link) || linkLower.contains("/login") || linkLower.contains("t.me/")) continue

            when {
                linkLower.contains("pixeldrain.") -> {
                    val valid = resolveValidPixeldrainUrl(link)
                    if (!valid.isNullOrBlank() && emitted.add(dedupeKey(valid))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "GDFlix$metaTag [PixelDrain]",
                                url = valid,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                (txt.contains("Instant", true) || txt.contains("Fast Cloud", true) ||
                    linkLower.contains("r2.cloudflarestorage.com") || linkLower.contains("workers.dev")) &&
                    !linkLower.contains("drivebot") && !linkLower.contains("goflix") -> {
                    if (emitted.add(dedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "GDFlix$metaTag [Direct]",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                linkLower.contains("gofile.io") -> {
                    try {
                        loadExtractor(link, url, subtitleCallback, callback)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private suspend fun resolveHubDrive(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val base = extractBaseUrl(url)
        val res = app.get(url, referer = "$base/", timeout = 15)
        if (res.code == 403 || res.code == 404 || isBlockedHtml(res.text)) return
        val doc = res.document
        val targets = doc.select("a[href*=hubcloud], a[href*=gdflix], a.btn[href]")
            .map { resolveHref(it.attr("href"), base) }
            .filter { href ->
                href.startsWith("http") &&
                    !href.contains("/tg/", true) &&
                    !href.contains("t.me/", true) &&
                    !href.contains("/login", true) &&
                    (href.contains("hubcloud.", true) || href.contains("gdflix.", true))
            }
            .distinct()

        targets.amap { target ->
            try {
                if (target.contains("hubcloud.", true)) {
                    resolveHubCloud(target, subtitleCallback, callback, emitted)
                } else if (target.contains("gdflix.", true)) {
                    resolveGDFlix(target, subtitleCallback, callback, emitted)
                }
            } catch (_: Throwable) {
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val url = data.trim()
        if (!url.startsWith("http")) return false
        ensureBlocklistLoaded()
        if (isHostDisabled(url)) return false
        val lower = url.lowercase()
        val emitted = Collections.synchronizedSet(mutableSetOf<String>())
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val collector: (ExtractorLink) -> Unit = { collected.add(it) }

        when {
            lower.contains("hubdrive.") -> resolveHubDrive(url, subtitleCallback, collector, emitted)
            lower.contains("hubcloud.") -> resolveHubCloud(url, subtitleCallback, collector, emitted)
            lower.contains("gdflix.") || lower.contains("gdlink.") -> resolveGDFlix(url, subtitleCallback, collector, emitted)
            lower.contains("fastdl.") -> resolveFastDl(url, collector, emitted)
            lower.contains("pixeldrain.") -> {
                val valid = resolveValidPixeldrainUrl(url)
                if (!valid.isNullOrBlank() && emitted.add(dedupeKey(valid))) {
                    collector.invoke(
                        newExtractorLink(
                            source = name,
                            name = "PixelDrain${extractTags(url)} [Direct]",
                            url = valid,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = parseQuality(url)
                        }
                    )
                }
            }
            lower.contains("gofile.io") -> {
                try {
                    loadExtractor(url, null, subtitleCallback, collector)
                } catch (_: Throwable) {
                }
            }
            else -> {
                val path = lower.substringBefore("?")
                if (path.endsWith(".mkv") || path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".m3u8")) {
                    if (emitted.add(dedupeKey(url))) {
                        val isHls = path.endsWith(".m3u8")
                        collector.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Direct Stream${extractTags(url)}",
                                url = url,
                                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.quality = parseQuality(url)
                            }
                        )
                    }
                } else {
                    try {
                        loadExtractor(url, null, subtitleCallback, collector)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        collected.sortedWith(compareBy({ streamPriority(it) }, { -it.quality }))
            .forEach { callback.invoke(it) }
        return collected.isNotEmpty()
    }
}
