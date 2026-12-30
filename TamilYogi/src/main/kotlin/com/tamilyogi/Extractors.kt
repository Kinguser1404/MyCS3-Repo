package com.tamilyogi

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI

data class TyResolvedStream(
    val url: String,
    val label: String,
    val height: Int,
    val referer: String,
    val origin: String
)

private const val TY_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

private val resRegex = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
private val m3u8Regex = Regex("""https?://[^"'\s<>\\]+\.m3u8(?:\?[^"'\s<>\\]*)?""", RegexOption.IGNORE_CASE)
private val hls4Regex = Regex(""""hls4"\s*:\s*"([^"]+)"""")
private val hls2Regex = Regex(""""hls2"\s*:\s*"(https?://[^"]+)"""")
private val packerRegex = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]*?\}\('[\s\S]*?\.split\('\|'\)\)""")

private fun effectiveTyResolution(width: Int, height: Int): Int {
    // Handle CinemaScope / ultrawide streams (e.g. 1920x800 -> 1080p, 1280x536 -> 720p).
    return when {
        width >= 3500 || height >= 1800 -> 2160
        width >= 1700 || height >= 900 -> 1080
        width >= 1100 || height >= 600 -> 720
        width >= 700 || height >= 400 -> 480
        height > 0 -> height
        else -> 0
    }
}

private fun originOf(url: String): String {
    return try {
        val u = URI(url)
        if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else url
    } catch (_: Throwable) {
        url
    }
}

private suspend fun verifyHls(
    streamUrl: String,
    label: String,
    referer: String,
    origin: String
): TyResolvedStream? {
    val cleanUrl = streamUrl.trim().trimEnd('\\')
    if (TamilYogi.isHostDisabled(cleanUrl)) return null
    val headers = mapOf(
        "User-Agent" to TY_UA,
        "Referer" to referer,
        "Origin" to origin,
        "Accept" to "*/*"
    )
    return try {
        val res = app.get(cleanUrl, referer = referer, headers = headers, timeout = 7)
        if (res.code !in 200..299) return null
        val body = res.text
        if (!body.contains("#EXTM3U")) return null
        val maxH = resRegex.findAll(body)
            .mapNotNull {
                val w = it.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
                val h = it.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
                effectiveTyResolution(w, h).takeIf { r -> r > 0 }
            }
            .maxOrNull() ?: 0
        TyResolvedStream(cleanUrl, label, maxH, referer, origin)
    } catch (_: Throwable) {
        null
    }
}

fun heightToTyQuality(height: Int): Int {
    return when {
        height >= 1800 -> Qualities.P2160.value
        height >= 900 -> Qualities.P1080.value
        height >= 600 -> Qualities.P720.value
        height >= 400 -> Qualities.P480.value
        height > 0 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }
}

fun tyQualityTag(height: Int): String {
    return when {
        height >= 1800 -> "4K"
        height >= 900 -> "1080p"
        height >= 600 -> "720p HD"
        height >= 400 -> "480p"
        height > 0 -> "${height}p"
        else -> "Auto"
    }
}

private suspend fun resolveVidmoly(embedUrl: String, langTag: String, pageRef: String): List<TyResolvedStream> {
    val origin = originOf(embedUrl)
    val ref = "$origin/"
    val html = try {
        app.get(
            embedUrl,
            referer = pageRef,
            headers = mapOf("User-Agent" to TY_UA, "Accept" to "text/html,*/*"),
            timeout = 10
        ).text
    } catch (_: Throwable) {
        return emptyList()
    }
    val urls = m3u8Regex.findAll(html).map { it.value.replace("\\/", "/").trim() }.distinct().take(2).toList()
    return urls.amap { u -> verifyHls(u, "VidMoly$langTag", ref, origin) }.filterNotNull()
}

private suspend fun resolveVidHide(embedUrl: String, langTag: String, pageRef: String): List<TyResolvedStream> {
    val origin = originOf(embedUrl)
    val ref = "$origin/"
    val html = try {
        app.get(
            embedUrl,
            referer = pageRef,
            headers = mapOf("User-Agent" to TY_UA, "Accept" to "text/html,*/*"),
            timeout = 10
        ).text
    } catch (_: Throwable) {
        return emptyList()
    }
    val candidates = mutableListOf<String>()
    val packed = packerRegex.find(html)?.value
    val unpacked = if (packed != null) {
        try {
            JsUnpacker(packed).unpack()
        } catch (_: Throwable) {
            null
        }
    } else null

    val searchArea = unpacked ?: html
    val hls4 = hls4Regex.find(searchArea)?.groupValues?.getOrNull(1)?.trim()
    if (!hls4.isNullOrBlank()) {
        val abs = if (hls4.startsWith("http")) hls4 else "$origin$hls4"
        candidates.add(abs)
    }
    val hls2 = hls2Regex.find(searchArea)?.groupValues?.getOrNull(1)?.trim()
    if (!hls2.isNullOrBlank()) candidates.add(hls2)
    if (candidates.isEmpty()) {
        m3u8Regex.findAll(searchArea).forEach { candidates.add(it.value.replace("\\/", "/").trim()) }
    }
    return candidates.distinct().take(2).amap { u ->
        verifyHls(u, "VidHide$langTag", ref, origin)
    }.filterNotNull()
}

private suspend fun resolveVidara(
    embedUrl: String,
    langTag: String,
    subtitleCallback: (SubtitleFile) -> Unit
): List<TyResolvedStream> {
    val origin = originOf(embedUrl)
    val ref = "$origin/"
    val filecode = embedUrl.substringAfter("/e/").substringBefore("?").substringBefore("/").trim()
    if (filecode.isEmpty()) return emptyList()

    val payload = JSONObject()
        .put("filecode", filecode)
        .put("device", "mobile")
        .toString()

    val bodyText = try {
        val reqBody = payload.toRequestBody("application/json".toMediaType())
        val res = app.post(
            "$origin/api/stream",
            referer = embedUrl,
            headers = mapOf(
                "User-Agent" to TY_UA,
                "Origin" to origin,
                "Accept" to "application/json"
            ),
            requestBody = reqBody,
            timeout = 10
        )
        if (res.code !in 200..299) return emptyList()
        res.text
    } catch (_: Throwable) {
        return emptyList()
    }

    return try {
        val json = JSONObject(bodyText)
        val subs = json.optJSONArray("subtitles")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val sUrl = s.optString("url").ifBlank { s.optString("file") }.trim()
                val sLbl = s.optString("label").ifBlank { s.optString("language") }.trim().ifBlank { "Subtitle" }
                if (sUrl.startsWith("http")) subtitleCallback.invoke(newSubtitleFile(sLbl, sUrl))
            }
        }
        val streamUrl = json.optString("streaming_url").trim()
        if (!streamUrl.startsWith("http")) return emptyList()
        listOfNotNull(verifyHls(streamUrl, "Vidara$langTag", ref, origin))
    } catch (_: Throwable) {
        emptyList()
    }
}

suspend fun resolveTamilYogiServer(
    embedUrl: String,
    langName: String,
    pageRef: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    fallbackCallback: (ExtractorLink) -> Unit
): List<TyResolvedStream> {
    if (TamilYogi.isHostDisabled(embedUrl)) return emptyList()
    val lower = embedUrl.lowercase()
    val langTag = if (langName.isNotBlank()) " $langName" else ""

    return when {
        lower.contains("vidmoly.") -> resolveVidmoly(embedUrl, langTag, pageRef)
        lower.contains("morencius.") || lower.contains("vidhide") || lower.contains("dhtpre.") ->
            resolveVidHide(embedUrl, langTag, pageRef)
        lower.contains("vidara.") || lower.contains("ogbnequ.") ->
            resolveVidara(embedUrl, langTag, subtitleCallback)
        lower.contains("uqload.") -> {
            try {
                loadExtractor(embedUrl, pageRef, subtitleCallback, fallbackCallback)
            } catch (_: Throwable) {
            }
            emptyList()
        }
        else -> emptyList()
    }
}

suspend fun emitTyStream(
    sourceName: String,
    s: TyResolvedStream,
    callback: (ExtractorLink) -> Unit
) {
    val qTag = tyQualityTag(s.height)
    val linkHeaders = mapOf(
        "User-Agent" to TY_UA,
        "Referer" to s.referer,
        "Origin" to s.origin
    )
    callback.invoke(
        newExtractorLink(
            source = sourceName,
            name = "$sourceName [${s.label} - $qTag]",
            url = s.url,
            type = ExtractorLinkType.M3U8
        ) {
            this.quality = heightToTyQuality(s.height)
            this.headers = linkHeaders
            this.referer = s.referer
        }
    )
}
