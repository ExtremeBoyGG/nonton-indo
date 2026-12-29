package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

// Ganteng21 (ganteng21.org, WordPress dramaXnews).
// Episode berupa halaman multi-page WordPress (/slug/, /slug/2/, /slug/3/, ...).
// Player: iframe gtghost.biz.id/api/v1/play/... -> iframe player.abyssplayer.com/<id>
class Ganteng21 : MainAPI() {
    override var mainUrl = "https://ganteng21.org"
    override var name = "Ganteng21"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama, TvType.TvSeries, TvType.Movie
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "category/drama-korea/" to "Drama Korea",
        "category/ongoing/" to "Ongoing",
        "category/complete/" to "Complete",
        "category/movie/" to "Movie",
        "category/action/" to "Action",
        "category/romance/" to "Romance",
        "category/comedy/" to "Comedy",
        "category/fantasy/" to "Fantasy",
        "category/mystery/" to "Mystery"
    )

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""^Nonton\s+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Episode\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Subtitle\s+Indonesia.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Sub\s+Indo.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .trim()

    private fun extractYear(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun Element.posterUrl(): String? {
        val src = attr("data-src").ifBlank { null }
            ?: attr("data-lazy-src").ifBlank { null }
            ?: attr("src").ifBlank { null }
            ?: return null
        if (src.startsWith("data:")) return null
        return fixUrlNull(src)
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst("a.movie-card-link[href], a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = el.selectFirst("img")
        val rawTitle = el.selectFirst("h2, h3, .title")?.text()?.trim().orEmpty()
            .ifBlank { a.attr("title").trim() }
            .ifBlank {
                img?.attr("alt")?.replace("-", " ")?.trim().orEmpty()
            }
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val year = extractYear(rawTitle)
        return newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
            this.posterUrl = img?.posterUrl()
            this.year = year
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trimEnd('/')
        val url = when {
            page <= 1 && path.isBlank() -> "$mainUrl/"
            page <= 1 -> "$mainUrl/$path/"
            path.isBlank() -> "$mainUrl/page/$page/"
            else -> "$mainUrl/$path/page/$page/"
        }
        val res = app.get(url, headers = headers, timeout = 20L)
        if (res.code == 404) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val items = res.document.select("article.movie-card-wrapper, article[data-movie-id]")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.size >= 12)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select("article.movie-card-wrapper, article[data-movie-id]")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val baseUrl = fixUrl(url).replace(Regex("""/\d+/?$"""), "/").let {
            if (it.endsWith("/")) it else "$it/"
        }
        val doc = app.get(baseUrl, headers = headers, timeout = 20L).document
        val rawTitle = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val year = extractYear(rawTitle)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst(".sinopsis p, .entry-content p")?.text()?.trim()?.takeIf { it.length > 20 }
        val season = Regex("""(?i)\bseason\s*(\d{1,2})\b""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val tags = doc.select("a[rel=\"category tag\"], .genres a").map { it.text().trim() }.filter { it.isNotBlank() }

        // Episode multi-page WordPress (.post-page-numbers)
        val epNums = mutableSetOf<Int>()
        val epMap = linkedMapOf<Int, String>()
        doc.select(".post-page-numbers").forEach { el ->
            val num = el.text().trim().toIntOrNull() ?: return@forEach
            val href = if (el.tagName() == "a") {
                fixUrlNull(el.attr("href")) ?: if (num == 1) baseUrl else "$baseUrl$num/"
            } else {
                if (num == 1) baseUrl else "$baseUrl$num/"
            }
            epNums.add(num)
            epMap[num] = href
        }

        val isMovie = epMap.size <= 1 && !rawTitle.contains("Episode", ignoreCase = true)
        val response = if (isMovie) {
            newMovieLoadResponse(title, baseUrl, TvType.Movie, baseUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            val episodes = epMap.entries.sortedBy { it.key }.map { (num, href) ->
                newEpisode(href) {
                    this.name = "Episode $num"
                    this.season = season
                    this.episode = num
                }
            }
            newTvSeriesLoadResponse(title, baseUrl, TvType.AsianDrama, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
        val countryHint = when {
            tags.any { it.contains("korea", true) } -> "South Korea"
            tags.any { it.contains("china", true) } -> "China"
            tags.any { it.contains("jepang", true) || it.contains("japan", true) } -> "Japan"
            else -> null
        }
        TmdbHelper.enrich(response, isMovie = isMovie, hints = listOfNotNull(countryHint))
        return response
    }

    private suspend fun extractAbyssSubtitles(enc: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val json = JSONObject(String(rawBytes, Charsets.ISO_8859_1))
            val md5Id = json.optString("md5_id")
            if (md5Id.isBlank()) return
            val subs = json.optJSONObject("config")?.optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val slug = s.optString("slug")
                if (slug.isBlank()) continue
                val type = s.optString("type", "srt").ifBlank { "srt" }
                val rawLang = s.optString("lang", "id").ifBlank { "id" }
                val label = when (rawLang.lowercase()) {
                    "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                    "en", "eng", "english" -> "English"
                    "ms", "may", "malay" -> "Malay"
                    else -> rawLang
                }
                subtitleCallback(newSubtitleFile(label, "https://cdn.iamcdn.net/subtitle/$md5Id/$slug.$type"))
            }
        } catch (_: Exception) {
        }
    }

    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = org.json.JSONObject(rawJsonStr)
            val userId = json.optString("user_id")
            val slug = json.optString("slug")
            val md5Id = json.optString("md5_id")
            val mediaStr = json.optString("media")
            if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaStr.isBlank()) return null

            val keyStr = "$userId:$slug:$md5Id"
            val md5 = java.security.MessageDigest.getInstance("MD5").digest(keyStr.toByteArray(Charsets.UTF_8))
            val md5Hex = md5.joinToString("") { "%02x".format(it) }
            val keyBytes = md5Hex.toByteArray(Charsets.UTF_8)
            val ivBytes = keyBytes.copyOfRange(0, 16)

            val mediaBytes = ByteArray(mediaStr.length) { mediaStr[it].code.toByte() }
            val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val ivSpec = javax.crypto.spec.IvParameterSpec(ivBytes)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val decryptedJsonStr = String(cipher.doFinal(mediaBytes), Charsets.UTF_8)

            val mediaObj = org.json.JSONObject(decryptedJsonStr)
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = org.json.JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) {
                    newSources.put(src)
                }
            }
            if (newSources.length() == 0) return null
            mp4.put("sources", newSources)

            val newMediaStr = mediaObj.toString()
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, ivSpec)
            val reEncryptedBytes = cipher.doFinal(newMediaStr.toByteArray(Charsets.UTF_8))
            val reEncryptedBin = StringBuilder(reEncryptedBytes.size)
            for (b in reEncryptedBytes) {
                reEncryptedBin.append((b.toInt() and 0xFF).toChar())
            }
            json.put("media", reEncryptedBin.toString())
            val finalJsonBytes = json.toString().toByteArray(Charsets.ISO_8859_1)
            android.util.Base64.encodeToString(finalJsonBytes, android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun extractAbyss(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val normalized = embedUrl.replace("playhydrax.com", "abyssplayer.com")
            val page = app.get(
                normalized,
                headers = mapOf("User-Agent" to userAgent, "Referer" to refererUrl),
                timeout = 20L
            ).text
            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(page)?.groupValues?.getOrNull(1)
                ?: return false
            extractAbyssSubtitles(enc, subtitleCallback)
            val decRes = runCatching { app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "*/*",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(JSONObject().put("text", enc).toString()),
                timeout = 10L
            ).text }.getOrNull().orEmpty()
            val decJson0 = runCatching { org.json.JSONObject(decRes) }.getOrNull() ?: return false
            var resultObj = decJson0.optJSONObject("result")
            if (resultObj == null || decJson0.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc) ?: return false
                val decRes2 = runCatching { app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "*/*",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(JSONObject().put("text", sanitizedEnc).toString()),
                timeout = 10L
            ).text }.getOrNull().orEmpty()
                resultObj = runCatching { org.json.JSONObject(decRes2).optJSONObject("result") }.getOrNull()
            }
            val sources = resultObj?.optJSONArray("sources") ?: return false
            var emitted = false
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type")
                val q = when {
                    type.contains("1080") -> Qualities.P1080.value
                    type.contains("720") -> Qualities.P720.value
                    type.contains("480") -> Qualities.P480.value
                    type.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                callback(
                    newExtractorLink(
                        "HydraX",
                        "HydraX $type",
                        srcUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = q
                        this.referer = "https://abyssplayer.com/"
                        this.headers = mapOf(
                            "Referer" to "https://abyssplayer.com/",
                            "Accept" to "*/*",
                            "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
                        )
                    }
                )
                emitted = true
            }
            emitted
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 20L).document
        val iframes = doc.select("iframe[src], iframe[data-src]")
            .mapNotNull { it.attr("src").ifBlank { it.attr("data-src") }.trim().takeIf { s -> s.isNotBlank() } }
            .mapNotNull { fixUrlNull(it) }
            .distinct()

        var found = false
        for (frame in iframes) {
            if (frame.contains("gtghost.biz.id")) {
                val innerDoc = app.get(
                    frame,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/"),
                    timeout = 20L
                ).document
                val innerFrames = innerDoc.select("iframe[src], iframe[data-src]")
                    .mapNotNull { it.attr("src").ifBlank { it.attr("data-src") }.trim().takeIf { s -> s.isNotBlank() } }
                    .distinct()
                for (inner in innerFrames) {
                    if (inner.contains("abyss") || inner.contains("hydrax")) {
                        if (extractAbyss(inner, frame, subtitleCallback, callback)) found = true
                    } else {
                        try {
                            if (loadExtractor(inner, frame, subtitleCallback, callback)) found = true
                        } catch (_: Exception) {
                        }
                    }
                }
            } else if (frame.contains("abyss") || frame.contains("hydrax")) {
                if (extractAbyss(frame, data, subtitleCallback, callback)) found = true
            } else {
                try {
                    if (loadExtractor(frame, data, subtitleCallback, callback)) found = true
                } catch (_: Exception) {
                }
            }
        }
        if (!found) throw ErrorLoadingException("Tautan video $name tidak ditemukan.")
        return true
    }
}
