package com.mkv

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

internal object MkvBaseLogic {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val CHALLENGE_COOKIE_KEYS = setOf("mkv_client_key", "mkv_challenge", "mkv_seq")

    @Volatile
    var disabledHosts: Set<String> = setOf(
        "filebee.",
        "vegadrive.",
        "vcloud.my",
        "drivehub.",
        "winexch",
        "tinyurl",
        "t.me/",
        "/tg/",
        "telegram"
    )

    private val BASE_TITLE_STRIP_REGEX = Regex(
        """(?i)(?<=\S)\s+(?:\(?((?:19|20)\d{2})\)?|\bS\d{1,2}(?:[\s._-]*E\d{1,3})?\b|\bSeason[\s._-]*\d+\b|\b(?:2160p|1080p|720p|480p|4K|UHD|WEB[-\s]?DL|WEBRip|BluRay|HDRip|HDTC|CAMRip|BD50|x264|x265|HEVC|10bit|DDP\d|AAC|Atmos)\b).*$"""
    )
    private val YEAR_IN_TITLE_REGEX = Regex("""(?<!^)(?:^|\s|\()((?:19|20)\d{2})(?:\)|\s|$)""")
    private val ANY_YEAR_REGEX = Regex("""\b((?:19|20)\d{2})\b""")
    private val PUNCT_REGEX = Regex("""[:'"’‘!?&.,()\[\]–—-]+""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun sanitizeTitle(raw: String): String {
        return MULTI_SPACE_REGEX.replace(PUNCT_REGEX.replace(raw, " "), " ").trim()
    }

    fun extractBaseTitle(raw: String): String {
        val spaced = raw.replace(Regex("[._]+"), " ").trim()
        val cleaned = BASE_TITLE_STRIP_REGEX.replace(spaced, "").trim()
        return cleaned.ifBlank { spaced }
    }

    fun extractYearFromTitle(raw: String): Int? {
        val spaced = raw.replace(Regex("[._]+"), " ").trim()
        val match = YEAR_IN_TITLE_REGEX.findAll(spaced).lastOrNull()
        val yearStr = match?.groupValues?.getOrNull(1)
        val parsed = yearStr?.toIntOrNull()
        return parsed?.takeIf { it in 1900..2099 }
    }

    fun matchesAllTitleWords(releaseTitle: String, cleanTitle: String): Boolean {
        val normalizedRelease = sanitizeTitle(releaseTitle).lowercase(Locale.ROOT)
        val tokens = sanitizeTitle(cleanTitle)
            .lowercase(Locale.ROOT)
            .split(" ")
            .filter { it.length > 1 || (it.length == 1 && it[0].isDigit()) }
        if (tokens.isEmpty()) return false
        return tokens.all { token ->
            Regex("""\b${Regex.escape(token)}\b""").containsMatchIn(normalizedRelease)
        }
    }

    fun isDisabledHost(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty() || !lower.startsWith("http")) return true
        return disabledHosts.any { it.isNotBlank() && lower.contains(it) }
    }

    fun filterMovieLinks(
        items: List<MkvBaseProvider.MkvLinkItem>,
        cleanTitle: String,
        year: Int?
    ): List<String> {
        val titleMatches = items.filter { item ->
            val rawTitle = item.title.orEmpty()
            val url = item.url.orEmpty()
            !isDisabledHost(url) && matchesAllTitleWords(rawTitle, cleanTitle)
        }
        if (titleMatches.isEmpty()) return emptyList()
        if (year == null) return titleMatches.mapNotNull { it.url?.trim() }.distinct()

        // First pass: exact year or no year tag present
        val exactOrUntagged = titleMatches.filter { item ->
            val raw = item.title.orEmpty()
            val yearsInTitle = ANY_YEAR_REGEX.findAll(raw).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            yearsInTitle.isEmpty() || year in yearsInTitle
        }
        if (exactOrUntagged.isNotEmpty()) {
            return exactOrUntagged.mapNotNull { it.url?.trim() }.distinct()
        }

        // Second pass: allow ±1 year release-date drift (festival vs theatrical)
        val nearYear = titleMatches.filter { item ->
            val raw = item.title.orEmpty()
            val yearsInTitle = ANY_YEAR_REGEX.findAll(raw).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            yearsInTitle.any { kotlin.math.abs(it - year) <= 1 }
        }
        return nearYear.mapNotNull { it.url?.trim() }.distinct()
    }

    private fun containsEpisodeInRangeOrList(releaseTitle: String, season: Int, episode: Int): Boolean {
        val rangeRegex = Regex(
            """(?i)\bs0?$season[\s._-]*e0?(\d{1,3})\s*(?:-|to)\s*e?0?(\d{1,3})\b"""
        )
        for (match in rangeRegex.findAll(releaseTitle)) {
            val start = match.groupValues[1].toIntOrNull() ?: continue
            val end = match.groupValues[2].toIntOrNull() ?: continue
            if (episode in start..end) return true
        }
        // Handle concatenated multi-episode tags like S01E01E02 or S01E01-E02-E03
        val multiBlockRegex = Regex("""(?i)\bs0?$season((?:[\s._&-]*e0?\d{1,3})+)""")
        val epNumRegex = Regex("""(?i)e0?(\d{1,3})""")
        for (block in multiBlockRegex.findAll(releaseTitle)) {
            val nums = epNumRegex.findAll(block.groupValues[1])
                .mapNotNull { it.groupValues[1].toIntOrNull() }
            if (nums.any { it == episode }) return true
        }
        return false
    }

    fun filterSeriesLinks(
        items: List<MkvBaseProvider.MkvLinkItem>,
        cleanTitle: String,
        season: Int,
        episode: Int
    ): List<String> {
        val sNum = season.toString()
        val eNum = episode.toString()
        val explicitSeasonEpRegex = Regex(
            """(?i)(?:\b${sNum}x0?$eNum\b|\bseason[\s._-]*0?$sNum[\s._-]*episode[\s._-]*0?$eNum\b)"""
        )
        val bareEpRegex = Regex("""(?i)\bep(?:isode)?[\s._-]*0?$eNum\b""")
        val anySeasonNumRegex = Regex("""(?i)\b(?:s|season[\s._-]*)0?(\d{1,2})(?=[\s._-]*e\d|\b)""")
        val seasonRegex = Regex("""(?i)\b(?:s0?$sNum|season[\s._-]*0?$sNum)\b""")
        val singleEpTagRegex = Regex("""(?i)(?:\bs0?$sNum[\s._-]*e\d{1,3}|\b${sNum}x\d{1,3}\b)""")

        val matched = items.filter { item ->
            val rawTitle = item.title.orEmpty()
            val url = item.url.orEmpty()
            if (isDisabledHost(url) || !matchesAllTitleWords(rawTitle, cleanTitle)) {
                return@filter false
            }
            val seasonsInTitle = anySeasonNumRegex.findAll(rawTitle)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .toSet()
            val hasConflictingSeason = seasonsInTitle.isNotEmpty() && season !in seasonsInTitle
            val isExactEpisode = explicitSeasonEpRegex.containsMatchIn(rawTitle) ||
                containsEpisodeInRangeOrList(rawTitle, season, episode) ||
                (!hasConflictingSeason && bareEpRegex.containsMatchIn(rawTitle))
            val isSeasonPack = seasonRegex.containsMatchIn(rawTitle) &&
                !singleEpTagRegex.containsMatchIn(rawTitle)
            isExactEpisode || isSeasonPack
        }
        return matched.mapNotNull { it.url?.trim() }.distinct()
    }

    fun safeUrlDecode(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrElse { value }.trim()
    }

    fun mergeCookies(target: MutableMap<String, String>, incoming: Map<String, String>) {
        for ((k, v) in incoming) {
            val cleanKey = k.trim()
            val cleanVal = v.trim()
            if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
                target[cleanKey] = cleanVal
            }
        }
    }

    fun clearChallengeCookies(target: MutableMap<String, String>) {
        for (key in CHALLENGE_COOKIE_KEYS) {
            target.remove(key)
        }
    }

    fun looksLikeHtml(body: String): Boolean {
        val trimmed = body.trimStart()
        return trimmed.startsWith("<") &&
            (trimmed.startsWith("<!", true) ||
                trimmed.startsWith("<html", true) ||
                trimmed.contains("cf-chl", true) ||
                trimmed.contains("just a moment", true))
    }

    fun encodeQueryXor(query: String, timestampMs: Long): String {
        val xorKey = (timestampMs and 0xFFL).toInt()
        val bytes = query.toByteArray(Charsets.UTF_8)
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val xored = (bytes[i].toInt() and 0xFF) xor xorKey
            out[i * 2] = HEX_CHARS[xored ushr 4]
            out[i * 2 + 1] = HEX_CHARS[xored and 0x0F]
        }
        return String(out)
    }

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun solvePow(challengeHash: String, difficulty: Int, qHex: String): Long {
        if (challengeHash.isBlank() || difficulty <= 0) return 0L
        val md = MessageDigest.getInstance("SHA-256")
        val qBytes = ":$qHex".toByteArray(Charsets.UTF_8)
        val prefixBytes = "$challengeHash:".toByteArray(Charsets.UTF_8)
        val innerHex = ByteArray(64)

        for (nonce in 0L..500_000L) {
            md.reset()
            md.update(prefixBytes)
            md.update(nonce.toString().toByteArray(Charsets.UTF_8))
            val innerDigest = md.digest()
            for (i in innerDigest.indices) {
                val v = innerDigest[i].toInt() and 0xFF
                innerHex[i * 2] = HEX_CHARS[v ushr 4].code.toByte()
                innerHex[i * 2 + 1] = HEX_CHARS[v and 0x0F].code.toByte()
            }

            md.reset()
            md.update(innerHex)
            md.update(qBytes)
            val outerDigest = md.digest()

            if (hasLeadingHexZeros(outerDigest, difficulty)) {
                return nonce
            }
        }
        return 0L
    }

    private fun hasLeadingHexZeros(digest: ByteArray, zeroHexChars: Int): Boolean {
        val fullZeroBytes = zeroHexChars / 2
        for (i in 0 until fullZeroBytes) {
            if (i >= digest.size || digest[i].toInt() != 0) return false
        }
        if (zeroHexChars % 2 == 1) {
            if (fullZeroBytes >= digest.size) return false
            if ((digest[fullZeroBytes].toInt() and 0xF0) != 0) return false
        }
        return true
    }

    fun hmacSha256Hex(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return bytesToHex(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }
}

class MkvBaseProvider : MainAPI() {
    override var mainUrl = FALLBACK_MAIN_URL
    override var name = "MkvBase"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val FALLBACK_MAIN_URL = "https://mkvbase.site"
        private const val DOMAINS_JSON_URL =
            "https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/domains.json"
        private const val CONFIG_TTL_MS = 5 * 60 * 1000L

        @Volatile
        private var lastConfigFetchMs = 0L

        @Volatile
        private var cachedMainUrl: String = FALLBACK_MAIN_URL
    }

    private val cinemetaUrl = "https://v3-cinemeta.strem.io"
    private val cfKiller = CloudflareKiller()
    private val sessionMutex = Mutex()
    private val sessionCookies = LinkedHashMap<String, String>()

    @Volatile
    private var lastChallengeFromBody: String = ""

    @Volatile
    private var lastDifficultyFromBody: Int? = null

    private data class CachedMatch(val response: SearchResponse?, val expiresAt: Long)

    private val cinemetaMatchCache = ConcurrentHashMap<String, CachedMatch>()
    private val cacheTtlMs = 5 * 60 * 1000L

    private suspend fun refreshRemoteConfig() {
        val now = System.currentTimeMillis()
        if (now - lastConfigFetchMs < CONFIG_TTL_MS) {
            mainUrl = cachedMainUrl
            return
        }
        lastConfigFetchMs = now
        try {
            val res = app.get(DOMAINS_JSON_URL, timeout = 8)
            val obj = JSONObject(res.text)
            val remoteUrl = obj.optString("mkvbase").trim().trimEnd('/')
            if (remoteUrl.startsWith("http://", true) || remoteUrl.startsWith("https://", true)) {
                cachedMainUrl = remoteUrl
                mainUrl = remoteUrl
            }
            val arr = obj.optJSONArray("disabledHosts")
            if (arr != null) {
                val parsed = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim().lowercase(Locale.ROOT)
                    if (item.isNotEmpty()) parsed.add(item)
                }
                if (parsed.isNotEmpty()) {
                    MkvBaseLogic.disabledHosts = parsed
                }
            }
        } catch (_: Throwable) {
            mainUrl = cachedMainUrl
        }
    }

    private fun xhrHeaders(): Map<String, String> = mapOf(
        "x-requested-with" to "XMLHttpRequest",
        "referer" to "$mainUrl/",
        "sec-fetch-site" to "same-origin",
        "sec-fetch-mode" to "cors",
        "sec-fetch-dest" to "empty",
        "accept" to "application/json, */*"
    )

    override val mainPage: List<MainPageData> = mainPageOf(
        "cinemeta_movies" to "Popular Movies",
        "cinemeta_series" to "Popular Series",
        "mkvbase_recent" to "MkvBase Recent Uploads"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        refreshRemoteConfig()

        val items = when (request.data) {
            "cinemeta_movies" -> fetchCinemetaCatalog("$cinemetaUrl/catalog/movie/top.json")
            "cinemeta_series" -> fetchCinemetaCatalog("$cinemetaUrl/catalog/series/top.json")
            "mkvbase_recent" -> {
                val recent = sessionMutex.withLock {
                    initSessionAndFetchRecent(forceReset = !hasValidSession())
                }
                val uniqueItems = recent.results
                    .orEmpty()
                    .filter { !it.url.isNullOrBlank() && !it.title.isNullOrBlank() && !MkvBaseLogic.isDisabledHost(it.url) }
                    .distinctBy { MkvBaseLogic.extractBaseTitle(it.title!!).lowercase(Locale.ROOT) }
                    .take(12)

                uniqueItems.amap { item ->
                    val rawTitle = item.title!!
                    val baseTitle = MkvBaseLogic.extractBaseTitle(rawTitle)
                    val year = MkvBaseLogic.extractYearFromTitle(rawTitle)
                    findBestCinemetaMatch(baseTitle, year) ?: item.toDirectSearchResponse()
                }.filterNotNull()
            }
            else -> emptyList()
        }

        return newHomePageResponse(listOf(HomePageList(request.name, items, false)), false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()
        refreshRemoteConfig()

        val encoded = URLEncoder.encode(cleanQuery, "UTF-8").replace("+", "%20")
        val catalogUrls = listOf(
            "$cinemetaUrl/catalog/movie/top/search=$encoded.json",
            "$cinemetaUrl/catalog/series/top/search=$encoded.json"
        )
        val cinemetaResults = catalogUrls.amap { fetchCinemetaCatalog(it) }.flatten()
        if (cinemetaResults.isNotEmpty()) {
            return cinemetaResults.distinctBy { it.url }
        }

        return queryMkvBaseApi(cleanQuery)
            .mapNotNull { it.toDirectSearchResponse() }
            .distinctBy { it.url }
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.optIntOrNull(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return when (val v = opt(key)) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun parseMkvLinksResponse(jsonText: String): MkvLinksResponse {
        val obj = JSONObject(jsonText)
        val arr = obj.optJSONArray("results")
        val items = mutableListOf<MkvLinkItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val itemObj = arr.optJSONObject(i) ?: continue
                items.add(
                    MkvLinkItem(
                        id = itemObj.optIntOrNull("id"),
                        title = itemObj.optStringOrNull("title"),
                        url = itemObj.optStringOrNull("url"),
                        createdAt = itemObj.optStringOrNull("created_at"),
                        status = itemObj.optStringOrNull("status")
                    )
                )
            }
        }
        return MkvLinksResponse(
            results = items,
            count = obj.optIntOrNull("count"),
            challenge = obj.optStringOrNull("challenge"),
            difficulty = obj.optIntOrNull("difficulty"),
            error = obj.optStringOrNull("error")
        )
    }

    private fun MkvLoadData.toJsonString(): String {
        val obj = JSONObject()
        obj.put("mode", mode)
        if (imdbId != null) obj.put("imdbId", imdbId)
        obj.put("title", title)
        if (year != null) obj.put("year", year)
        if (season != null) obj.put("season", season)
        if (episode != null) obj.put("episode", episode)
        if (directUrl != null) obj.put("directUrl", directUrl)
        return obj.toString()
    }

    private fun parseMkvLoadData(jsonText: String): MkvLoadData? {
        return runCatching {
            val obj = JSONObject(jsonText)
            MkvLoadData(
                mode = obj.optString("mode"),
                imdbId = obj.optStringOrNull("imdbId"),
                title = obj.optString("title"),
                year = obj.optIntOrNull("year"),
                season = obj.optIntOrNull("season"),
                episode = obj.optIntOrNull("episode"),
                directUrl = obj.optStringOrNull("directUrl")
            )
        }.getOrNull()
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until length()) {
            val s = optString(i).trim()
            if (s.isNotEmpty()) list.add(s)
        }
        return list
    }

    private suspend fun fetchCinemetaCatalog(url: String): List<SearchResponse> {
        return runCatching {
            val res = app.get(url)
            val metas = JSONObject(res.text).optJSONArray("metas") ?: return@runCatching emptyList()
            val out = mutableListOf<SearchResponse>()
            for (i in 0 until metas.length()) {
                val meta = metas.optJSONObject(i) ?: continue
                val id = meta.optString("id").trim()
                if (!id.startsWith("tt")) continue
                val title = meta.optString("name").trim()
                if (title.isBlank()) continue
                val isSeries = meta.optString("type").equals("series", ignoreCase = true)
                val typeStr = if (isSeries) "series" else "movie"
                val loadUrl = "cinemeta:$typeStr:$id"
                val poster = meta.optStringOrNull("poster")
                val year = meta.optStringOrNull("releaseInfo")?.take(4)?.toIntOrNull()

                val item = if (isSeries) {
                    newTvSeriesSearchResponse(title, loadUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = year
                    }
                } else {
                    newMovieSearchResponse(title, loadUrl, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = year
                    }
                }
                out.add(item)
            }
            out
        }.getOrDefault(emptyList())
    }

    private suspend fun findBestCinemetaMatch(baseTitle: String, year: Int?): SearchResponse? {
        val cacheKey = "${MkvBaseLogic.sanitizeTitle(baseTitle).lowercase(Locale.ROOT)}|${year ?: ""}"
        val now = System.currentTimeMillis()
        cinemetaMatchCache[cacheKey]?.let { cached ->
            if (cached.expiresAt > now) return cached.response
        }

        val encoded = URLEncoder.encode(baseTitle, "UTF-8").replace("+", "%20")
        val urls = listOf(
            "$cinemetaUrl/catalog/series/top/search=$encoded.json",
            "$cinemetaUrl/catalog/movie/top/search=$encoded.json"
        )
        val candidates = urls.amap { fetchCinemetaCatalog(it) }.flatten()
        val normalizedTarget = MkvBaseLogic.sanitizeTitle(baseTitle)

        val exactTitleAndYear = if (year != null) {
            candidates.firstOrNull {
                MkvBaseLogic.sanitizeTitle(it.name).equals(normalizedTarget, ignoreCase = true) &&
                    it.extractYear() == year
            }
        } else null
        val exactTitle = candidates.firstOrNull {
            MkvBaseLogic.sanitizeTitle(it.name).equals(normalizedTarget, ignoreCase = true)
        }
        val wordsAndYear = if (year != null) {
            candidates.firstOrNull {
                MkvBaseLogic.matchesAllTitleWords(it.name, normalizedTarget) && it.extractYear() == year
            }
        } else null

        val best = exactTitleAndYear ?: exactTitle ?: wordsAndYear ?: candidates.firstOrNull()
        cinemetaMatchCache[cacheKey] = CachedMatch(best, now + cacheTtlMs)
        return best
    }

    private fun SearchResponse.extractYear(): Int? = when (this) {
        is MovieSearchResponse -> this.year
        is TvSeriesSearchResponse -> this.year
        else -> null
    }

    override suspend fun load(url: String): LoadResponse? {
        refreshRemoteConfig()
        val cleanUrl = url.removePrefix("$mainUrl/").removePrefix(mainUrl).trimStart('/')
        if (cleanUrl.startsWith("direct:")) {
            val payload = cleanUrl.removePrefix("direct:")
            val streamUrl = payload.substringBefore("|").trim()
            val releaseTitle = payload.substringAfter("|", "MkvBase Release").trim()
            val loadData = MkvLoadData(mode = "direct", title = releaseTitle, directUrl = streamUrl)
            return newMovieLoadResponse(releaseTitle, url, TvType.Movie, loadData.toJsonString())
        }

        val parts = cleanUrl.split(":")
        val type = parts.getOrNull(1) ?: return null
        val imdbId = parts.getOrNull(2) ?: return null

        val metaRes = runCatching {
            app.get("$cinemetaUrl/meta/$type/$imdbId.json")
        }.getOrNull() ?: return null

        val meta = runCatching {
            JSONObject(metaRes.text).optJSONObject("meta")
        }.getOrNull() ?: return null

        val title = meta.optStringOrNull("name") ?: "Unknown"
        val poster = meta.optStringOrNull("poster")
        val background = meta.optStringOrNull("background") ?: poster
        val description = meta.optStringOrNull("description")
        val releaseYear = meta.optStringOrNull("releaseInfo")?.take(4)?.toIntOrNull()
        val imdbRating = meta.optStringOrNull("imdbRating")
        val genres = meta.optJSONArray("genres").toStringList()
        val simpleCast = meta.optJSONArray("cast").toStringList()

        val detailedCast = mutableListOf<Pair<Actor, String?>>()
        val castArr = meta.optJSONObject("app_extras")?.optJSONArray("cast")
        if (castArr != null) {
            for (i in 0 until castArr.length()) {
                val member = castArr.optJSONObject(i) ?: continue
                val actorName = member.optStringOrNull("name")?.takeIf { it.isNotBlank() } ?: continue
                detailedCast.add(
                    Actor(actorName, member.optStringOrNull("photo")) to member.optStringOrNull("character")
                )
            }
        }

        if (type == "series") {
            val videosArr = meta.optJSONArray("videos")
            val rawEpisodes = mutableListOf<CinemetaVideo>()
            if (videosArr != null) {
                for (i in 0 until videosArr.length()) {
                    val v = videosArr.optJSONObject(i) ?: continue
                    val season = v.optIntOrNull("season") ?: 0
                    val episode = v.optIntOrNull("episode") ?: 0
                    if (season <= 0 || episode <= 0) continue
                    rawEpisodes.add(
                        CinemetaVideo(
                            id = v.optStringOrNull("id"),
                            title = v.optStringOrNull("title"),
                            name = v.optStringOrNull("name"),
                            season = season,
                            episode = episode,
                            thumbnail = v.optStringOrNull("thumbnail"),
                            overview = v.optStringOrNull("overview"),
                            released = v.optStringOrNull("released")
                        )
                    )
                }
            }
            val episodes = rawEpisodes
                .sortedWith(compareBy({ it.season }, { it.episode }))
                .map { ep ->
                    val epData = MkvLoadData(
                        mode = "series",
                        imdbId = imdbId,
                        title = title,
                        year = releaseYear,
                        season = ep.season,
                        episode = ep.episode
                    )
                    newEpisode(epData.toJsonString()) {
                        this.name = ep.title ?: ep.name ?: "Episode ${ep.episode}"
                        this.season = ep.season
                        this.episode = ep.episode
                        this.posterUrl = ep.thumbnail
                        this.description = ep.overview
                    }
                }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = description
                this.year = releaseYear
                this.tags = genres
                addScore(imdbRating)
                if (detailedCast.isEmpty()) addActors(simpleCast) else addActors(detailedCast)
            }
        }

        val movieData = MkvLoadData(
            mode = "movie",
            imdbId = imdbId,
            title = title,
            year = releaseYear
        )
        return newMovieLoadResponse(title, url, TvType.Movie, movieData.toJsonString()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = description
            this.year = releaseYear
            this.tags = genres
            addScore(imdbRating)
            if (detailedCast.isEmpty()) addActors(simpleCast) else addActors(detailedCast)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        refreshRemoteConfig()
        val loadData = parseMkvLoadData(data) ?: return false

        if (loadData.mode == "direct" && !loadData.directUrl.isNullOrBlank()) {
            return resolveMkvMirror(loadData.directUrl, "$mainUrl/", subtitleCallback, callback)
        }

        val cleanTitle = MkvBaseLogic.sanitizeTitle(loadData.title)
        if (cleanTitle.isBlank()) return false

        val matchedUrls = if (loadData.mode == "series") {
            val s = loadData.season ?: 1
            val e = loadData.episode ?: 1
            val sPad = s.toString().padStart(2, '0')
            val ePad = e.toString().padStart(2, '0')

            val epResults = queryMkvBaseApi("$cleanTitle S${sPad}E$ePad")
            var combined = epResults
            var filtered = MkvBaseLogic.filterSeriesLinks(combined, cleanTitle, s, e)

            if (filtered.size < 2) {
                val packResults = queryMkvBaseApi("$cleanTitle S$sPad")
                combined = (combined + packResults).distinctBy { it.url }
                filtered = MkvBaseLogic.filterSeriesLinks(combined, cleanTitle, s, e)
            }

            if (filtered.isEmpty()) {
                val seasonWordResults = queryMkvBaseApi("$cleanTitle Season $s")
                combined = (combined + seasonWordResults).distinctBy { it.url }
                filtered = MkvBaseLogic.filterSeriesLinks(combined, cleanTitle, s, e)
            }

            filtered
        } else {
            val yearStr = loadData.year?.toString().orEmpty()
            val primaryQuery = "$cleanTitle $yearStr".trim()
            val primary = queryMkvBaseApi(primaryQuery)
            var filtered = MkvBaseLogic.filterMovieLinks(primary, cleanTitle, loadData.year)

            // Fallback whenever filtered links are empty (not only when raw results are empty)
            if (filtered.isEmpty() && yearStr.isNotEmpty()) {
                val fallback = queryMkvBaseApi(cleanTitle)
                val combined = (primary + fallback).distinctBy { it.url }
                filtered = MkvBaseLogic.filterMovieLinks(combined, cleanTitle, loadData.year)
            }

            filtered
        }

        if (matchedUrls.isEmpty()) return false

        val foundAny = AtomicBoolean(false)
        matchedUrls.amap { hostUrl ->
            try {
                if (resolveMkvMirror(hostUrl, "$mainUrl/", subtitleCallback, callback)) {
                    foundAny.set(true)
                }
            } catch (_: Throwable) {
            }
        }
        return foundAny.get()
    }

    private fun MkvLinkItem.toDirectSearchResponse(): SearchResponse? {
        val linkUrl = url?.trim().orEmpty()
        val linkTitle = title?.trim().orEmpty()
        if (linkUrl.isBlank() || linkTitle.isBlank() || MkvBaseLogic.isDisabledHost(linkUrl)) {
            return null
        }
        return newMovieSearchResponse(linkTitle, "direct:$linkUrl|$linkTitle", TvType.Movie)
    }

    private fun hasValidSession(): Boolean {
        val clientKey = sessionCookies["mkv_client_key"]
        val challenge = sessionCookies["mkv_challenge"] ?: lastChallengeFromBody
        return !clientKey.isNullOrBlank() && challenge.isNotBlank()
    }

    private suspend fun initSessionAndFetchRecent(forceReset: Boolean = false): MkvLinksResponse {
        if (forceReset) {
            // Preserve cf_clearance and unrelated cookies; reset only MkvBase challenge state
            MkvBaseLogic.clearChallengeCookies(sessionCookies)
            lastChallengeFromBody = ""
            lastDifficultyFromBody = null
        }

        var res = runCatching {
            app.get(
                url = "$mainUrl/api/links",
                headers = xhrHeaders(),
                cookies = sessionCookies.toMap(),
                interceptor = cfKiller
            )
        }.getOrNull() ?: return MkvLinksResponse(error = "Network error")

        if (res.cookies.isNotEmpty()) {
            MkvBaseLogic.mergeCookies(sessionCookies, res.cookies)
        }

        // If API endpoint rejected before cookies were seeded, warm up homepage once
        if ((res.code == 403 || MkvBaseLogic.looksLikeHtml(res.text)) && !hasValidSession()) {
            val warmRes = runCatching {
                app.get(
                    url = "$mainUrl/",
                    cookies = sessionCookies.toMap(),
                    interceptor = cfKiller
                )
            }.getOrNull()
            if (warmRes != null && warmRes.cookies.isNotEmpty()) {
                MkvBaseLogic.mergeCookies(sessionCookies, warmRes.cookies)
            }
            res = runCatching {
                app.get(
                    url = "$mainUrl/api/links",
                    headers = xhrHeaders(),
                    cookies = sessionCookies.toMap(),
                    interceptor = cfKiller
                )
            }.getOrNull() ?: return MkvLinksResponse(error = "Network error")
            if (res.cookies.isNotEmpty()) {
                MkvBaseLogic.mergeCookies(sessionCookies, res.cookies)
            }
        }

        if (MkvBaseLogic.looksLikeHtml(res.text)) {
            return MkvLinksResponse(error = "HTTP ${res.code} challenge/HTML response")
        }

        val parsed = runCatching { parseMkvLinksResponse(res.text) }
            .getOrElse { MkvLinksResponse(error = "Parse error") }
        if (!parsed.challenge.isNullOrBlank()) {
            lastChallengeFromBody = parsed.challenge
        }
        if (parsed.difficulty != null) {
            lastDifficultyFromBody = parsed.difficulty
        }
        return parsed
    }

    private data class SessionSnapshot(
        val clientKey: String,
        val rawChallenge: String,
        val difficulty: Int,
        val seq: String,
        val cookies: Map<String, String>
    )

    private suspend fun getSessionSnapshot(forceReset: Boolean): SessionSnapshot? {
        return sessionMutex.withLock {
            if (!hasValidSession() || forceReset) {
                initSessionAndFetchRecent(forceReset = forceReset)
            }
            val clientKey = MkvBaseLogic.safeUrlDecode(sessionCookies["mkv_client_key"])
            val rawChallenge = MkvBaseLogic.safeUrlDecode(sessionCookies["mkv_challenge"])
                .ifBlank { lastChallengeFromBody }
            val seq = sessionCookies["mkv_seq"]?.trim()?.takeIf { it.isNotBlank() } ?: "1"
            if (clientKey.isBlank() || rawChallenge.isBlank()) return@withLock null

            val challengeParts = rawChallenge.split(":")
            val challengeHash = challengeParts.getOrNull(0).orEmpty()
            val difficulty = challengeParts.getOrNull(1)?.toIntOrNull()
                ?: lastDifficultyFromBody
                ?: 2
            SessionSnapshot(
                clientKey = clientKey,
                rawChallenge = challengeHash,
                difficulty = difficulty,
                seq = seq,
                cookies = sessionCookies.toMap()
            )
        }
    }

    private suspend fun queryMkvBaseApi(query: String): List<MkvLinkItem> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        return executeMkvBaseQuery(clean, isRetry = false)
    }

    private suspend fun executeMkvBaseQuery(cleanQuery: String, isRetry: Boolean): List<MkvLinkItem> {
        val snapshot = getSessionSnapshot(forceReset = isRetry) ?: return emptyList()

        val t = System.currentTimeMillis()
        val qHex = MkvBaseLogic.encodeQueryXor(cleanQuery, t)
        // Compute PoW outside sessionMutex on Dispatchers.Default
        val pow = withContext(Dispatchers.Default) {
            MkvBaseLogic.solvePow(snapshot.rawChallenge, snapshot.difficulty, qHex)
        }
        val ent = Random.nextInt(120, 4800)
        val sig = MkvBaseLogic.hmacSha256Hex(
            snapshot.clientKey,
            "$qHex:$t:${snapshot.seq}:$pow:$ent"
        )

        val params = mapOf(
            "q" to qHex,
            "t" to t.toString(),
            "seq" to snapshot.seq,
            "pow" to pow.toString(),
            "ent" to ent.toString(),
            "sig" to sig
        )

        val response = runCatching {
            app.get(
                url = "$mainUrl/api/links",
                headers = xhrHeaders(),
                params = params,
                cookies = snapshot.cookies,
                interceptor = cfKiller
            )
        }.getOrNull() ?: return emptyList()

        if (response.cookies.isNotEmpty()) {
            sessionMutex.withLock {
                MkvBaseLogic.mergeCookies(sessionCookies, response.cookies)
            }
        }

        val isHtml = MkvBaseLogic.looksLikeHtml(response.text)
        val parsed = if (isHtml) {
            MkvLinksResponse(error = "HTTP ${response.code} HTML response")
        } else {
            runCatching { parseMkvLinksResponse(response.text) }
                .getOrElse { MkvLinksResponse(error = "Parse error") }
        }

        if (!parsed.challenge.isNullOrBlank()) {
            lastChallengeFromBody = parsed.challenge
        }
        if (parsed.difficulty != null) {
            lastDifficultyFromBody = parsed.difficulty
        }

        val shouldRetry = (response.code == 403 || !parsed.error.isNullOrBlank() || isHtml) && !isRetry
        if (shouldRetry) {
            return executeMkvBaseQuery(cleanQuery, isRetry = true)
        }

        return parsed.results.orEmpty()
    }

    data class MkvLoadData(
        val mode: String = "",
        val imdbId: String? = null,
        val title: String = "",
        val year: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val directUrl: String? = null
    )

    data class CinemetaVideo(
        val id: String? = null,
        val title: String? = null,
        val name: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val thumbnail: String? = null,
        val overview: String? = null,
        val released: String? = null
    )

    data class MkvLinksResponse(
        val results: List<MkvLinkItem>? = null,
        val count: Int? = null,
        val challenge: String? = null,
        val difficulty: Int? = null,
        val error: String? = null
    )

    data class MkvLinkItem(
        val id: Int? = null,
        val title: String? = null,
        val url: String? = null,
        val createdAt: String? = null,
        val status: String? = null
    )
}
