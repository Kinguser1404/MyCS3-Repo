package com.tenbitclub

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import java.net.URI

private const val PLAYER_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

private val PLAYER_HEADERS = mapOf("User-Agent" to PLAYER_UA)
private val HTML_HEADERS = mapOf(
    "User-Agent" to PLAYER_UA,
    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    "Accept-Language" to "en-US,en;q=0.9"
)
private val GDFLIX_FALLBACK_HOSTS = listOf("new12.gdflix.io", "gdflix.dev", "gdflix.dad")
private val reurlRegex = Regex("""var\s+reurl\s*=\s*['"]([^'"]+)['"]""")
private val sizeRegex = Regex("""\b(\d+(?:\.\d+)?\s*(?:GB|MB|GiB|MiB))\b""", RegexOption.IGNORE_CASE)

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

private fun replaceHost(url: String, newHost: String): String? {
    return try {
        val uri = URI(url)
        val scheme = uri.scheme ?: "https"
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        "$scheme://$newHost$path$query"
    } catch (_: Throwable) {
        null
    }
}

private fun sanitizeUrl(raw: String): String {
    return raw.trim()
        .replace("&amp;", "&")
        .replace(" ", "%20")
}

private fun resolveHref(raw: String, base: String): String {
    val trimmed = sanitizeUrl(raw)
    if (trimmed.isEmpty()) return ""
    return when {
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("/") -> "$base$trimmed"
        else -> "$base/$trimmed"
    }
}

private fun parseQuality(text: String): Int {
    return when {
        text.contains("2160p", true) || text.contains("4K", true) -> Qualities.P2160.value
        text.contains("1440p", true) -> Qualities.P1440.value
        text.contains("1080p", true) -> Qualities.P1080.value
        text.contains("720p", true) -> Qualities.P720.value
        text.contains("480p", true) -> Qualities.P480.value
        text.contains("360p", true) -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }
}

private fun extractStreamTags(text: String): String {
    val parts = mutableListOf<String>()
    when {
        text.contains("2160p", true) || text.contains("4K", true) -> parts.add("4K")
        text.contains("1440p", true) -> parts.add("1440p")
        Regex("""\bHQ[.\s_-]*1080p\b|\b1080p\s*HQ\b""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> parts.add("HQ 1080p")
        text.contains("1080p", true) -> parts.add("1080p")
        text.contains("720p", true) -> parts.add("720p")
        text.contains("480p", true) -> parts.add("480p")
    }
    val lower = text.lowercase()
    if (lower.contains("hdr") || lower.contains("dolby vision") || Regex("""\bdv\b""").containsMatchIn(lower)) {
        parts.add("HDR")
    }
    if (lower.contains("ds4k")) {
        parts.add("DS4K")
    }
    if (lower.contains("hevc") || lower.contains("h265") || lower.contains("h.265") || lower.contains("x265") || lower.contains("10bit")) {
        parts.add("HEVC")
    }
    when {
        lower.contains("tamil") || Regex("""\btam\b""").containsMatchIn(lower) -> {
            if (lower.contains("multi") || lower.contains("telugu") || lower.contains("hindi")) parts.add("TAM+") else parts.add("TAM")
        }
        lower.contains("multi") -> parts.add("MULTi")
        lower.contains("dual") -> parts.add("DUAL")
        lower.contains("telugu") || Regex("""\btel\b""").containsMatchIn(lower) -> parts.add("TEL")
        lower.contains("malayalam") || Regex("""\bmal\b""").containsMatchIn(lower) -> parts.add("MAL")
        lower.contains("kannada") || Regex("""\bkan\b""").containsMatchIn(lower) -> parts.add("KAN")
        lower.contains("korean") || Regex("""\bkor\b""").containsMatchIn(lower) -> parts.add("KOR")
        lower.contains("japanese") || Regex("""\bjpn\b""").containsMatchIn(lower) -> parts.add("JPN")
        lower.contains("hindi") || Regex("""\bhin\b""").containsMatchIn(lower) -> parts.add("HIN")
    }
    return if (parts.isNotEmpty()) " [${parts.joinToString(" ")}]" else ""
}

private fun isArchiveUrl(url: String): Boolean {
    val path = url.substringBefore("?").lowercase()
    return path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
}

private fun urlDedupeKey(url: String): String {
    return url.substringBefore("?").lowercase()
}

private fun isBlockedOrChallengeHtml(html: String): Boolean {
    val lower = html.lowercase()
    return lower.contains("<title>just a moment") ||
        lower.contains("cf-turnstile") ||
        lower.contains("challenges.cloudflare.com/turnstile")
}

/**
 * Strict HEAD check for HubCloud R2 / FSL links (currently returning HTTP 401 globally).
 * Returns false on 401/403/404/410/5xx or network error so dead FSL links don't sit at #1.
 */
private suspend fun isHubCloudR2Live(url: String): Boolean {
    val clean = sanitizeUrl(url)
    if (!clean.startsWith("http")) return false
    return try {
        val res = app.head(clean, headers = PLAYER_HEADERS, timeout = 4)
        res.code in 200..299 || res.code in 301..308 || res.code == 405
    } catch (_: Throwable) {
        false
    }
}

/**
 * Permissive HEAD check for GDFlix direct streams (R2 .r2.dev, indexserver.shop, workers.dev).
 * Only drops the link on an explicit dead HTTP status (401/403/404/410/5xx); if HEAD times out
 * or fails on mobile networks / OkHttp quirks, keeps the link so ExoPlayer can try playing it.
 */
private suspend fun isDirectLinkNotDead(url: String): Boolean {
    val clean = sanitizeUrl(url)
    if (!clean.startsWith("http")) return false
    return try {
        val res = app.head(clean, headers = PLAYER_HEADERS, timeout = 5)
        res.code !in setOf(401, 403, 404, 410) && res.code < 500
    } catch (_: Throwable) {
        true
    }
}

private suspend fun resolveValidPixeldrainUrl(rawUrl: String): String? {
    val clean = sanitizeUrl(rawUrl)
    if (!clean.contains("/u/", ignoreCase = true)) return clean
    val origBase = extractBaseUrl(clean)
    val id = clean.substringAfter("/u/").substringBefore("?").substringBefore("/").trim()
    if (id.isEmpty()) return null

    val bases = listOf(origBase, "https://pixeldrain.com", "https://pixeldrain.dev").distinct()
    for (base in bases) {
        try {
            val infoRes = app.get("$base/api/file/$id/info", headers = PLAYER_HEADERS, timeout = 5)
            if (infoRes.code == 404 || infoRes.text.contains("not_found", true)) return null
            if (infoRes.code in 200..299) {
                return "$base/api/file/$id?download"
            }
        } catch (_: Throwable) {
        }
    }
    return null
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

private val internalHubDrive = TbHubDrive()
private val internalHubCloud = TbHubCloud()
private val internalGDFlix = TbGDFlix()

suspend fun resolveTenBitClubMirror(
    url: String,
    labelHint: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
    emitted: MutableSet<String>
) {
    if (TenBitClub.isHostDisabled(url)) return
    val lower = url.lowercase()

    when {
        lower.contains("fastdl.") -> {
            val base = extractBaseUrl(url)
            val res = app.get(url, referer = referer ?: "$base/", headers = HTML_HEADERS, timeout = 12)
            if (res.code == 403 || res.code == 404 || isBlockedOrChallengeHtml(res.text)) return
            val reurl = reurlRegex.find(res.text)?.groupValues?.getOrNull(1)?.trim() ?: return
            val direct = sanitizeUrl(if (reurl.contains("link=")) reurl.substringAfter("link=") else reurl)
            if (direct.startsWith("http") && !isArchiveUrl(direct) &&
                emitted.add(urlDedupeKey(direct)) && isDirectLinkNotDead(direct)
            ) {
                val tag = extractStreamTags(labelHint)
                callback.invoke(
                    newExtractorLink(
                        source = "10bit Club",
                        name = "10bit Club$tag [FastDL]",
                        url = direct,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = parseQuality(labelHint)
                        this.headers = PLAYER_HEADERS
                    }
                )
            }
        }
        lower.contains("hubdrive.") -> {
            internalHubDrive.resolve(url, labelHint, referer, subtitleCallback, callback, emitted)
        }
        lower.contains("hubcloud.") || lower.contains("vcloud.") -> {
            internalHubCloud.resolve(url, labelHint, referer, subtitleCallback, callback, emitted)
        }
        lower.contains("gdflix.") || lower.contains("gdlink.") -> {
            internalGDFlix.resolve(url, labelHint, referer, subtitleCallback, callback, emitted)
        }
        lower.contains("pixeldrain.") -> {
            val valid = resolveValidPixeldrainUrl(url) ?: return
            if (emitted.add(urlDedupeKey(valid))) {
                val tag = extractStreamTags(labelHint)
                callback.invoke(
                    newExtractorLink(
                        source = "10bit Club",
                        name = "10bit Club$tag [PixelDrain]",
                        url = valid,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = parseQuality(labelHint)
                        this.headers = PLAYER_HEADERS
                    }
                )
            }
        }
        lower.contains("gofile.io") -> {
            try {
                loadExtractor(url, referer, subtitleCallback, callback)
            } catch (_: Throwable) {
            }
        }
    }
}

private class TbHubDrive : ExtractorApi() {
    override val name: String = "10bit Club"
    override val mainUrl: String = "https://hubdrive.*"
    override val requiresReferer: Boolean = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        resolve(url, "", referer, subtitleCallback, callback, mutableSetOf())
    }

    suspend fun resolve(
        url: String,
        labelHint: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val base = extractBaseUrl(url)
        val res = app.get(url, referer = referer ?: "$base/", headers = HTML_HEADERS, timeout = 12)
        if (res.code == 403 || isBlockedOrChallengeHtml(res.text)) return
        val doc = Jsoup.parse(res.text, extractBaseUrl(res.url))
        val targets = doc.select("a[href*=hubcloud], a[href*=gdflix], a.btn[href]")
            .map { resolveHref(it.attr("href"), extractBaseUrl(res.url)) }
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
                resolveTenBitClubMirror(target, labelHint, url, subtitleCallback, callback, emitted)
            } catch (_: Throwable) {
            }
        }
    }
}

private class TbHubCloud : ExtractorApi() {
    override val name: String = "10bit Club"
    override val mainUrl: String = "https://hubcloud.*"
    override val requiresReferer: Boolean = false

    private val varUrlRegex = Regex("""var\s+url\s*=\s*['"]([^'"]+)['"]""")
    private val doubleAtobRegex = Regex(
        """var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]\s*\)\s*\)"""
    )

    private fun extractDoubleAtob(html: String): String? {
        val encoded = doubleAtobRegex.find(html)?.groupValues?.getOrNull(1) ?: return null
        val step1 = decodeBase64Safe(encoded) ?: return null
        return decodeBase64Safe(step1)
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        resolve(url, "", referer, subtitleCallback, callback, mutableSetOf())
    }

    suspend fun resolve(
        url: String,
        labelHint: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val pageBase = extractBaseUrl(url)
        val firstRes = app.get(url, referer = referer ?: "$pageBase/", headers = HTML_HEADERS, timeout = 15)
        if (firstRes.code == 403 || firstRes.code == 404 || isBlockedOrChallengeHtml(firstRes.text)) return
        val firstHtml = firstRes.text
        val firstDoc = Jsoup.parse(firstHtml, extractBaseUrl(firstRes.url))

        var generateHref: String? = null
        val vdLink = firstDoc.selectFirst("div.vd > center > a[href]")
        if (vdLink != null) {
            generateHref = vdLink.attr("href").trim()
        }
        if (generateHref.isNullOrBlank()) {
            for (a in firstDoc.select("a[href]")) {
                val txt = a.text().trim()
                val href = a.attr("href").trim()
                if (txt.contains("Generate Direct Download", true) ||
                    href.contains("hubcloud.php", true) ||
                    href.contains("gamerxyt.com", true) ||
                    (url.contains("/box/", true) && href.contains("?t="))
                ) {
                    generateHref = href
                    break
                }
            }
        }

        val nextUrl = (
            generateHref
                ?: varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
                ?: extractDoubleAtob(firstHtml)
            )?.let { resolveHref(it, extractBaseUrl(firstRes.url)) }

        if (nextUrl.isNullOrBlank()) return

        val step2Res = app.get(nextUrl, referer = url, headers = HTML_HEADERS, timeout = 15)
        if (step2Res.code == 403 || step2Res.code == 404 || isBlockedOrChallengeHtml(step2Res.text)) return
        val step2Base = extractBaseUrl(step2Res.url)
        val doc = Jsoup.parse(step2Res.text, step2Base)

        val header = doc.select("div.card-header, h5.card-title, h1, h4").firstOrNull()?.text()?.trim().orEmpty()
        val combinedMeta = "$labelHint $header"
        val size = doc.select("i#size").text().trim()
        val quality = parseQuality(combinedMeta)
        val metaTag = extractStreamTags(combinedMeta)
        val labelSuffix = if (size.isNotBlank()) " [$size]" else ""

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
                linkLower.contains("fuckingfast.") || linkLower.contains("/drive/zd/") ||
                isArchiveUrl(link)
            ) continue

            when {
                text.contains("FSLv2", true) || text.contains("FSL V2", true) -> {
                    if (emitted.add(urlDedupeKey(link)) && isHubCloudR2Live(link)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [FSLv2]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                text.contains("FSL", true) -> {
                    if (emitted.add(urlDedupeKey(link)) && isHubCloudR2Live(link)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [FSL]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                text.contains("Watch Online", true) && linkLower.contains("play4u/index.html?u=") -> {
                    val encoded = link.substringAfter("?u=").substringBefore("&")
                    val decoded = decodeBase64Safe(encoded)?.let { sanitizeUrl(it) }
                    if (!decoded.isNullOrBlank() && decoded.startsWith("http") &&
                        !isArchiveUrl(decoded) && emitted.add(urlDedupeKey(decoded)) &&
                        isHubCloudR2Live(decoded)
                    ) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [Direct]$labelSuffix",
                                url = decoded,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                text.contains("PixelServer", true) || linkLower.contains("pixeldrain.") -> {
                    val valid = resolveValidPixeldrainUrl(link)
                    if (!valid.isNullOrBlank() && emitted.add(urlDedupeKey(valid))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [PixelDrain]$labelSuffix",
                                url = valid,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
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
                    if (emitted.add(urlDedupeKey(link)) && isHubCloudR2Live(link)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [Fast Cloud]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
            }
        }
    }
}

private class TbGDFlix : ExtractorApi() {
    override val name: String = "10bit Club"
    override val mainUrl: String = "https://gdflix.*"
    override val requiresReferer: Boolean = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        resolve(url, "", referer, subtitleCallback, callback, mutableSetOf())
    }

    private suspend fun fetchGdFlixPage(url: String, referer: String?): Pair<String, String>? {
        val candidates = mutableListOf(url)
        for (host in GDFLIX_FALLBACK_HOSTS) {
            val alt = replaceHost(url, host)
            if (alt != null && alt !in candidates) candidates.add(alt)
        }
        for (cand in candidates) {
            try {
                val base = extractBaseUrl(cand)
                val res = app.get(cand, referer = referer ?: "$base/", headers = HTML_HEADERS, timeout = 12)
                if (res.code in 200..299 && !isBlockedOrChallengeHtml(res.text) && res.text.contains("href", true)) {
                    return res.url to res.text
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    suspend fun resolve(
        url: String,
        labelHint: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val (finalUrl, html) = fetchGdFlixPage(url, referer) ?: return
        val actualBase = extractBaseUrl(finalUrl)
        val doc = Jsoup.parse(html, actualBase)

        val listItems = doc.select("ul.list-group li").map { it.text().trim() }
        val header = listItems.firstOrNull().orEmpty()
        val sizeText = listItems.firstOrNull { it.contains("size", true) }
            ?.let { sizeRegex.find(it)?.groupValues?.getOrNull(1) }
            ?.ifBlank { null }
            ?: sizeRegex.find(labelHint)?.groupValues?.getOrNull(1)
        val sizeSuffix = if (!sizeText.isNullOrBlank()) " [$sizeText]" else ""
        val combinedMeta = "$labelHint $header"
        val quality = parseQuality(combinedMeta)
        val metaTag = extractStreamTags(combinedMeta)

        for (a in doc.select("a[href]")) {
            val txt = a.text().trim()
            val rawHref = a.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:")) continue
            val link = resolveHref(rawHref, actualBase)
            val linkLower = link.lowercase()

            if (isArchiveUrl(link) || linkLower.contains("/login") || linkLower.contains("t.me/") ||
                linkLower.contains("filesgram.") || linkLower.contains("transfer.it") ||
                linkLower.contains("drivebot") || linkLower.contains("goflix.") ||
                linkLower.contains("fastcdn-dl.pages.dev")
            ) continue

            when {
                // GDFlix CLOUD DOWNLOAD [R2] (*.r2.dev direct seekable MKV)
                (txt.contains("CLOUD DOWNLOAD", true) || linkLower.contains(".r2.dev/")) &&
                    !linkLower.contains("/cloud/") -> {
                    if (emitted.add(urlDedupeKey(link)) && isDirectLinkNotDead(link)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [GDFlix R2]$sizeSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                // GDFlix DIRECT SERVER [MGT] (*.indexserver.shop direct seekable MKV)
                txt.contains("DIRECT SERVER", true) || linkLower.contains("indexserver.") -> {
                    if (emitted.add(urlDedupeKey(link)) && isDirectLinkNotDead(link)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [GDFlix Direct]$sizeSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                // GDFlix FAST CLOUD / QUICK DL (/cloud/ -> Cloud Resume Download on workers.dev)
                txt.contains("FAST CLOUD", true) || linkLower.contains("/cloud/") || linkLower.contains("/cflare/") -> {
                    try {
                        val cloudRes = app.get(link, referer = finalUrl, headers = HTML_HEADERS, timeout = 12)
                        if (cloudRes.code in 200..299 && !isBlockedOrChallengeHtml(cloudRes.text)) {
                            val cloudBase = extractBaseUrl(cloudRes.url)
                            val cloudDoc = Jsoup.parse(cloudRes.text, cloudBase)
                            val dlButtons = cloudDoc.select("a.btn-success[href], a[href*=workers.dev], div.text-center a.btn[href]")
                            for (dl in dlButtons) {
                                val dlHref = resolveHref(dl.attr("href"), cloudBase)
                                val dlText = dl.text().trim()
                                if (!dlHref.startsWith("http") || dlHref.contains("/login", true) ||
                                    dlHref.contains("t.me/", true) || isArchiveUrl(dlHref)
                                ) continue
                                if (emitted.add(urlDedupeKey(dlHref)) && isDirectLinkNotDead(dlHref)) {
                                    val btnTag = if (dlText.contains("Quick", true)) "[GDFlix Quick]" else "[GDFlix Cloud]"
                                    callback.invoke(
                                        newExtractorLink(
                                            source = name,
                                            name = "10bit Club$metaTag $btnTag$sizeSuffix",
                                            url = dlHref,
                                            type = ExtractorLinkType.VIDEO
                                        ) {
                                            this.quality = quality
                                            this.headers = PLAYER_HEADERS
                                        }
                                    )
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                linkLower.contains("pixeldrain.") -> {
                    val valid = resolveValidPixeldrainUrl(link)
                    if (!valid.isNullOrBlank() && emitted.add(urlDedupeKey(valid))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [PixelDrain]$sizeSuffix",
                                url = valid,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                txt.contains("Instant", true) || linkLower.contains("r2.cloudflarestorage.com") ||
                    linkLower.contains("workers.dev") -> {
                    val direct = if (txt.contains("Instant", true)) {
                        try {
                            val r = app.get(link, referer = finalUrl, headers = HTML_HEADERS, allowRedirects = false, timeout = 10)
                            val loc = r.headers["location"]?.takeIf { it.isNotBlank() }
                            sanitizeUrl(
                                when {
                                    loc != null && loc.contains("url=") -> loc.substringAfter("url=")
                                    loc != null && loc.startsWith("http") -> loc
                                    else -> link
                                }
                            )
                        } catch (_: Throwable) {
                            link
                        }
                    } else link
                    if (direct.startsWith("http") && !isArchiveUrl(direct) &&
                        emitted.add(urlDedupeKey(direct)) && isDirectLinkNotDead(direct)
                    ) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "10bit Club$metaTag [GDFlix Direct]$sizeSuffix",
                                url = direct,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.headers = PLAYER_HEADERS
                            }
                        )
                    }
                }
                linkLower.contains("gofile.io") -> {
                    try {
                        loadExtractor(link, finalUrl, subtitleCallback, callback)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }
}
