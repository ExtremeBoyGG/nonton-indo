package com.indo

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
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class CGVindo : MainAPI() {
    override var mainUrl = "https://cgvindo.bond"
    override var name = "CGVindo"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "drama-korea/" to "Drama Korea",
        "drama-china/" to "Drama China",
        "tv/" to "TV Series",
        "west-series/" to "West Series"
    )

    private fun pageUrl(data: String, page: Int): String {
        val pagePart = if (page <= 1) "" else "page/$page/"
        return if (data.isEmpty() || data.startsWith("?")) "$mainUrl/$pagePart$data" else "$mainUrl/$data$pagePart"
    }

    private val cardSelector = "article.item-infinite, article.item, #gmr-main-load article, .gmr-box-content article"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers, timeout = 15L).document
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 15L).document
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^(?:Permalink (?:ke|to):|Nonton(?: Film)?)\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return fixUrlNull(src)
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("h2.entry-title a, .entry-title a, .content-thumbnail a, a[href]") ?: return null
        val rawHref = fixUrlNull(linkEl.attr("href")) ?: return null
        if (!rawHref.contains("cgvindo", ignoreCase = true)) return null
        // Pencarian WordPress CGVindo sering membuang prefiks /tv/ pada serial,
        // sehingga URL tanpa /tv/ me-redirect ke homepage LK21.
        val href = if (
            !rawHref.contains("/tv/") &&
            !rawHref.contains("/eps/") &&
            Regex("""-season-\d+""", RegexOption.IGNORE_CASE).containsMatchIn(rawHref)
        ) {
            val slug = rawHref.trimEnd('/').substringAfterLast('/')
            "$mainUrl/tv/$slug/"
        } else {
            rawHref
        }

        val rawTitle = element.selectFirst(".entry-title a, .entry-title")?.text()?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: element.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.selectFirst(".content-thumbnail img, img")?.imageUrl()
        val score = element.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val quality = element.selectFirst(".gmr-quality-item a, .gmr-quality-item")?.text()?.trim()
        val isSeries = href.contains("/tv/") || href.contains("/eps/") ||
            element.selectFirst(".gmr-numbeps") != null || element.text().contains("Eps:")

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
        var res = app.get(url, headers = headers, timeout = 15L)
        var doc = res.document
        var activeUrl = res.url.ifBlank { url }

        // Bila URL tanpa /tv/ me-redirect ke homepage situs lain (mis. LK21),
        // coba ulang dengan prefiks /tv/<slug>/.
        val redirectedOff = !activeUrl.contains("cgvindo", ignoreCase = true) ||
            doc.selectFirst("h1")?.text()?.trim().equals("LK21", ignoreCase = true)
        if (redirectedOff && !url.contains("/tv/") && !url.contains("/eps/")) {
            val slug = url.substringBefore("?").trimEnd('/').substringAfterLast('/')
            if (slug.isNotBlank()) {
                val tvUrl = "$mainUrl/tv/$slug/"
                val retry = runCatching { app.get(tvUrl, headers = headers, timeout = 15L) }.getOrNull()
                if (retry != null && retry.url.contains("cgvindo", ignoreCase = true)) {
                    res = retry
                    doc = retry.document
                    activeUrl = retry.url
                }
            }
        }

        if (activeUrl.contains("/eps/")) {
            doc.selectFirst(".gmr-listseries a[href*='/tv/'], a[href*='/tv/'].button")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?.let { seriesUrl -> runCatching { app.get(seriesUrl, headers = headers, timeout = 15L).document }.getOrNull() }
                ?.let { doc = it }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
        if (rawTitle.equals("LK21", ignoreCase = true) || !activeUrl.contains("cgvindo", ignoreCase = true)) {
            throw ErrorLoadingException("Halaman CGVindo tidak ditemukan (redirect ke homepage).")
        }
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("figure.pull-left img, .gmr-movie-data img, .content-thumbnail img")?.imageUrl()
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.let { fixUrlNull(it) }
        val plot = doc.select(".entry-content[itemprop=description] p, .entry-content p")
            .map { it.text().trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("Download", ignoreCase = true) }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
        val score = doc.selectFirst("[itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()
        val year = doc.selectFirst(".gmr-moviedata time, .gmr-moviedata a[href*='/year/']")?.text()
            ?.let { Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val tags = doc.select(".gmr-moviedata a[href*='/genre/' i], .gmr-moviedata a[rel='category tag']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val actors = doc.select(".gmr-moviedata [itemprop='actors'] a, .gmr-moviedata a[href*='/cast/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val trailer = doc.selectFirst("a.gmr-trailer-popup[href], a[href*='youtube.com/watch']")?.attr("href")
        val recommendations = doc.select(".gmr-related-post article, #gmr-related article")
            .mapNotNull { toSearchResponse(it) }.distinctBy { it.url }.filterNot { it.url.trimEnd('/') == url.trimEnd('/') }

        val episodeLinks = doc.select(".gmr-listseries a[href*='/eps/']")
        val isSeries = activeUrl.contains("/tv/") || activeUrl.contains("/eps/") || episodeLinks.isNotEmpty()
        val tmdbHints = tags + doc.select(".gmr-moviedata a[href*='/country/' i], .gmr-moviedata a[href*='/negara/' i], .gmr-moviedata a[href*='/network/' i]")
            .map { it.text().trim() }.filter { it.isNotBlank() }

        val response = if (isSeries) {
            val episodes = episodeLinks.mapIndexedNotNull { index, a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapIndexedNotNull null
                val label = a.text().trim()
                val sMatch = Regex("""S(\d+)\s*Eps?\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                val urlMatch = Regex("""season-(\d+)-episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)
                val epOnly = Regex("""Eps?(?:isode)?\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                newEpisode(epUrl) {
                    this.name = label.ifBlank { "Episode ${index + 1}" }
                    this.season = sMatch?.groupValues?.get(1)?.toIntOrNull()
                        ?: urlMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    this.episode = sMatch?.groupValues?.get(2)?.toIntOrNull()
                        ?: urlMatch?.groupValues?.get(2)?.toIntOrNull()
                        ?: epOnly?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1)
                }
            }
            val finalEpisodes = if (episodes.isNotEmpty()) {
                episodes
            } else if (iframesOf(doc).isNotEmpty()) {
                listOf(newEpisode(activeUrl) { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
            } else {
                throw ErrorLoadingException("Belum ada episode yang diunggah di CGVindo untuk $title.")
            }

            newTvSeriesLoadResponse(title, url, TvType.AsianDrama, finalEpisodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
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
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = tmdbHints)
        return response
    }

    private fun iframesOf(doc: Document): List<String> {
        return doc.select(
            ".gmr-embed-responsive iframe, .gmr-pagi-player iframe, #muvipro_player_content_id iframe, iframe[src*='playsobat']"
        )
            .mapNotNull { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }) }
            .filter { it.startsWith("http") && !it.contains("youtube.com") }
    }

    private suspend fun extractPlaysobat(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val html = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "$mainUrl/"
                )
            ).text

            val escapedPayload = Regex("""window\.payload\s*=\s*"((?:[^"\\]|\\.)+)"""")
                .find(html)?.groupValues?.getOrNull(1) ?: return
            val payloadStr = JSONObject("""{"v":"$escapedPayload"}""").getString("v")
            val payloadObj = JSONObject(payloadStr)
            val ivBase64 = payloadObj.optString("iv").ifBlank { return }
            val dataBase64 = payloadObj.optString("data").ifBlank { return }

            val keyBytes = PLAYSOBAT_KEY.toByteArray(Charsets.UTF_8)
            val ivBytes = android.util.Base64.decode(ivBase64, android.util.Base64.DEFAULT)
            val cipherBytes = android.util.Base64.decode(dataBase64, android.util.Base64.DEFAULT)

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
            val decrypted = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            val playerJson = JSONObject(decrypted)

            val entries = mutableListOf<Pair<String, String>>()
            val keys = playerJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val rawUrl = playerJson.optString(key).trim()
                if (rawUrl.isBlank()) continue
                val targetUrl = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
                if (targetUrl.startsWith("http")) {
                    entries.add(key to targetUrl)
                }
            }

            val sortedEntries = entries.sortedBy { (key, target) ->
                val upper = key.uppercase()
                when {
                    upper.contains("HYDRAX") || target.contains("abyssplayer") || target.contains("playhydrax") -> 0
                    upper.contains("DIRECT") -> 1
                    upper.contains("VIDHIDE") || target.contains("vidhide") || target.contains("dintezuvio") -> 2
                    else -> 3
                }
            }

            val playsobatOrigin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1)
                ?: "https://playsobat.xyz"

            for ((key, targetUrl) in sortedEntries) {
                runCatching {
                    val upper = key.uppercase()
                    when {
                        upper.contains("HYDRAX") || targetUrl.contains("abyssplayer") ||
                            targetUrl.contains("playhydrax") || targetUrl.contains("abysscdn") -> {
                            extractAbyss(targetUrl, "$playsobatOrigin/", subtitleCallback, callback)
                        }
                        upper.contains("DIRECT") -> {
                            val isM3u8 = targetUrl.contains(".m3u8", ignoreCase = true)
                            callback(
                                newExtractorLink(
                                    name,
                                    "$name Direct",
                                    targetUrl,
                                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "$playsobatOrigin/"
                                    this.headers = mapOf("Referer" to "$playsobatOrigin/", "Origin" to playsobatOrigin, "User-Agent" to userAgent, "Accept" to "*/*")
                                }
                            )
                        }
                        upper.contains("VIDHIDE") || targetUrl.contains("vidhide") ||
                            targetUrl.contains("morencius") || targetUrl.contains("minochinos") ||
                            targetUrl.contains("dintezuvio") -> {
                            var vidhideFound = false
                            extractVidhide(targetUrl, "$playsobatOrigin/") {
                                vidhideFound = true
                                callback(it)
                            }
                            if (!vidhideFound) {
                                loadExtractor(targetUrl, "$playsobatOrigin/", subtitleCallback, callback)
                            }
                        }
                        else -> {
                            loadExtractor(targetUrl, "$playsobatOrigin/", subtitleCallback, callback)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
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
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = SecretKeySpec(keyBytes, "AES")
            val ivSpec = IvParameterSpec(ivBytes)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val decryptedJsonStr = String(cipher.doFinal(mediaBytes), Charsets.UTF_8)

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
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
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
        return try {
            val areq = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to refererUrl
                )
            ).text

            val enc = Regex("""(?:const|var|let)\s+datas\s*=\s*["']([^"']*)["']""")
                .find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            val decHeaders = mapOf(
                "User-Agent" to userAgent,
                "Content-Type" to "application/json",
                "Origin" to "https://playhydrax.com",
                "Referer" to "https://playhydrax.com/"
            )

            val jsonPayload = JSONObject().put("text", enc).toString()
            var decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = decHeaders,
                json = JsonAsString(jsonPayload),
                timeout = 10L
            ).text

            var decJson = JSONObject(decRes)
            var result = decJson.optJSONObject("result")
            if (result == null || decJson.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) {
                    val sanitizedPayload = JSONObject().put("text", sanitizedEnc).toString()
                    decRes = app.post(
                        "https://enc-dec.app/api/dec-abyss",
                        headers = decHeaders,
                        json = JsonAsString(sanitizedPayload),
                timeout = 10L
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
                    "HydraX",
                    "HydraX $type",
                    srcUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = q
                    this.referer = "https://abyssplayer.com/"
                    // JANGAN kirim header Origin ke sssrr.org/sora/...: server menjawab HTTP 404!
                    this.headers = mapOf("Referer" to "https://abyssplayer.com/", "User-Agent" to userAgent, "Accept" to "*/*")
                }
                parsedSources.add(Pair(link, q))
            }

            var found = false
            parsedSources.sortedByDescending { it.second }.forEach { (link, _) ->
                callback(link)
                found = true
            }
            found
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun extractVidhide(url: String, referer: String, callback: (ExtractorLink) -> Unit) {
        try {
            val html = app.get(url, referer = referer, timeout = 12L).text
            val packed = Regex(
                """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)\s*\{[\s\S]*?\}\s*\(\s*'((?:[^'\\]|\\.)*+)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'([^']+)'\s*\.split\s*\(\s*'\|\s*'\s*\)\s*\)""",
                RegexOption.IGNORE_CASE
            ).find(html) ?: return

            val encoded = packed.groupValues[1]
            val radix = packed.groupValues[2].toIntOrNull() ?: return
            val count = packed.groupValues[3].toIntOrNull() ?: return
            val dictionary = packed.groupValues[4].split("|")

            var result = encoded
            for (i in (count - 1) downTo 0) {
                val replacement = dictionary.getOrNull(i)
                if (!replacement.isNullOrEmpty()) {
                    val word = i.toString(radix)
                    result = result.replace(Regex("\\b" + Regex.escape(word) + "\\b"), replacement)
                }
            }

            val m3u8Url = Regex("""['"]file['"]\s*:\s*['"]((?:[^'"]|\\.)*+)['"]""")
                .find(result)?.groupValues?.getOrNull(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(result)?.value
                ?: return

            val vhHeaders = mapOf("Referer" to url, "User-Agent" to userAgent, "Accept" to "*/*")
            val hasSplitAudio = runCatching {
                app.get(m3u8Url, headers = vhHeaders, timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val links = if (hasSplitAudio) emptyList() else runCatching {
                M3u8Helper.generateM3u8(
                    source = "VidHide",
                    streamUrl = m3u8Url,
                    referer = url,
                    headers = vhHeaders
                )
            }.getOrDefault(emptyList())
            if (links.isNotEmpty()) {
                links.forEach { callback(it) }
            } else {
                callback(
                    newExtractorLink("VidHide", "VidHide", m3u8Url, type = ExtractorLinkType.M3U8) {
                        this.referer = url
                        this.headers = vhHeaders
                    }
                )
            }
        } catch (_: Exception) {
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 15L).document
        val embeds = linkedSetOf<String>()
        embeds.addAll(iframesOf(doc))

        doc.select(".muvipro-player-tabs a[href]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filter { it.contains("player=") && it != data }
            .distinct()
            .forEach { tabUrl ->
                runCatching { embeds.addAll(iframesOf(app.get(tabUrl, headers = headers).document)) }
            }

        var found = false
        val seenUrls = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = {
            if (seenUrls.add(it.url)) { found = true; callback(it) }
        }

        for (embed in embeds) {
            runCatching {
                when {
                    embed.contains("playsobat") -> extractPlaysobat(embed, subtitleCallback, counting)
                    embed.contains("abyssplayer") || embed.contains("hydrax") || embed.contains("abysscdn") ->
                        extractAbyss(embed, data, subtitleCallback, counting)
                    embed.contains("morencius") || embed.contains("minochinos") || embed.contains("vidhide") -> {
                        var vhFound = false
                        extractVidhide(embed, "$mainUrl/") {
                            vhFound = true
                            counting(it)
                        }
                        if (!vhFound) loadExtractor(embed, data, subtitleCallback, counting)
                    }
                    else -> loadExtractor(embed, data, subtitleCallback, counting)
                }
            }
        }
        return found
    }

    companion object {
        private const val PLAYSOBAT_KEY = "96fb393f57087e9333cc067bf4aa378e"
    }
}

