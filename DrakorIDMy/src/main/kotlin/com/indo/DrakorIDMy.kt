package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

// DrakorID My (drakorid.my.id, tema Muvipro dengan URL detail.php?id=...).
// Poster di-lazy-load oleh WP Fastest Cache (data-wpfc-original-src).
// Embed utama berupa Abyss/HydraX (termasuk playhydrax.com/?v=...) multi-tab (?player=2).
class DrakorIDMy : MainAPI() {
    override var mainUrl = "https://drakorid.my.id"
    override var name = "DrakorID My"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "ongoing/" to "Ongoing",
        "completed/" to "Completed",
        "movie/" to "Film",
        "tv/" to "TV Series",
        "country/south-korea/" to "Korea",
        "country/china/" to "China",
        "drama/" to "Drama",
        "romance/" to "Romance",
        "comedy/" to "Comedy",
        "thriller/" to "Thriller",
        "mystery/" to "Mystery",
        "action/" to "Action",
        "fantasy/" to "Fantasy",
        "historical/" to "Historical"
    )

    private fun pageUrl(data: String, page: Int): String {
        val pagePart = if (page <= 1) "" else "page/$page/"
        return "$mainUrl/$data$pagePart"
    }

    private val cardSelector = "article.item, article.item-infinite"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers, timeout = 20L).document
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val low = url.lowercase()
        if (low.startsWith("data:") || low.contains("blank.gif")) return null
        return url.replace(
            Regex("""-\d+x\d+(?=\.(?:webp|jpg|jpeg|png))""", RegexOption.IGNORE_CASE),
            ""
        )
    }

    private fun Element.imageUrl(): String? {
        val candidates = listOf(
            attr("data-wpfc-original-src"),
            attr("data-src"),
            attr("data-lazy-src"),
            attr("src")
        )
        val picked = candidates.firstOrNull {
            it.isNotBlank() && !it.lowercase().startsWith("data:") && !it.lowercase().contains("blank.gif")
        } ?: return null
        return cleanPoster(fixUrlNull(picked))
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^(?:Permalink (?:to|ke):|Nonton(?: Film| Drama)?)\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("h2.entry-title a, .entry-title a, .content-thumbnail a") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        val host = mainUrl.substringAfter("://").substringBefore("/")
        if (!href.contains(host, ignoreCase = true) && !href.contains("drakorid.my.id", ignoreCase = true)) {
            return null
        }

        val rawTitle = element.selectFirst("h2.entry-title a, .entry-title a")?.text()?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.selectFirst(".content-thumbnail img, img")?.imageUrl()
        val score = element.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        val year = yearOf(rawTitle)
        val postType = element.selectFirst(".gmr-posttype-item")?.text()?.trim().orEmpty()
        val isSeries = element.selectFirst(".gmr-numbeps") != null ||
            postType.contains("TV", ignoreCase = true) ||
            postType.contains("Series", ignoreCase = true) ||
            title.contains(Regex("""\bEpisode\s*\d+""", RegexOption.IGNORE_CASE))
        val quality = element.selectFirst(".gmr-quality-item a, .gmr-quality-item")?.text()?.trim()

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
                if (!quality.isNullOrBlank()) addQuality(quality)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var pageUrl = url
        var doc = app.get(pageUrl, headers = headers, timeout = 20L).document

        // Jika datang dari hasil pencarian episode langsung (mis. "Signal 2 Episode 08"),
        // lompat ke halaman induk seri lewat tautan "View All Episodes".
        val allEpHref = doc.select(".gmr-listseries a[href*='detail.php?id=']")
            .firstOrNull { it.text().contains("All Episodes", ignoreCase = true) }
            ?.attr("href")
            ?.let { fixUrlNull(it) }
        if (!allEpHref.isNullOrBlank() && allEpHref != pageUrl) {
            runCatching {
                app.get(allEpHref, headers = headers, timeout = 20L).document
            }.getOrNull()?.let { parent ->
                doc = parent
                pageUrl = allEpHref
            }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("figure.pull-left img, .gmr-movie-data img, .content-thumbnail img")?.imageUrl()
            ?: cleanPoster(doc.selectFirst("meta[property='og:image']")?.attr("content"))
        val plot = doc.selectFirst(".entry-content[itemprop=description], .entry-content")
            ?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()

        val metaRows = doc.select(".gmr-moviedata").map { it.text().trim() }
        fun metaValue(label: String): String? = metaRows.firstOrNull {
            it.startsWith("$label:", ignoreCase = true)
        }?.substringAfter(":")?.trim()?.ifBlank { null }

        val year = metaValue("Year")?.let { Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: yearOf(rawTitle)
        val duration = metaValue("Duration")?.let {
            Regex("""(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
        val tags = doc.select(".gmr-moviedata a[rel='category tag'], .gmr-moviedata a[href*='/genre/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
            .ifEmpty {
                (metaValue("Genre") ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
            }
        val actors = doc.select(".gmr-moviedata [itemprop='actors'] a, .gmr-moviedata a[href*='/cast/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val score = doc.selectFirst("[itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()
        val trailer = doc.select("a.gmr-trailer-popup[href], iframe[src*='youtube.com/embed/']")
            .firstNotNullOfOrNull { el ->
                val src = el.attr("href").ifBlank { el.attr("src") }
                Regex("""(?:youtube\.com/(?:watch\?v=|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})""")
                    .find(src)?.groupValues?.getOrNull(1)
            }?.let { "https://www.youtube.com/watch?v=$it" }

        val recommendations = doc.select(cardSelector)
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
            .filterNot { it.url == pageUrl }

        val episodeEls = doc.select(".gmr-listseries a[href*='detail.php?id=']")
            .filterNot { it.text().contains("All Episodes", ignoreCase = true) }
        val isSeries = episodeEls.isNotEmpty() || tags.any {
            it.equals("Ongoing", true) || it.equals("Completed", true)
        }
        val tmdbHints = listOfNotNull(
            metaValue("Country"),
            metaValue("Negara"),
            metaValue("Network")
        ) + doc.select(".gmr-moviedata a[href*='/country/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }

        val response = if (isSeries) {
            val episodes = episodeEls.mapIndexedNotNull { idx, a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapIndexedNotNull null
                val label = a.text().trim()
                val seMatch = Regex("""S(\d+)\s*Eps?\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                val epOnly = Regex("""Eps?(?:isode)?\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                val sNum = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val eNum = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: epOnly?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (idx + 1)
                newEpisode(epUrl) {
                    this.name = label.ifBlank { "Episode $eNum" }
                    this.season = sNum
                    this.episode = eNum
                }
            }.distinctBy { it.data }
                .sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
                .ifEmpty {
                    listOf(newEpisode(pageUrl) { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
                }

            newTvSeriesLoadResponse(title, pageUrl, TvType.AsianDrama, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = tmdbHints.distinct())
        return response
    }

    private fun collectIframes(doc: Document): List<String> =
        doc.select("iframe[src], iframe[data-src]")
            .mapNotNull { el ->
                val raw = el.attr("src").ifBlank { el.attr("data-src") }.trim()
                if (raw.isBlank() || raw.contains("youtube.com", true) || raw.contains("youtu.be", true)) {
                    null
                } else {
                    fixUrlNull(raw)
                }
            }

    private fun normalizeAbyssUrl(embedUrl: String): String {
        val vSlug = Regex("""playhydrax\.com/\?v=([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(embedUrl)?.groupValues?.getOrNull(1)
        if (!vSlug.isNullOrBlank()) return "https://player.abyssplayer.com/$vSlug"
        return embedUrl.replace("playhydrax.com", "player.abyssplayer.com", ignoreCase = true)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 20L).document
        val embeds = linkedSetOf<String>()
        embeds.addAll(collectIframes(doc))

        val tabUrls = doc.select(".muvipro-player-tabs a[href]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filter { it != data }
            .distinct()
            .take(6)
        for (tabUrl in tabUrls) {
            runCatching {
                val tabDoc = app.get(tabUrl, headers = headers + ("Referer" to data), timeout = 15L).document
                embeds.addAll(collectIframes(tabDoc))
            }
        }

        if (embeds.isEmpty()) {
            throw ErrorLoadingException("Tidak ada pemutar di halaman $name ini.")
        }

        var foundAny = false
        val seenUrls = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = { link ->
            if (seenUrls.add(link.url)) {
                foundAny = true
                callback(link)
            }
        }
        val seenSubs = mutableSetOf<String>()
        val dedupSubs: (SubtitleFile) -> Unit = { sub ->
            if (seenSubs.add(sub.url)) subtitleCallback(sub)
        }

        for (src in embeds) {
            runCatching {
                when {
                    src.contains("abyssplayer", true) || src.contains("hydrax", true) ||
                        src.contains("abyss.to", true) || src.contains("playhydrax", true) ->
                        extractAbyss(src, data, dedupSubs, counting)
                    else -> {
                        val before = seenUrls.size
                        loadExtractor(src, data, dedupSubs, counting)
                        if (seenUrls.size == before) {
                            extractPackedMedia(src, data, counting)
                        }
                    }
                }
            }
        }
        if (!foundAny) {
            throw ErrorLoadingException("Tautan putar $name gagal diambil dari pemutar.")
        }
        return true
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
            val normEmbed = normalizeAbyssUrl(embedUrl)
            val page = app.get(normEmbed, headers = headers + mapOf("Referer" to refererUrl), timeout = 12L).text
            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(page)?.groupValues?.getOrNull(1) ?: return false
            extractAbyssSubtitles(enc, subtitleCallback)
            val decHeaders = mapOf(
                "User-Agent" to userAgent,
                "Accept" to "*/*",
                "Content-Type" to "application/json",
                "Origin" to "https://playhydrax.com",
                "Referer" to "https://playhydrax.com/"
            )
            val decRes = runCatching {
                app.post(
                    "https://enc-dec.app/api/dec-abyss",
                    headers = decHeaders,
                    json = JsonAsString(JSONObject().put("text", enc).toString()),
                    timeout = 10L
                ).text
            }.getOrNull().orEmpty()
            val decJson0 = runCatching { JSONObject(decRes) }.getOrNull() ?: return false
            var resultObj = decJson0.optJSONObject("result")
            if (resultObj == null || decJson0.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc) ?: return false
                val decRes2 = runCatching {
                    app.post(
                        "https://enc-dec.app/api/dec-abyss",
                        headers = decHeaders,
                        json = JsonAsString(JSONObject().put("text", sanitizedEnc).toString()),
                        timeout = 10L
                    ).text
                }.getOrNull().orEmpty()
                resultObj = runCatching { JSONObject(decRes2).optJSONObject("result") }.getOrNull()
            }
            val sources = resultObj?.optJSONArray("sources") ?: return false
            val embedOrigin = runCatching {
                URI(normEmbed).let { "${it.scheme}://${it.host}/" }
            }.getOrDefault("https://abyssplayer.com/")
            var any = false
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type")
                val quality = when {
                    type.contains("2160") -> Qualities.P2160.value
                    type.contains("1440") -> Qualities.P1440.value
                    type.contains("1080") -> Qualities.P1080.value
                    type.contains("720") -> Qualities.P720.value
                    type.contains("480") -> Qualities.P480.value
                    type.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                any = true
                callback(
                    newExtractorLink("HydraX", "HydraX $type", srcUrl, type = ExtractorLinkType.VIDEO) {
                        this.quality = quality
                        this.referer = embedOrigin
                        this.headers = mapOf("Referer" to embedOrigin, "User-Agent" to userAgent, "Accept" to "*/*")
                    }
                )
            }
            any
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun extractAbyssSubtitles(enc: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val rawBytes = Base64.decode(enc, Base64.DEFAULT)
            val json = JSONObject(String(rawBytes, Charsets.ISO_8859_1))
            val md5Id = json.optString("md5_id")
            if (md5Id.isBlank()) return
            val subs = json.optJSONObject("config")?.optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val subObj = subs.optJSONObject(i) ?: continue
                val slug = subObj.optString("slug")
                if (slug.isBlank()) continue
                val subType = subObj.optString("type", "srt").ifBlank { "srt" }
                val rawLang = subObj.optString("lang", "id").ifBlank { "id" }
                val label = when (rawLang.lowercase()) {
                    "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                    "en", "eng", "english" -> "English"
                    "ms", "may", "malay" -> "Malay"
                    else -> rawLang
                }
                subtitleCallback(
                    newSubtitleFile(label, "https://cdn.iamcdn.net/subtitle/$md5Id/$slug.$subType")
                )
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun emitM3u8Safely(
        sourceName: String,
        url: String,
        referer: String,
        reqHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val text = runCatching {
            app.get(url, headers = reqHeaders, timeout = 6L).text
        }.getOrNull().orEmpty()
        if (text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)) {
            val maxRes = Regex("""RESOLUTION=\d+x(\d+)""").findAll(text)
                .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            val quality = when {
                maxRes >= 2160 -> Qualities.P2160.value
                maxRes >= 1440 -> Qualities.P1440.value
                maxRes >= 1080 -> Qualities.P1080.value
                maxRes >= 720 -> Qualities.P720.value
                maxRes >= 480 -> Qualities.P480.value
                maxRes >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            callback(
                newExtractorLink(sourceName, sourceName, url, type = ExtractorLinkType.M3U8) {
                    this.quality = quality
                    this.referer = referer
                    this.headers = reqHeaders
                }
            )
        } else {
            M3u8Helper.generateM3u8(sourceName, url, referer = referer, headers = reqHeaders)
                .filterNot { it.url.contains("iframes-", ignoreCase = true) }
                .forEach(callback)
        }
    }

    private suspend fun extractPackedMedia(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = runCatching {
            app.get(embedUrl, headers = headers + mapOf("Referer" to refererUrl), timeout = 12L).text
        }.getOrNull() ?: return
        val combined = buildString {
            append(html)
            Regex("""eval\(function\(p,a,c,k,e,[dr]\)\{[\s\S]*?\.split\('\|'\)(?:,0,\{\})?\)\)""")
                .findAll(html).forEach { m ->
                    unpackPacker(m.value)?.let { append('\n').append(it) }
                }
        }.replace("\\/", "/")
        val origin = runCatching { URI(embedUrl).let { "${it.scheme}://${it.host}" } }.getOrDefault(embedUrl)
        val urls = Regex("""https?://[^"'\\\s<>]+?(?:\.m3u8|\.mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
            .findAll(combined).map { it.value }
            .filterNot {
                val lower = it.lowercase()
                lower.contains("test-videos.co.uk") ||
                    lower.contains("bigbuckbunny") ||
                    lower.contains("iframes-")
            }
            .distinct().take(4).toList()
        val reqHeaders = buildMap {
            put("Referer", "$origin/")
            if (!origin.contains("morencius", ignoreCase = true)) {
                put("Origin", origin)
            }
            put("User-Agent", userAgent)
            put("Accept", "*/*")
        }
        for (url in urls) {
            if (url.contains(".m3u8", true)) {
                emitM3u8Safely(name, url, "$origin/", reqHeaders, callback)
            } else {
                callback(
                    newExtractorLink(name, name, url, type = ExtractorLinkType.VIDEO) {
                        this.quality = Qualities.Unknown.value
                        this.referer = "$origin/"
                        this.headers = reqHeaders
                    }
                )
            }
        }
    }

    private fun unpackPacker(packed: String): String? {
        val match = Regex(
            """\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(packed) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val symtab = match.groupValues[4].split('|')
        if (radix < 2 || radix > 62) return null
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun parseToken(token: String): Int {
            var num = 0
            for (ch in token) {
                val idx = alphabet.indexOf(ch)
                if (idx < 0 || idx >= radix) return -1
                num = num * radix + idx
            }
            return num
        }
        return Regex("""\b\w+\b""").replace(payload) { mr ->
            val idx = parseToken(mr.value)
            if (idx in symtab.indices && symtab[idx].isNotEmpty()) symtab[idx] else mr.value
        }
    }
}
