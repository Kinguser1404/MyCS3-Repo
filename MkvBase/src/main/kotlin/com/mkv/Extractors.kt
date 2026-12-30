package com.mkv

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI
import java.util.Collections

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

private fun extractHost(url: String): String {
    return try {
        URI(url).host?.lowercase().orEmpty()
    } catch (_: Throwable) {
        ""
    }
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

private fun extractStreamTags(fileName: String): String {
    val parts = mutableListOf<String>()
    when {
        fileName.contains("2160p", true) || fileName.contains("4K", true) -> parts.add("4K")
        Regex("""\bHQ[.\s_-]*1080p\b""", RegexOption.IGNORE_CASE).containsMatchIn(fileName) -> parts.add("HQ 1080p")
        fileName.contains("1080p", true) -> parts.add("1080p")
        fileName.contains("720p", true) -> parts.add("720p")
        fileName.contains("480p", true) -> parts.add("480p")
    }
    when {
        fileName.contains("MULTi", true) -> parts.add("MULTi")
        fileName.contains("TAM", true) || fileName.contains("Tamil", true) -> parts.add("TAM")
        fileName.contains("DUAL", true) -> parts.add("DUAL")
        fileName.contains("TEL", true) || fileName.contains("Telugu", true) -> parts.add("TEL")
        fileName.contains("MAL", true) || fileName.contains("Malayalam", true) -> parts.add("MAL")
        fileName.contains("KAN", true) || fileName.contains("Kannada", true) -> parts.add("KAN")
        fileName.contains("Hindi", true) || fileName.contains("HIN", true) -> parts.add("HIN")
    }
    MkvBaseLogic.extractEpisodeTagLabel(fileName)?.let { parts.add(it) }
    return if (parts.isNotEmpty()) " [${parts.joinToString(" ")}]" else ""
}

private fun isActualArchiveUrl(url: String): Boolean {
    val path = url.substringBefore("?").lowercase()
    return path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
}

private fun isDirectVideoUrl(url: String): Boolean {
    val lower = url.substringBefore("?").lowercase()
    return lower.contains("workers.dev") ||
        lower.contains("r2.dev") ||
        lower.endsWith(".mkv") ||
        lower.endsWith(".mp4") ||
        lower.endsWith(".m3u8")
}

private fun urlDedupeKey(url: String): String {
    return url.substringBefore("?").lowercase().trimEnd('/')
}

private fun resolveHref(raw: String, base: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return when {
        trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("/") -> "${extractBaseUrl(base)}$trimmed"
        else -> "${extractBaseUrl(base)}/$trimmed"
    }
}

private fun isIgnoredLink(rawHref: String): Boolean {
    val lower = rawHref.trim().lowercase()
    return lower.isEmpty() ||
        lower.startsWith("#") ||
        lower.startsWith("javascript:") ||
        lower.contains("/login") ||
        lower.contains("filesgram") ||
        lower.contains("t.me/") ||
        lower.contains("/tg/") ||
        lower.contains("telegram") ||
        lower.contains("winexch") ||
        lower.contains("tinyurl") ||
        lower.contains("filebee.") ||
        lower.contains("vegadrive.") ||
        lower.contains("drivehub.") ||
        lower.contains("vcloud.my")
}

private suspend fun resolveValidPixeldrainUrl(rawUrl: String): String? {
    val clean = rawUrl.trim()
    if (!clean.contains("/u/", ignoreCase = true)) {
        return clean.takeIf { it.startsWith("http", true) }
    }
    val base = extractBaseUrl(clean)
    val id = clean.substringAfter("/u/").substringBefore("?").substringBefore("/").trim()
    if (id.isEmpty()) return null
    return try {
        val infoRes = app.get("$base/api/file/$id/info", timeout = 4)
        if (infoRes.code == 404 || infoRes.text.contains("not_found", true)) {
            null
        } else {
            "$base/api/file/$id?download"
        }
    } catch (_: Throwable) {
        // Fallback to direct download endpoint if info probe times out on slow networks
        null
    }
}

private val internalHubDrive = HubDrive()
private val internalHubCloud = HubCloud()
private val internalGDFlix = GDFlix()

/**
 * Dispatches directly to our updated extractors first so outdated built-in
 * CloudStream extractors with matching domains cannot shadow these fixes.
 */
suspend fun resolveMkvMirror(
    url: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
    targetSeason: Int? = null,
    targetEpisode: Int? = null
): Boolean {
    val clean = url.trim()
    if (clean.isEmpty() || isIgnoredLink(clean)) return false
    val lower = clean.lowercase()
    val beforeCount = java.util.concurrent.atomic.AtomicBoolean(false)
    val trackingCallback: (ExtractorLink) -> Unit = { link ->
        beforeCount.set(true)
        callback.invoke(link)
    }

    return try {
        when {
            lower.contains("hubdrive.") -> {
                internalHubDrive.getForEpisode(clean, referer, subtitleCallback, trackingCallback, targetSeason, targetEpisode)
                beforeCount.get()
            }
            lower.contains("hubcloud.") || lower.contains("vcloud.") -> {
                internalHubCloud.getForEpisode(clean, referer, subtitleCallback, trackingCallback, targetSeason, targetEpisode)
                beforeCount.get()
            }
            lower.contains("gdflix.") || lower.contains("gdlink.") -> {
                internalGDFlix.getForEpisode(clean, referer, subtitleCallback, trackingCallback, targetSeason, targetEpisode)
                beforeCount.get()
            }
            isDirectVideoUrl(clean) && !isActualArchiveUrl(clean) -> {
                if (targetSeason != null && targetEpisode != null) {
                    val decodedName = try { java.net.URLDecoder.decode(clean.substringAfterLast("/").substringBefore("?"), "UTF-8") } catch (_: Throwable) { clean }
                    if (MkvBaseLogic.matchEpisodeTag(decodedName, targetSeason, targetEpisode) == MkvBaseLogic.EpisodeMatch.MISMATCH) {
                        return false
                    }
                }
                trackingCallback.invoke(
                    newExtractorLink(
                        source = "MkvBase",
                        name = "MkvBase${extractStreamTags(clean)} [Direct]",
                        url = clean,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer.orEmpty()
                        this.quality = parseQuality(clean)
                    }
                )
                true
            }
            else -> loadExtractor(clean, referer, subtitleCallback, trackingCallback) || beforeCount.get()
        }
    } catch (_: Throwable) {
        beforeCount.get()
    }
}

open class HubDrive : ExtractorApi() {
    override val name: String = "HubDrive"
    override val mainUrl: String = "https://hubdrive.*"
    override val requiresReferer: Boolean = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        getForEpisode(url, referer, subtitleCallback, callback, null, null)
    }

    suspend fun getForEpisode(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        targetSeason: Int?,
        targetEpisode: Int?
    ) {
        val base = extractBaseUrl(url)
        val res = try {
            app.get(url, referer = referer ?: "$base/")
        } catch (_: Throwable) {
            return
        }
        val resolvedBase = extractBaseUrl(res.url.ifBlank { url })
        val doc = res.document
        val targets = doc.select("a[href*=hubcloud], a[href*=vcloud], a[href*=gdflix], a.btn[href]")
            .map { resolveHref(it.attr("href"), resolvedBase) }
            .filter { href ->
                href.startsWith("http", true) &&
                    !isIgnoredLink(href) &&
                    (href.contains("hubcloud", true) ||
                        href.contains("vcloud", true) ||
                        href.contains("gdflix", true) ||
                        href.contains("gdlink", true))
            }
            .distinct()

        for (target in targets) {
            try {
                resolveMkvMirror(target, res.url.ifBlank { url }, subtitleCallback, callback, targetSeason, targetEpisode)
            } catch (_: Throwable) {
            }
        }
    }
}

open class HubCloud : ExtractorApi() {
    override val name: String = "HubCloud"
    override val mainUrl: String = "https://hubcloud.*"
    override val requiresReferer: Boolean = false

    private val varUrlRegex = Regex("""var\s+url\s*=\s*['"]([^'"]+)['"]""")
    private val doubleAtobRegex = Regex(
        """var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]\s*\)\s*\)"""
    )
    private val pxlRegex = Regex("""var\s+pxl\s*=\s*["']([^"']+)["']""")
    private val packJsonRegex = Regex("""const\s+packData\s*=\s*JSON\.parse\s*\(\s*`([\s\S]*?)`\s*\)""")

    private fun extractDoubleAtob(html: String): String? {
        val encoded = doubleAtobRegex.find(html)?.groupValues?.getOrNull(1) ?: return null
        return try {
            base64Decode(base64Decode(encoded))
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun resolveFinalRedirect(url: String): String? {
        return try {
            val res = app.get(url, allowRedirects = false)
            res.headers["location"]?.takeIf { it.isNotBlank() } ?: res.url.takeIf { it != url }
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        getForEpisode(url, referer, subtitleCallback, callback, null, null)
    }

    suspend fun getForEpisode(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        targetSeason: Int?,
        targetEpisode: Int?
    ) {
        val visited = Collections.synchronizedSet(mutableSetOf<String>())
        extractRecursive(url, referer, subtitleCallback, callback, visited, depth = 0, targetSeason, targetEpisode, fromPack = false)
    }

    private suspend fun extractRecursive(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        visited: MutableSet<String>,
        depth: Int,
        targetSeason: Int?,
        targetEpisode: Int?,
        fromPack: Boolean
    ) {
        if (depth > 3 || !visited.add(urlDedupeKey(url))) return
        val pageBase = extractBaseUrl(url)

        if (url.contains("/video/packs/", ignoreCase = true)) {
            val packRes = try {
                app.get(url, referer = referer ?: "$pageBase/")
            } catch (_: Throwable) {
                return
            }
            val resolvedBase = extractBaseUrl(packRes.url.ifBlank { url })
            val jsonRaw = packJsonRegex.find(packRes.text)?.groupValues?.getOrNull(1) ?: return
            val files = try {
                JSONObject(jsonRaw).optJSONArray("files")
            } catch (_: Throwable) {
                null
            } ?: return

            val candidates = mutableListOf<Pair<String, MkvBaseLogic.EpisodeMatch>>()
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val shareId = f.optString("share_id").trim()
                if (shareId.isEmpty()) continue
                val entryName = listOf("name", "title", "filename", "file_name", "label")
                    .map { f.optString(it).trim() }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
                val match = if (targetSeason != null && targetEpisode != null) {
                    MkvBaseLogic.matchEpisodeTag(entryName, targetSeason, targetEpisode)
                } else {
                    MkvBaseLogic.EpisodeMatch.MATCH
                }
                if (match != MkvBaseLogic.EpisodeMatch.MISMATCH) {
                    candidates.add("$resolvedBase/video/$shareId" to match)
                }
            }

            // Prefer entries whose pack metadata explicitly matches the target episode
            val matchedOnly = candidates.filter { it.second == MkvBaseLogic.EpisodeMatch.MATCH }
            val toFetch = if (targetSeason != null && targetEpisode != null && matchedOnly.isNotEmpty()) {
                matchedOnly
            } else {
                candidates
            }

            for ((entryUrl, _) in toFetch) {
                try {
                    extractRecursive(
                        entryUrl,
                        packRes.url.ifBlank { url },
                        subtitleCallback,
                        callback,
                        visited,
                        depth + 1,
                        targetSeason,
                        targetEpisode,
                        fromPack = true
                    )
                } catch (_: Throwable) {
                }
            }
            return
        }

        val firstRes = try {
            app.get(url, referer = referer ?: "$pageBase/")
        } catch (_: Throwable) {
            return
        }
        val firstFinalUrl = firstRes.url.ifBlank { url }
        val firstBase = extractBaseUrl(firstFinalUrl)
        val firstHtml = firstRes.text
        val firstDoc = firstRes.document

        var boxHref: String? = null
        if (firstFinalUrl.contains("/box/", ignoreCase = true) || url.contains("/box/", ignoreCase = true)) {
            for (a in firstDoc.select("a[href]")) {
                val txt = a.text().trim()
                val href = a.attr("href").trim()
                if (txt.contains("Generate Direct Download", true) || href.contains("?t=")) {
                    boxHref = href
                    break
                }
            }
        }

        val nextUrl = when {
            boxHref != null -> boxHref
            firstFinalUrl.contains("/video/", ignoreCase = true) -> {
                firstDoc.selectFirst("div.vd > center > a")?.attr("href")?.trim()
                    ?: varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
            }
            firstFinalUrl.contains("vcloud", ignoreCase = true) || url.contains("vcloud", ignoreCase = true) -> {
                extractDoubleAtob(firstHtml)
                    ?: varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
                    ?: firstDoc.selectFirst("div.vd > center > a")?.attr("href")?.trim()
            }
            else -> {
                varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
                    ?: extractDoubleAtob(firstHtml)
                    ?: firstDoc.selectFirst("div.vd > center > a")?.attr("href")?.trim()
            }
        }?.let { resolveHref(it, firstBase) }

        val step2Url: String
        val step2Doc: org.jsoup.nodes.Document
        if (!nextUrl.isNullOrBlank() && !isIgnoredLink(nextUrl)) {
            val step2Res = try {
                app.get(nextUrl, referer = firstFinalUrl)
            } catch (_: Throwable) {
                return
            }
            step2Url = step2Res.url.ifBlank { nextUrl }
            step2Doc = step2Res.document
        } else {
            // Fallback: scan the first page directly when no intermediate redirect URL exists
            step2Url = firstFinalUrl
            step2Doc = firstDoc
        }

        val step2Base = extractBaseUrl(step2Url)
        val step2Host = extractHost(step2Url)
        val header = step2Doc.select("div.card-header").text().trim()
        if (targetSeason != null && targetEpisode != null && header.isNotBlank()) {
            val headerMatch = MkvBaseLogic.matchEpisodeTag(header, targetSeason, targetEpisode)
            if (headerMatch == MkvBaseLogic.EpisodeMatch.MISMATCH ||
                (fromPack && headerMatch == MkvBaseLogic.EpisodeMatch.UNKNOWN)
            ) {
                return
            }
        }
        val size = step2Doc.select("i#size").text().trim()
        val quality = parseQuality(header)
        val metaTag = extractStreamTags(header)
        val labelSuffix = if (size.isNotBlank()) " [$size]" else ""

        val buttons = step2Doc.select(
            "h2 a.btn, div.downloads-btns-div a.btn, a.btn[href], a[href*=workers.dev], a[href*=r2.dev], a[href*=pixeldrain], a[href*=gofile]"
        ).distinctBy { it.attr("href").trim() }

        val emitted = mutableSetOf<String>()

        for (btn in buttons) {
            val text = btn.text().trim()
            val rawHref = btn.attr("href").trim()
            if (isIgnoredLink(rawHref)) continue
            val link = resolveHref(rawHref, step2Base)
            if (!link.startsWith("http", true)) continue
            val linkHost = extractHost(link)

            when {
                text.contains("FSLv2", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [FSLv2]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("FSL Server", true) || text.contains("FSL", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [FSL]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Mega Server", true) || text.contains("Download File", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Direct]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("pixeldra", true) || link.contains("pixeldra", true) -> {
                    val pxl = pxlRegex.find(firstHtml)?.groupValues?.getOrNull(1) ?: link
                    val finalPxl = resolveValidPixeldrainUrl(pxl) ?: continue
                    if (emitted.add(urlDedupeKey(finalPxl))) {
                        val zipTag = if (isActualArchiveUrl(header)) " (ZIP)" else ""
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Pixeldrain$zipTag]$labelSuffix",
                                url = finalPxl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Server : 10Gbps", true) || text.contains("10Gbps", true) -> {
                    val resolved = resolveFinalRedirect(link) ?: link
                    val finalUrl = if (resolved.contains("link=")) resolved.substringAfter("link=") else resolved
                    if (finalUrl.startsWith("http", true) && emitted.add(urlDedupeKey(finalUrl))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [10Gbps]$labelSuffix",
                                url = finalUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Buzz Server", true) -> {
                    try {
                        val buzzDoc = app.get(link, referer = step2Url).document
                        val dlHref = buzzDoc.selectFirst(".download-btn")?.attr("href")?.trim()
                        if (!dlHref.isNullOrBlank()) {
                            val absDl = resolveHref(dlHref, extractBaseUrl(link))
                            if (emitted.add(urlDedupeKey(absDl))) {
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "MkvBase$metaTag [Buzz]$labelSuffix",
                                        url = absDl,
                                        type = ExtractorLinkType.VIDEO
                                    ) {
                                        this.quality = quality
                                    }
                                )
                            }
                        } else {
                            loadExtractor(link, step2Url, subtitleCallback, callback)
                        }
                    } catch (_: Throwable) {
                        try {
                            loadExtractor(link, step2Url, subtitleCallback, callback)
                        } catch (_: Throwable) {
                        }
                    }
                }
                text.contains("Watch Online", true) && link.contains("play4u/index.html?u=", true) -> {
                    val enc = link.substringAfter("?u=").substringBefore("&")
                    var padded = enc.trim().replace('-', '+').replace('_', '/')
                    val rem = padded.length % 4
                    if (rem != 0) padded += "=".repeat(4 - rem)
                    val decoded = try {
                        base64Decode(padded)
                    } catch (_: Throwable) {
                        null
                    }
                    if (!decoded.isNullOrBlank() && decoded.startsWith("http", true) &&
                        !isActualArchiveUrl(decoded) && emitted.add(urlDedupeKey(decoded))
                    ) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Play4u Direct]$labelSuffix",
                                url = decoded,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Gofile", true) || link.contains("gofile", true) -> {
                    try {
                        loadExtractor(link, step2Url, subtitleCallback, callback)
                    } catch (_: Throwable) {
                    }
                }
                isDirectVideoUrl(link) && !isActualArchiveUrl(link) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Direct]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = step2Url
                                this.quality = quality
                            }
                        )
                    }
                }
                linkHost.isNotEmpty() && linkHost != step2Host && !link.contains("hubcloud.", true) && !link.contains("vcloud.", true) -> {
                    if (link.contains("gdflix.", true) || link.contains("gdlink.", true)) {
                        try {
                            resolveMkvMirror(link, step2Url, subtitleCallback, callback, targetSeason, targetEpisode)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
    }
}

class HubCloudMov : HubCloud() {
    override val name: String = "HubCloud MOV"
    override val mainUrl: String = "https://hubcloud.mov"
}

class HubCloudPw : HubCloud() {
    override val name: String = "HubCloud PW"
    override val mainUrl: String = "https://hubcloud.pw"
}

class VCloud : HubCloud() {
    override val name: String = "VCloud"
    override val mainUrl: String = "https://vcloud.*"
}

class VCloudZip : HubCloud() {
    override val name: String = "VCloud Zip"
    override val mainUrl: String = "https://vcloud.zip"
}

open class GDFlix : ExtractorApi() {
    override val name: String = "GDFlix"
    override val mainUrl: String = "https://gdflix.*"
    override val requiresReferer: Boolean = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        getForEpisode(url, referer, subtitleCallback, callback, null, null)
    }

    suspend fun getForEpisode(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        targetSeason: Int?,
        targetEpisode: Int?
    ) {
        val visited = Collections.synchronizedSet(mutableSetOf<String>())
        extractRecursive(url, referer, subtitleCallback, callback, visited, depth = 0, targetSeason, targetEpisode, fromPack = false)
    }

    private suspend fun extractRecursive(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        visited: MutableSet<String>,
        depth: Int,
        targetSeason: Int?,
        targetEpisode: Int?,
        fromPack: Boolean
    ) {
        if (depth > 3 || !visited.add(urlDedupeKey(url))) return
        val initialBase = extractBaseUrl(url)
        val res = try {
            app.get(url, referer = referer ?: "$initialBase/")
        } catch (_: Throwable) {
            return
        }
        // Use resolved URL after 302 redirects (e.g. gdflix.dev/gdflix.vip -> new12.gdflix.io)
        val resolvedUrl = res.url.ifBlank { url }
        val baseUrl = extractBaseUrl(resolvedUrl)
        val resolvedHost = extractHost(resolvedUrl)
        val doc = res.document

        if (resolvedUrl.contains("/pack/", ignoreCase = true) || url.contains("/pack/", ignoreCase = true)) {
            val candidates = mutableListOf<Pair<String, MkvBaseLogic.EpisodeMatch>>()
            val seen = mutableSetOf<String>()
            for (el in doc.select("a[href*=/file/]")) {
                val href = el.attr("href").trim()
                if (href.isEmpty() || isIgnoredLink(href)) continue
                val absUrl = resolveHref(href, baseUrl)
                if (!seen.add(urlDedupeKey(absUrl))) continue

                val labelText = el.text().trim()
                    .ifBlank { el.parent()?.text()?.trim().orEmpty() }
                val rowText = el.closest("li, tr, div.list-group-item")?.text()?.trim().orEmpty()
                val match = if (targetSeason != null && targetEpisode != null) {
                    val m1 = MkvBaseLogic.matchEpisodeTag(labelText, targetSeason, targetEpisode)
                    if (m1 != MkvBaseLogic.EpisodeMatch.UNKNOWN) m1
                    else MkvBaseLogic.matchEpisodeTag(rowText, targetSeason, targetEpisode)
                } else {
                    MkvBaseLogic.EpisodeMatch.MATCH
                }
                if (match != MkvBaseLogic.EpisodeMatch.MISMATCH) {
                    candidates.add(absUrl to match)
                }
            }

            // Prefer entries whose pack row explicitly matches the target episode
            val matchedOnly = candidates.filter { it.second == MkvBaseLogic.EpisodeMatch.MATCH }
            val toFetch = if (targetSeason != null && targetEpisode != null && matchedOnly.isNotEmpty()) {
                matchedOnly
            } else {
                candidates
            }

            for ((fileUrl, _) in toFetch) {
                try {
                    extractRecursive(
                        fileUrl,
                        resolvedUrl,
                        subtitleCallback,
                        callback,
                        visited,
                        depth + 1,
                        targetSeason,
                        targetEpisode,
                        fromPack = true
                    )
                } catch (_: Throwable) {
                }
            }
            return
        }

        val fileName = doc.select("ul > li.list-group-item:contains(Name)")
            .text()
            .substringAfter("Name :", "")
            .trim()
        if (targetSeason != null && targetEpisode != null && fileName.isNotBlank()) {
            val fileMatch = MkvBaseLogic.matchEpisodeTag(fileName, targetSeason, targetEpisode)
            if (fileMatch == MkvBaseLogic.EpisodeMatch.MISMATCH ||
                (fromPack && fileMatch == MkvBaseLogic.EpisodeMatch.UNKNOWN)
            ) {
                return
            }
        }
        val fileSize = doc.select("ul > li.list-group-item:contains(Size)")
            .text()
            .substringAfter("Size :", "")
            .substringBefore("|")
            .trim()

        val quality = parseQuality(fileName)
        val metaTag = extractStreamTags(fileName)
        val sizeLabel = if (fileSize.isNotBlank()) " [$fileSize]" else ""
        val emitted = mutableSetOf<String>()

        val anchors = doc.select(
            "div.text-center a[href], div.card-body a[href], a.btn[href], a[href*=pixeldrain], a[href*=gofile], a[href*=workers.dev], a[href*=r2.dev]"
        ).distinctBy { it.attr("href").trim() }

        for (anchor in anchors) {
            val text = anchor.text().trim()
            val rawHref = anchor.attr("href").trim()
            if (isIgnoredLink(rawHref)) continue

            val link = resolveHref(rawHref, baseUrl)
            if (!link.startsWith("http", true)) continue
            val linkHost = extractHost(link)

            when {
                text.contains("FSL Server", true) || text.contains("FSL V2", true) || text.contains("FSL", true) -> {
                    val tag = if (text.contains("V2", true)) "[FSL V2]" else "[FSL Server]"
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag $tag$sizeLabel",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("FAST CLOUD", true) || link.contains("/cloud/", true) || link.contains("/cflare/", true) -> {
                    try {
                        val cloudDoc = app.get(link, referer = resolvedUrl).document
                        val dlButtons = cloudDoc.select("a.btn-success[href], div.text-center a.btn[href]")
                        for (dl in dlButtons) {
                            val dlHref = resolveHref(dl.attr("href").trim(), extractBaseUrl(link))
                            val dlText = dl.text().trim()
                            if (!dlHref.startsWith("http", true) || isIgnoredLink(dlHref)) continue
                            if (emitted.add(urlDedupeKey(dlHref))) {
                                val zipTag = if (isActualArchiveUrl(dlHref)) " (ZIP)" else ""
                                val btnTag = if (dlText.contains("Quick", true)) "[Quick Cloud$zipTag]" else "[FAST CLOUD$zipTag]"
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "MkvBase$metaTag $btnTag$sizeLabel",
                                        url = dlHref,
                                        type = ExtractorLinkType.VIDEO
                                    ) {
                                        this.quality = quality
                                    }
                                )
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                text.contains("CLOUD DOWNLOAD", true) || text.contains("Cloud Resume", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        val zipTag = if (isActualArchiveUrl(link)) " (ZIP)" else ""
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Cloud$zipTag]$sizeLabel",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Pixeldrain", true) || link.contains("pixeldrain", true) -> {
                    val pdUrl = resolveValidPixeldrainUrl(link) ?: continue
                    if (emitted.add(urlDedupeKey(pdUrl))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Pixeldrain]$sizeLabel",
                                url = pdUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Instant Download", true) -> {
                    try {
                        val instantRes = app.get(link, referer = resolvedUrl, allowRedirects = false)
                        val loc = instantRes.headers["location"]?.takeIf { it.isNotBlank() }
                        val finalUrl = when {
                            loc != null && loc.contains("url=") -> loc.substringAfter("url=")
                            loc != null -> loc
                            else -> null
                        }
                        if (!finalUrl.isNullOrBlank() && finalUrl.startsWith("http", true) && emitted.add(urlDedupeKey(finalUrl))) {
                            callback.invoke(
                                newExtractorLink(
                                    source = name,
                                    name = "MkvBase$metaTag [Instant DL]$sizeLabel",
                                    url = finalUrl,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.quality = quality
                                }
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }
                text.contains("GoFile", true) && !link.contains("/realtime/", true) -> {
                    try {
                        val gfDoc = app.get(link, referer = resolvedUrl).document
                        for (gf in gfDoc.select(".row .row a[href], a[href*=gofile]")) {
                            val gfHref = resolveHref(gf.attr("href").trim(), extractBaseUrl(link))
                            if (gfHref.contains("gofile", true)) {
                                loadExtractor(gfHref, link, subtitleCallback, callback)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                isDirectVideoUrl(link) && !isActualArchiveUrl(link) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "MkvBase$metaTag [Direct]$sizeLabel",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = resolvedUrl
                                this.quality = quality
                            }
                        )
                    }
                }
                linkHost.isNotEmpty() && linkHost != resolvedHost && !link.contains("gdflix.", true) && !link.contains("gdlink.", true) -> {
                    if (link.contains("hubcloud.", true) || link.contains("vcloud.", true) || link.contains("hubdrive.", true)) {
                        try {
                            resolveMkvMirror(link, resolvedUrl, subtitleCallback, callback, targetSeason, targetEpisode)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
    }
}

class GDFlixDev : GDFlix() {
    override val name: String = "GDFlix Dev"
    override val mainUrl: String = "https://gdflix.dev"
}

class GDFlixVip : GDFlix() {
    override val name: String = "GDFlix Vip"
    override val mainUrl: String = "https://gdflix.vip"
}

class GDFlixIo : GDFlix() {
    override val name: String = "GDFlix IO"
    override val mainUrl: String = "https://new12.gdflix.io"
}

class GDFlixWildcard : GDFlix() {
    override val mainUrl: String = "https://*.gdflix.*"
}

class GDLink : GDFlix() {
    override val mainUrl: String = "https://gdlink.*"
}
