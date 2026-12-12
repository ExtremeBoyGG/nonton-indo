package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

// Oppadrama runs a Themesia-style WordPress theme (same family as LayarAsia and Anichin):
// /series/ listing pages, article.bs cards, .eplister episode lists and a mirror <select>.
class Oppadrama : MainAPI() {
    override var mainUrl = "https://oppadrama.io"
    override var name = "Oppadrama"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val headers
        get() = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Rilisan Terbaru",
        "$mainUrl/series/?status=&type=&order=update" to "Update Terbaru",
        "$mainUrl/series/?country%5B%5D=south-korea&status=&type=&order=update" to "Drama Korea",
        "$mainUrl/series/?country%5B%5D=china&status=&type=&order=update" to "Drama China",
        "$mainUrl/series/?status=&type=movie&order=update" to "Movie",
        "$mainUrl/series/?status=completed&type=&order=popular" to "Tamat & Populer"
    )

    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        if (!base.contains("?")) return "${base.trimEnd('/')}/page/$page/"
        val (path, query) = base.split("?", limit = 2)
        return "${path.trimEnd('/')}/page/$page/?$query"
    }

    private val cardSelector = ".listupd article.bs, article.bs, .listupd .bsx"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers).document
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers).document
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""\s+(?:Episode|Ep)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Sub(?:title)?\s+Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        // Jetpack Photon adds ?resize=56,80 thumbnails; drop the query for a full-size poster.
        return fixUrlNull(src)?.let { if (it.contains(".wp.com/")) it.substringBefore("?") else it }
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val a = element.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null

        val rawTitle = element.selectFirst(".tt h2, .tt, h2")?.ownText()?.trim()?.ifBlank { null }
            ?: a.attr("title").trim().ifBlank { null }
            ?: element.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.selectFirst("img")?.imageUrl()
        val typeText = element.selectFirst(".typez, .type")?.text()?.trim().orEmpty()
        val isMovie = typeText.contains("movie", ignoreCase = true)

        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) { this.posterUrl = poster }
        }
    }

    private fun episodeLinks(doc: Document) = doc.select(".eplister li a[href], .episodelist li a[href], ul.clstyle li a[href]")

    override suspend fun load(url: String): LoadResponse {
        var doc = app.get(url, headers = headers).document

        // Home cards point at an episode or movie post; its "Semua Episode" link leads to the
        // series page, which holds the full episode list and the show's details.
        if (!url.contains("/series/")) {
            doc.selectFirst(".nvs.nvsc a[href*='/series/'], #singlepisode .headlist a[href*='/series/']")
                ?.attr("href")?.let { fixUrlNull(it) }
                ?.let { seriesUrl -> runCatching { app.get(seriesUrl, headers = headers).document }.getOrNull() }
                ?.let { doc = it }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")
            ?: name
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst(".bigcontent .thumb img, .thumb img")?.imageUrl()
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
        val plot = doc.selectFirst(".entry-content[itemprop=description], .synp .entry-content, .entry-content")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
        val info = doc.select(".spe span, .info-content .spe span").map { it.text() }
        val year = info.firstNotNullOfOrNull { Regex("""\b(19\d{2}|20\d{2})\b""").find(it)?.value?.toIntOrNull() }
        val status = info.firstOrNull { it.startsWith("Status", ignoreCase = true) }
        val tags = doc.select(".genxed a, .info-content .genxed a").map { it.text().trim() }.filter { it.isNotBlank() }
        val score = doc.selectFirst(".rating strong, .numscore")?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.value?.toDoubleOrNull() }
        val actors = doc.select(".spe span:contains(Artis) a, .spe span:contains(Cast) a")
            .map { it.text().trim() }.filter { it.isNotBlank() }
        val trailer = doc.selectFirst("a.trailerbutton[href], iframe[src*='youtube.com/embed']")
            ?.let { it.attr("href").ifBlank { it.attr("src") } }
        val recommendations = doc.select(".listupd article.bs").mapNotNull { toSearchResponse(it) }

        val epEls = episodeLinks(doc)
        val typeInfo = info.firstOrNull { it.startsWith("Tipe", ignoreCase = true) || it.startsWith("Type", ignoreCase = true) }
        val isMovie = typeInfo?.contains("Movie", ignoreCase = true) == true && epEls.size <= 1

        if (isMovie) {
            val playUrl = epEls.firstOrNull()?.attr("href")?.let { fixUrlNull(it) } ?: url
            return newMovieLoadResponse(title, url, TvType.Movie, playUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        }

        val episodes = epEls.mapNotNull { a ->
            val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val numText = a.selectFirst(".epl-num")?.text().orEmpty()
            val label = a.selectFirst(".epl-title")?.text()?.trim()?.ifBlank { null } ?: a.text().trim()
            val epNum = Regex("""(\d+)""").find(numText)?.value?.toIntOrNull()
                ?: Regex("""(?:Episode|Ep)\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(epUrl) {
                this.name = if (epNum != null) "Episode $epNum" else label.ifBlank { "Episode" }
                this.episode = epNum
            }
        }.reversed().ifEmpty { listOf(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 }) }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.recommendations = recommendations
            this.showStatus = when {
                status == null -> null
                status.contains("Completed", true) || status.contains("Tamat", true) -> ShowStatus.Completed
                else -> ShowStatus.Ongoing
            }
            addActors(actors)
            addTrailer(trailer)
            score?.let { this.score = Score.from10(it) }
        }
    }

    private fun srcFromMirror(value: String): String? {
        if (value.isBlank()) return null
        val srcRegex = Regex("""src\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
        srcRegex.find(value)?.groupValues?.get(1)?.let { return it }
        if (value.startsWith("http")) return value
        return runCatching {
            val decoded = String(android.util.Base64.decode(value, android.util.Base64.DEFAULT), Charsets.UTF_8)
            srcRegex.find(decoded)?.groupValues?.get(1) ?: decoded.trim().takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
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
            val decryptedBytes = cipher.doFinal(mediaBytes)
            val decryptedJsonStr = String(decryptedBytes, Charsets.UTF_8)

            val mediaObj = JSONObject(decryptedJsonStr)
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) {
                    newSources.put(src)
                }
            }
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

    private suspend fun extractAbyssSubtitles(enc: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val md5Id = json.optString("md5_id")
            if (md5Id.isBlank()) return

            val subs = json.optJSONObject("config")?.optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val subObj = subs.optJSONObject(i) ?: continue
                val subSlug = subObj.optString("slug")
                if (subSlug.isBlank()) continue
                val subType = subObj.optString("type", "srt").ifBlank { "srt" }
                val rawLang = subObj.optString("lang", "id").ifBlank { "id" }
                val langLabel = when (rawLang.lowercase()) {
                    "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                    "en", "eng", "english" -> "English"
                    "ms", "may", "malay" -> "Malay"
                    else -> rawLang
                }
                val subUrl = "https://cdn.iamcdn.net/subtitle/$md5Id/$subSlug.$subType"
                subtitleCallback(newSubtitleFile(langLabel, subUrl))
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun extractAbyss(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        try {
            val areq = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to refererUrl
                )
            ).text

            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            val jsonPayload = JSONObject().put("text", enc).toString()
            var decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(jsonPayload)
            ).text

            var decJson = JSONObject(decRes)
            var result = decJson.optJSONObject("result")
            if (result == null || decJson.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) {
                    val sanitizedPayload = JSONObject().put("text", sanitizedEnc).toString()
                    decRes = app.post(
                        "https://enc-dec.app/api/dec-abyss",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/json",
                            "Origin" to "https://playhydrax.com",
                            "Referer" to "https://playhydrax.com/"
                        ),
                        json = JsonAsString(sanitizedPayload)
                    ).text
                    decJson = JSONObject(decRes)
                    result = decJson.optJSONObject("result")
                }
            }

            if (result == null) return false
            val sources = result.optJSONArray("sources") ?: return false

            val parsedSources = mutableListOf<Pair<ExtractorLink, Int>>()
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
                val link = newExtractorLink(
                    "Abyss",
                    "Abyss $type",
                    srcUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = q
                    this.referer = "https://abyssplayer.com/"
                    this.headers = mapOf(
                        "Referer" to "https://abyssplayer.com/"
                    )
                }
                parsedSources.add(Pair(link, q))
            }

            var found = false
            parsedSources.sortedByDescending { it.second }.forEach { (link, _) ->
                callback(link)
                found = true
            }
            return found
        } catch (_: Exception) {
            return false
        }
    }

    // The "Vidara" server (embedorigin.cc) fetches its stream from inside its own page and plays
    // it with jwplayer, so open it in a WebView, start the player and catch the first .m3u8 it loads.
    // Vidara/embedorigin puts the player data in <script id="so-play">. The first answer has an
    // empty "hls" plus an "ad" token; asking the same page again with that token returns the HLS link.
    private fun vidaraPlay(html: String): JSONObject? =
        runCatching {
            val raw = org.jsoup.Jsoup.parse(html).getElementById("so-play")?.data()?.trim()
            if (raw.isNullOrBlank()) null else JSONObject(raw).optJSONObject("data")
        }.getOrNull()

    private suspend fun extractVidaraHttp(url: String, referer: String, callback: (ExtractorLink) -> Unit): Boolean {
        val pageUrl = url.substringBefore("?")
        val origin = Regex("""^(https?://[^/]+)""").find(pageUrl)?.groupValues?.get(1) ?: return false
        val ua = mapOf("User-Agent" to USER_AGENT)
        var data = vidaraPlay(app.get(pageUrl, referer = referer, headers = ua).text) ?: return false
        var hls = data.optString("hls")
        var mp4 = data.optString("mp4")
        if (hls.isBlank() && mp4.isBlank()) {
            val token = data.optString("ad").ifBlank { data.optString("rn") }.ifBlank { return false }
            val key = if (data.optString("ad").isNotBlank()) "ad" else "rn"
            val retry = "$pageUrl?ref=${java.net.URLEncoder.encode(referer, "UTF-8")}&$key=${java.net.URLEncoder.encode(token, "UTF-8")}"
            data = vidaraPlay(app.get(retry, referer = pageUrl, headers = ua).text) ?: return false
            hls = data.optString("hls")
            mp4 = data.optString("mp4")
        }
        val linkHeaders = mapOf("Origin" to origin, "User-Agent" to USER_AGENT)
        return when {
            hls.startsWith("http") -> {
                callback(newExtractorLink("Vidara", "Vidara", hls, type = ExtractorLinkType.M3U8) {
                    this.referer = "$origin/"
                    this.headers = linkHeaders
                    this.quality = Qualities.Unknown.value
                })
                true
            }
            mp4.startsWith("http") -> {
                callback(newExtractorLink("Vidara", "Vidara MP4", mp4, type = ExtractorLinkType.VIDEO) {
                    this.referer = "$origin/"
                    this.headers = linkHeaders
                    this.quality = Qualities.Unknown.value
                })
                true
            }
            else -> false
        }
    }

    private suspend fun extractVidara(url: String, referer: String, callback: (ExtractorLink) -> Unit) {
        if (runCatching { extractVidaraHttp(url, referer, callback) }.getOrDefault(false)) return
        // Fallback: let the player run in a WebView and catch the m3u8 request.
        val request = runCatching {
            WebViewResolver(
                interceptUrl = Regex("""\.m3u8(\?|$)"""),
                additionalUrls = emptyList(),
                userAgent = null,
                useOkhttp = false,
                script = VIDARA_AUTOPLAY_JS,
                scriptCallback = { },
                timeout = 40_000L
            ).resolveUsingWebView(url = url, referer = referer, headers = emptyMap(), method = "GET") { false }.first
        }.getOrNull() ?: return
        val linkHeaders = mutableMapOf<String, String>()
        (request.header("User-Agent") ?: WebViewResolver.webViewUserAgent)?.let { linkHeaders["User-Agent"] = it }
        request.header("Origin")?.let { linkHeaders["Origin"] = it }
        callback(newExtractorLink("Vidara", "Vidara", request.url.toString(), type = ExtractorLinkType.M3U8) {
            this.referer = request.header("Referer") ?: url
            this.headers = linkHeaders
            this.quality = Qualities.Unknown.value
        })
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers).document
        val embeds = linkedSetOf<String>()

        doc.select("#embed_holder iframe, #pembed iframe, .player-embed iframe, .video-content iframe").forEach {
            fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") })?.let { src -> embeds.add(src) }
        }
        doc.select("select.mirror option[value], select[name=mirror] option[value]").forEach { opt ->
            srcFromMirror(opt.attr("value").trim())?.let { fixUrlNull(it) }?.let { embeds.add(it) }
        }
        // Download hosts such as Gofile are handled by CloudStream's own extractors.
        doc.select(".dlbox li span.e a[href]").forEach {
            fixUrlNull(it.attr("href"))?.let { href -> embeds.add(href) }
        }

        var found = false
        val counting: (ExtractorLink) -> Unit = { found = true; callback(it) }
        for (embed in embeds.filter { it.startsWith("http") && !it.contains("youtube.com") }) {
            runCatching {
                when {
                    embed.contains("abyssplayer") || embed.contains("hydrax") || embed.contains("abysscdn") ->
                        extractAbyss(embed, data, subtitleCallback, counting)
                    embed.contains("embedorigin") || embed.contains("vidara") ->
                        extractVidara(embed, data, counting)
                    else -> loadExtractor(embed, data, subtitleCallback, counting)
                }
            }
        }
        return found
    }
}

// Starts jwplayer muted (or presses its play icon) once a second so the page requests its stream.
private const val VIDARA_AUTOPLAY_JS = """
    (function () {
        function tick() {
            try {
                if (window.jwplayer) {
                    var p = window.jwplayer();
                    if (p && p.getState && p.getState() !== 'playing') { p.setMute && p.setMute(true); p.play && p.play(); }
                }
            } catch (e) {}
            var icon = document.querySelector('.jw-display-icon-container, .jw-icon-display');
            if (icon && (window.__csVidaraClicks || 0) < 3) { window.__csVidaraClicks = (window.__csVidaraClicks || 0) + 1; icon.click(); }
        }
        if (!window.__csVidara) { window.__csVidara = true; setInterval(tick, 1000); }
        tick();
        return 'ok';
    })();
"""
