package com.movies4u

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.amap
import java.net.URI

private val reurlRegex = Regex("""var\s+reurl\s*=\s*['"]([^'"]+)['"]""")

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

private fun extractStreamTags(text: String): String {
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
        lower.contains("tamil") || Regex("""\btam\b""").containsMatchIn(lower) -> {
            if (lower.contains("multi") || lower.contains("telugu") || lower.contains("hindi")) parts.add("TAM+") else parts.add("TAM")
        }
        lower.contains("multi") -> parts.add("MULTi")
        lower.contains("dual") -> parts.add("DUAL")
        lower.contains("telugu") || Regex("""\btel\b""").containsMatchIn(lower) -> parts.add("TEL")
        lower.contains("malayalam") || Regex("""\bmal\b""").containsMatchIn(lower) -> parts.add("MAL")
        lower.contains("kannada") || Regex("""\bkan\b""").containsMatchIn(lower) -> parts.add("KAN")
        lower.contains("korean") || Regex("""\bkor\b""").containsMatchIn(lower) -> parts.add("KOR")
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

private val internalHubDrive = M4uHubDrive()
private val internalHubCloud = M4uHubCloud()
private val internalGDFlix = M4uGDFlix()

suspend fun resolveMovies4uMirror(
    url: String,
    labelHint: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
    emitted: MutableSet<String>
) {
    val lower = url.lowercase()
    if (lower.contains("t.me/") || lower.contains("/tg/") || lower.contains("telegram")) return
    if (lower.contains("winexch") || lower.contains("tinyurl") || lower.contains("filebee.") || lower.contains("vegadrive.")) return

    when {
        lower.contains("fastdl.") -> {
            val base = extractBaseUrl(url)
            val res = app.get(url, referer = referer ?: "$base/", timeout = 12)
            if (res.code == 403 || res.code == 404 || isBlockedOrChallengeHtml(res.text)) return
            val reurl = reurlRegex.find(res.text)?.groupValues?.getOrNull(1)?.trim() ?: return
            val direct = if (reurl.contains("link=")) reurl.substringAfter("link=") else reurl
            if (direct.startsWith("http") && !isArchiveUrl(direct) && emitted.add(urlDedupeKey(direct))) {
                val tag = extractStreamTags(labelHint)
                callback.invoke(
                    newExtractorLink(
                        source = "Movies4u",
                        name = "Movies4u$tag [FastDL]",
                        url = direct,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = parseQuality(labelHint)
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
                        source = "Movies4u",
                        name = "Movies4u$tag [PixelDrain]",
                        url = valid,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = parseQuality(labelHint)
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

private class M4uHubDrive : ExtractorApi() {
    override val name: String = "Movies4u"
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
        val res = app.get(url, referer = referer ?: "$base/")
        if (res.code == 403 || isBlockedOrChallengeHtml(res.text)) return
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
                resolveMovies4uMirror(target, labelHint, url, subtitleCallback, callback, emitted)
            } catch (_: Throwable) {
            }
        }
    }
}

private class M4uHubCloud : ExtractorApi() {
    override val name: String = "Movies4u"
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
        val firstRes = app.get(url, referer = referer ?: "$pageBase/")
        if (firstRes.code == 403 || firstRes.code == 404 || isBlockedOrChallengeHtml(firstRes.text)) return
        val firstHtml = firstRes.text
        val firstDoc = firstRes.document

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
            )?.let { resolveHref(it, pageBase) }

        if (nextUrl.isNullOrBlank()) return

        val step2Base = extractBaseUrl(nextUrl)
        val step2Res = app.get(nextUrl, referer = url)
        if (step2Res.code == 403 || step2Res.code == 404 || isBlockedOrChallengeHtml(step2Res.text)) return
        val doc = step2Res.document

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
                isArchiveUrl(link)
            ) continue

            when {
                text.contains("FSLv2", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [FSLv2]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("FSL", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [FSL]$labelSuffix",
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
                        !isArchiveUrl(decoded) && emitted.add(urlDedupeKey(decoded))
                    ) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [Direct]$labelSuffix",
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
                    if (!valid.isNullOrBlank() && emitted.add(urlDedupeKey(valid))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [PixelDrain]$labelSuffix",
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
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [Fast Cloud]$labelSuffix",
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
}

private class M4uGDFlix : ExtractorApi() {
    override val name: String = "Movies4u"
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

    suspend fun resolve(
        url: String,
        labelHint: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ) {
        val base = extractBaseUrl(url)
        val res = app.get(url, referer = referer ?: "$base/")
        if (res.code == 403 || res.code == 404 || res.text.contains("<title>just a moment", true)) return
        val doc = res.document
        val header = doc.select("ul.list-group li").firstOrNull()?.text()?.trim().orEmpty()
        val combinedMeta = "$labelHint $header"
        val quality = parseQuality(combinedMeta)
        val metaTag = extractStreamTags(combinedMeta)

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
                    if (!valid.isNullOrBlank() && emitted.add(urlDedupeKey(valid))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [GDFlix PixelDrain]",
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
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Movies4u$metaTag [GDFlix Direct]",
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
}
