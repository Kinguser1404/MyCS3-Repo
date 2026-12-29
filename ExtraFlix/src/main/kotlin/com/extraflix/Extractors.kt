package com.extraflix

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URI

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
    return if (parts.isNotEmpty()) " [${parts.joinToString(" ")}]" else ""
}

private fun isActualZipUrl(url: String): Boolean {
    val path = url.substringBefore("?").lowercase()
    return path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
}

private fun urlDedupeKey(url: String): String {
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

private val internalHubDrive = HubDrive()
private val internalHubCloud = HubCloud()
private val internalGDFlix = GDFlix()

suspend fun resolveExtraFlixMirror(
    url: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val lower = url.lowercase()
    when {
        lower.contains("hubdrive.") -> internalHubDrive.getUrl(url, referer, subtitleCallback, callback)
        lower.contains("hubcloud.") || lower.contains("vcloud.") ->
            internalHubCloud.getUrl(url, referer, subtitleCallback, callback)
        lower.contains("gdflix.") || lower.contains("gdlink.") || lower.contains("lncd-gdflix.pages.dev") ->
            internalGDFlix.getUrl(url, referer, subtitleCallback, callback)
        else -> loadExtractor(url, referer, subtitleCallback, callback)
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
        val base = extractBaseUrl(url)
        val doc = app.get(url, referer = referer ?: "$base/").document
        val targets = doc.select("a[href*=hubcloud], a[href*=vcloud], a[href*=gdflix], a.btn[href]")
            .map { resolveHref(it.attr("href"), base) }
            .filter { href ->
                href.startsWith("http") &&
                    !href.contains("/tg/", true) &&
                    !href.contains("t.me/", true) &&
                    !href.contains("/login", true) &&
                    (href.contains("hubcloud", true) || href.contains("vcloud", true) || href.contains("gdflix", true))
            }
            .distinct()

        for (target in targets) {
            try {
                resolveExtraFlixMirror(target, url, subtitleCallback, callback)
            } catch (_: Throwable) {
            }
        }
    }
}

class HubDriveBlog : HubDrive() {
    override val name: String = "HubDrive Blog"
    override val mainUrl: String = "https://hubdrive.blog"
}

open class HubCloud : ExtractorApi() {
    override val name: String = "Hub-Cloud"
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
        val pageBase = extractBaseUrl(url)

        if (url.contains("/video/packs/", ignoreCase = true)) {
            val packHtml = app.get(url, referer = referer ?: "$pageBase/").text
            val jsonRaw = packJsonRegex.find(packHtml)?.groupValues?.getOrNull(1) ?: return
            val files = try {
                JSONObject(jsonRaw).optJSONArray("files")
            } catch (_: Throwable) {
                null
            } ?: return

            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val shareId = f.optString("share_id").trim()
                if (shareId.isEmpty()) continue
                try {
                    getUrl("$pageBase/video/$shareId", url, subtitleCallback, callback)
                } catch (_: Throwable) {
                }
            }
            return
        }

        val firstRes = app.get(url, referer = referer ?: "$pageBase/")
        val firstHtml = firstRes.text
        val firstDoc = firstRes.document

        var boxHref: String? = null
        if (url.contains("/box/", ignoreCase = true)) {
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
            url.contains("/video/", ignoreCase = true) -> {
                firstDoc.selectFirst("div.vd > center > a")?.attr("href")?.trim()
                    ?: varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
            }
            url.contains("vcloud", ignoreCase = true) -> {
                extractDoubleAtob(firstHtml)
                    ?: varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
                    ?: firstDoc.selectFirst("div.vd > center > a")?.attr("href")?.trim()
            }
            else -> {
                varUrlRegex.find(firstHtml)?.groupValues?.getOrNull(1)
                    ?: extractDoubleAtob(firstHtml)
                    ?: firstDoc.selectFirst("div.vd > center > a")?.attr("href")?.trim()
            }
        }?.let { resolveHref(it, pageBase) }

        if (nextUrl.isNullOrBlank()) return

        val step2Base = extractBaseUrl(nextUrl)
        val doc = app.get(nextUrl, referer = url).document
        val header = doc.select("div.card-header").text().trim()
        val size = doc.select("i#size").text().trim()
        val quality = parseQuality(header)
        val metaTag = extractStreamTags(header)
        val labelSuffix = if (size.isNotBlank()) " [$size]" else ""

        val buttons = doc.select("h2 a.btn, div.downloads-btns-div a.btn, a.btn[href]")
            .distinctBy { it.attr("href").trim() }

        val emitted = mutableSetOf<String>()

        for (btn in buttons) {
            val text = btn.text().trim()
            val rawHref = btn.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:")) continue
            val link = resolveHref(rawHref, step2Base)

            when {
                text.contains("FSLv2", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [FSLv2]$labelSuffix",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("FSL Server", true) -> {
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [FSL]$labelSuffix",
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
                                name = "ExtraFlix$metaTag [Direct]$labelSuffix",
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
                        val zipTag = if (isActualZipUrl(header)) " (ZIP)" else ""
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [Pixeldrain$zipTag]$labelSuffix",
                                url = finalPxl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Server : 10Gbps", true) -> {
                    val resolved = resolveFinalRedirect(link) ?: link
                    val finalUrl = if (resolved.contains("link=")) resolved.substringAfter("link=") else resolved
                    if (finalUrl.startsWith("http") && emitted.add(urlDedupeKey(finalUrl))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [10Gbps]$labelSuffix",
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
                        val buzzDoc = app.get(link, referer = nextUrl).document
                        val dlHref = buzzDoc.selectFirst(".download-btn")?.attr("href")?.trim()
                        if (!dlHref.isNullOrBlank()) {
                            val absDl = resolveHref(dlHref, extractBaseUrl(link))
                            if (emitted.add(urlDedupeKey(absDl))) {
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "ExtraFlix$metaTag [Buzz]$labelSuffix",
                                        url = absDl,
                                        type = ExtractorLinkType.VIDEO
                                    ) {
                                        this.quality = quality
                                    }
                                )
                            }
                        } else {
                            loadExtractor(link, nextUrl, subtitleCallback, callback)
                        }
                    } catch (_: Throwable) {
                        loadExtractor(link, nextUrl, subtitleCallback, callback)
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
                    if (!decoded.isNullOrBlank() && decoded.startsWith("http") &&
                        !isActualZipUrl(decoded) && emitted.add(urlDedupeKey(decoded))
                    ) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [Play4u Direct]$labelSuffix",
                                url = decoded,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Gofile", true) || link.contains("gofile", true) -> {
                    loadExtractor(link, nextUrl, subtitleCallback, callback)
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
    override val name: String = "V-Cloud"
    override val mainUrl: String = "https://vcloud.*"
}

class VCloudZip : HubCloud() {
    override val name: String = "V-Cloud Zip"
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
        val baseUrl = extractBaseUrl(url)
        val doc = app.get(url, referer = referer ?: "$baseUrl/").document

        if (url.contains("/pack/", ignoreCase = true)) {
            val fileLinks = doc.select("a[href*=/file/]").mapNotNull { a ->
                resolveHref(a.attr("href"), baseUrl).takeIf { it.startsWith("http") }
            }.distinct()
            for (fileUrl in fileLinks) {
                try {
                    getUrl(fileUrl, url, subtitleCallback, callback)
                } catch (_: Throwable) {
                }
            }
            return
        }

        val fileName = doc.select("ul > li.list-group-item:contains(Name)")
            .text()
            .substringAfter("Name :", "")
            .trim()
        val fileSize = doc.select("ul > li.list-group-item:contains(Size)")
            .text()
            .substringAfter("Size :", "")
            .substringBefore("|")
            .trim()

        val quality = parseQuality(fileName)
        val metaTag = extractStreamTags(fileName)
        val sizeLabel = if (fileSize.isNotBlank()) " [$fileSize]" else ""
        val emitted = mutableSetOf<String>()

        val anchors = doc.select("div.text-center a[href], div.card-body a[href]")
            .distinctBy { it.attr("href").trim() }

        for (anchor in anchors) {
            val text = anchor.text().trim()
            val rawHref = anchor.attr("href").trim()
            if (rawHref.isEmpty() ||
                rawHref.startsWith("#") ||
                rawHref.contains("/login", true) ||
                rawHref.contains("filesgram", true) ||
                rawHref.contains("t.me/", true)
            ) continue

            val link = resolveHref(rawHref, baseUrl)

            when {
                text.contains("FSL Server", true) || text.contains("FSL V2", true) -> {
                    val tag = if (text.contains("V2", true)) "[FSL V2]" else "[FSL Server]"
                    if (emitted.add(urlDedupeKey(link))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag $tag$sizeLabel",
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
                        val cloudDoc = app.get(link, referer = url).document
                        val dlButtons = cloudDoc.select("a.btn-success[href], div.text-center a.btn[href]")
                        for (dl in dlButtons) {
                            val dlHref = dl.attr("href").trim()
                            val dlText = dl.text().trim()
                            if (!dlHref.startsWith("http") || dlHref.contains("/login", true)) continue
                            if (emitted.add(urlDedupeKey(dlHref))) {
                                val zipTag = if (isActualZipUrl(dlHref)) " (ZIP)" else ""
                                val btnTag = when {
                                    dlText.contains("Quick", true) -> "[Quick Cloud$zipTag]"
                                    else -> "[FAST CLOUD$zipTag]"
                                }
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "ExtraFlix$metaTag $btnTag$sizeLabel",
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
                        val zipTag = if (isActualZipUrl(link)) " (ZIP)" else ""
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [Cloud$zipTag]$sizeLabel",
                                url = link,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                            }
                        )
                    }
                }
                text.contains("Pixeldrain", true) || link.contains("pixeldrain", true) -> {
                    val pdUrl = if (link.contains("/u/")) {
                        val id = link.substringAfter("/u/").substringBefore("?")
                        "${extractBaseUrl(link)}/api/file/$id?download"
                    } else {
                        link
                    }
                    if (emitted.add(urlDedupeKey(pdUrl))) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "ExtraFlix$metaTag [Pixeldrain]$sizeLabel",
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
                        val res = app.get(link, referer = url, allowRedirects = false)
                        val loc = res.headers["location"]?.takeIf { it.isNotBlank() }
                        val finalUrl = when {
                            loc != null && loc.contains("url=") -> loc.substringAfter("url=")
                            loc != null -> loc
                            else -> null
                        }
                        if (!finalUrl.isNullOrBlank() && finalUrl.startsWith("http") && emitted.add(urlDedupeKey(finalUrl))) {
                            callback.invoke(
                                newExtractorLink(
                                    source = name,
                                    name = "ExtraFlix$metaTag [Instant DL]$sizeLabel",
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
                        val gfDoc = app.get(link, referer = url).document
                        for (gf in gfDoc.select(".row .row a[href]")) {
                            val gfHref = gf.attr("href").trim()
                            if (gfHref.contains("gofile", true)) {
                                loadExtractor(gfHref, link, subtitleCallback, callback)
                            }
                        }
                    } catch (_: Throwable) {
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

class GDFlixApp : GDFlix() {
    override val mainUrl: String = "https://new.gdflix.*"
}

class GdFlix1 : GDFlix() {
    override val mainUrl: String = "https://new1.gdflix.*"
}

class GdFlix2 : GDFlix() {
    override val mainUrl: String = "https://*.gdflix.*"
}

class GDFlixNet : GDFlix() {
    override val mainUrl: String = "https://new15.gdflix.*"
}

class GDLink : GDFlix() {
    override val mainUrl: String = "https://gdlink.*"
}

class LncdGDFlix : GDFlix() {
    override val name: String = "GDFlix LNCD"
    override val mainUrl: String = "https://lncd-gdflix.pages.dev"
}
