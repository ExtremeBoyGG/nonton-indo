package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.network.CloudflareKiller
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

// DrakorID Hijau (indo.drakor-id.top, tema Muvipro WordPress).
// Server pemutar tersedia lewat tab ?player=1/2/3 (byseqekaho, vidmoly, my3cloud/DoodStream).
class DrakorIDTop : MainAPI() {
    override var mainUrl = "https://indo.drakor-id.top"
    override var name = "DrakorID Hijau"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime
    )

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    private val cfKiller = CloudflareKiller()

    private fun isChallengeHtml(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("just a moment") ||
            lower.contains("challenges.cloudflare.com") ||
            lower.contains("cf-chl") ||
            lower.contains("attention required")
    }

    private suspend fun fetchDoc(url: String, reqHeaders: Map<String, String> = headers): Document {
        var lastError: Exception? = null
        repeat(2) {
            try {
                val res = app.get(url, headers = reqHeaders, timeout = 20L)
                if (!isChallengeHtml(res.text)) return res.document
            } catch (e: Exception) {
                lastError = e
            }
        }
        val solved = runCatching {
            app.get(url, headers = reqHeaders, interceptor = cfKiller, timeout = 30L)
        }.getOrNull()
        if (solved != null && !isChallengeHtml(solved.text)) return solved.document
        throw ErrorLoadingException(
            "$name tidak menjawab stabil" + (lastError?.message?.let { ": $it" } ?: "")
        )
    }

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "tv/" to "Serial TV",
        "genre/drama/" to "Drama",
        "genre/romance/" to "Romance",
        "genre/action/" to "Action",
        "genre/comedy/" to "Comedy",
        "genre/thriller/" to "Thriller",
        "genre/mystery/" to "Mystery",
        "genre/fantasy/" to "Fantasy",
        "genre/crime/" to "Crime",
        "country/korea/" to "Korea",
        "country/china/" to "China",
        "country/japan/" to "Jepang"
    )

    private fun pageUrl(data: String, page: Int): String {
        val pagePart = if (page <= 1) "" else "page/$page/"
        return "$mainUrl/$data$pagePart"
    }

    private val cardSelector = "article.item"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetchDoc(pageUrl(request.data, page))
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server. Coba lagi sebentar lagi.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^(?:Permalink (?:ke|to):|Nonton(?: Film)?)\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .replace(Regex("""\s+Season\s*\d+\s+Complete.*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return cleanPoster(fixUrlNull(src))
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("h2.entry-title a, .entry-title a, .content-thumbnail a") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val titleEl = element.selectFirst(".entry-title a")
        val textTitle = titleEl?.text()?.trim()?.ifBlank { null }
        val rawTitle = if (textTitle != null && (textTitle.endsWith("…") || textTitle.endsWith("..."))) {
            titleEl.attr("title").trim().ifBlank { null }
                ?: linkEl.attr("title").trim().ifBlank { null }
                ?: textTitle
        } else {
            textTitle ?: linkEl.attr("title").trim().ifBlank { null }
        } ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val poster = element.selectFirst(".content-thumbnail img, img")?.imageUrl()
        val score = element.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        val year = yearOf(rawTitle)
        val isSeries = href.contains("/tv/") || href.contains("/eps/")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = cleanPoster(doc.selectFirst("meta[property='og:image']")?.attr("content"))
            ?: doc.selectFirst(".gmr-movie-data img, figure.pull-left img")?.imageUrl()
        val plot = doc.selectFirst(".entry-content[itemprop=description], .entry-content")
            ?.text()?.trim()?.ifBlank { null }
        val meta = doc.select(".gmr-moviedata").map { it.text().trim() }
        fun metaValue(label: String): String? = meta.firstOrNull {
            it.startsWith("$label:", ignoreCase = true)
        }?.substringAfter(":")?.trim()?.ifBlank { null }
        val year = metaValue("Tahun")?.toIntOrNull()
            ?: metaValue("Year")?.toIntOrNull()
            ?: yearOf(rawTitle)
        val duration = (metaValue("Durasi") ?: metaValue("Duration"))?.let { parseDuration(it) }
        val tags = (metaValue("Genre") ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val actors = (metaValue("Pemain") ?: metaValue("Cast") ?: "").split(",")
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val score = doc.selectFirst("[itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()
        val trailer = doc.select("a.gmr-trailer-popup[href], iframe[src*='youtube.com/embed/']")
            .firstNotNullOfOrNull { el ->
                val href = el.attr("href").ifBlank { el.attr("src") }
                Regex("""(?:youtube\.com/(?:watch\?v=|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})""")
                    .find(href)?.groupValues?.getOrNull(1)
            }?.let { "https://www.youtube.com/watch?v=$it" }
        val recommendations = doc.select(cardSelector)
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }

        val episodeLinks = doc.select(".gmr-listseries a[href*='/eps/'], a[href*='/eps/']")
            .mapNotNull { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                val m = Regex("""(?:season-(\d+)-)?episode-(\d+)""", RegexOption.IGNORE_CASE).find(href)
                    ?: Regex("""S(\d+)\s*Eps?\s*(\d+)""", RegexOption.IGNORE_CASE).find(a.text())
                    ?: return@mapNotNull null
                val s = m.groupValues[1].toIntOrNull() ?: 1
                val e = m.groupValues[2].toIntOrNull()
                Triple(href, s, e)
            }
            .distinctBy { it.first }
            .sortedWith(compareBy({ it.second }, { it.third ?: 0 }))
        val isSeries = url.contains("/tv/") || url.contains("/eps/") || episodeLinks.isNotEmpty()

        val response = if (isSeries) {
            val episodes = if (episodeLinks.isNotEmpty()) {
                episodeLinks.map { (href, season, ep) ->
                    newEpisode(href) {
                        this.name = "Episode ${ep ?: ""}".trim()
                        this.season = season
                        this.episode = ep
                    }
                }
            } else {
                listOf(newEpisode(url) { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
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
            newMovieLoadResponse(title, url, TvType.Movie, url) {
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
        val tmdbHints = listOfNotNull(
            metaValue("Country"),
            metaValue("Negara"),
            metaValue("Network"),
            doc.selectFirst("meta[name='description']")?.attr("content"),
            doc.selectFirst("meta[property='og:description']")?.attr("content")
        )
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = tmdbHints)
        return response
    }

    private fun parseDuration(text: String): Int? {
        val hours = Regex("""(\d+)\s*(?:hr|jam)\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*(?:mins?|menit)\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchDoc(data)
        val embeds = mutableListOf<String>()

        fun collectIframes(d: Document) {
            d.select("iframe[src], iframe[data-src]").forEach { el ->
                val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
                if (src.isNotBlank() && !src.contains("youtube.com") && !src.contains("youtu.be")) {
                    fixUrlNull(src)?.let { embeds.add(it) }
                }
            }
        }
        collectIframes(doc)

        // Tab ?player=2, ?player=3, dst.
        val tabUrls = doc.select(".muvipro-player-tabs a[href*='player=']")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .distinct()
            .take(5)
        for (tabUrl in tabUrls) {
            runCatching { collectIframes(fetchDoc(tabUrl, headers + ("Referer" to data))) }
        }

        // Cadangan AJAX tema Muvipro (action=muvipro_player_content).
        val postId = doc.selectFirst("#muvipro_player_content_id")?.attr("data-id")?.trim()?.ifBlank { null }
        if (postId != null) {
            for (tab in listOf("p1", "p2", "p3", "p4", "p5")) {
                val html = runCatching {
                    app.post(
                        "$mainUrl/wp-admin/admin-ajax.php",
                        headers = headers + mapOf("Referer" to data, "X-Requested-With" to "XMLHttpRequest"),
                        data = mapOf("action" to "muvipro_player_content", "tab" to tab, "post_id" to postId),
                        timeout = 20L
                    ).text
                }.getOrNull() ?: continue
                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(html).forEach { m ->
                        fixUrlNull(m.groupValues[1].trim())?.let { embeds.add(it) }
                    }
            }
        }

        val uniqueEmbeds = embeds.filterNot { it.contains("youtube.com") || it.contains("youtu.be") }.distinct()
        if (uniqueEmbeds.isEmpty()) {
            throw ErrorLoadingException("Tidak ada pemutar di halaman $name ini.")
        }

        var foundAny = false
        val seenLinks = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = { link ->
            if (seenLinks.add(link.url)) {
                foundAny = true
                callback(link)
            }
        }
        val seenSubs = mutableSetOf<String>()
        val dedupSubs: (SubtitleFile) -> Unit = { sub ->
            if (seenSubs.add(sub.url)) subtitleCallback(sub)
        }

        for (src in uniqueEmbeds) {
            runCatching {
                when {
                    src.contains("abyssplayer") || src.contains("hydrax") ||
                        src.contains("abyss.to") || src.contains("playhydrax") ->
                        extractAbyss(src, data, dedupSubs, counting)
                    src.contains("voe.sx") || src.contains("voe-") ||
                        src.contains("allisonargueworker") -> {
                        val ok = extractVoe(src, data, counting)
                        if (!ok) {
                            loadExtractor(src, data, dedupSubs, counting)
                        }
                    }
                    src.contains("my3cloud.com") -> {
                        val before = foundAny
                        loadExtractor(src, data, dedupSubs, counting)
                        if (!before && !foundAny) {
                            val id = src.substringAfterLast("/e/").substringBefore("?")
                            if (id.isNotBlank()) {
                                loadExtractor("https://dood.li/e/$id", data, dedupSubs, counting)
                            }
                        }
                    }
                    else -> {
                        val before = foundAny
                        loadExtractor(src, data, dedupSubs, counting)
                        if (!before && !foundAny) {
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
            val normEmbed = embedUrl.replace("playhydrax.com", "abyssplayer.com")
            val page = app.get(normEmbed, headers = headers + mapOf("Referer" to refererUrl), timeout = 20L).text
            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(page)?.groupValues?.getOrNull(1) ?: return false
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
            val embedOrigin = runCatching {
                URI(embedUrl).let { "${it.scheme}://${it.host}/" }
            }.getOrDefault("https://abyssplayer.com/")
            var any = false
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type")
                val quality = when {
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

    // Dekode VOE: redirect -> <script type="application/json"> -> ROT13 ->
    // hapus junk -> base64 -> char-3 -> reverse -> base64 -> JSON.
    // Master HLS VOE memakai trek audio terpisah (#EXT-X-MEDIA:TYPE=AUDIO),
    // sehingga wajib dikirim sebagai URL master.m3u8 utuh agar ada suaranya.
    private suspend fun extractVoe(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            var html = app.get(
                embedUrl,
                headers = headers + mapOf("Referer" to refererUrl),
                timeout = 20L
            ).text
            var finalUrl = embedUrl
            val redir = Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""")
                .find(html)?.groupValues?.getOrNull(1)
            if (redir != null) {
                finalUrl = redir
                html = app.get(
                    redir,
                    headers = headers + mapOf("Referer" to embedUrl),
                    timeout = 20L
                ).text
            }
            val jsonTag = Regex(
                """<script\s+type="application/json"[^>]*>([\s\S]*?)</script>""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)?.trim() ?: return false
            val encoded = org.json.JSONArray(jsonTag).optString(0)
            if (encoded.isBlank()) return false
            val rot13 = buildString(encoded.length) {
                for (c in encoded) {
                    append(
                        when (c) {
                            in 'A'..'Z' -> ('A'.code + (c.code - 'A'.code + 13) % 26).toChar()
                            in 'a'..'z' -> ('a'.code + (c.code - 'a'.code + 13) % 26).toChar()
                            else -> c
                        }
                    )
                }
            }
            val stripped = rot13.replace(Regex("""(@\$|\^\^|~@|%\?|\*~|!!|#&)"""), "")
            val step1 = String(Base64.decode(stripped, Base64.DEFAULT), Charsets.UTF_8)
            val shifted = buildString(step1.length) {
                for (c in step1) append((c.code - 3).toChar())
            }.reversed()
            val decoded = String(Base64.decode(shifted, Base64.DEFAULT), Charsets.UTF_8)
            val json = JSONObject(decoded)
            val origin = runCatching {
                URI(finalUrl).let { "${it.scheme}://${it.host}" }
            }.getOrDefault("https://voe.sx")
            val linkHeaders = mapOf(
                "Referer" to "$origin/",
                "Origin" to origin,
                "User-Agent" to userAgent,
                "Accept" to "*/*"
            )
            var emitted = false
            val hls = json.optString("source").ifBlank { null }
            if (hls != null && hls.startsWith("http")) {
                emitM3u8Safely("VOE", hls, "$origin/", linkHeaders, callback)
                emitted = true
            }
            val mp4 = json.optString("direct_access_url").ifBlank { null }
            if (mp4 != null && mp4.startsWith("http")) {
                callback(
                    newExtractorLink("VOE MP4", "VOE MP4", mp4, type = ExtractorLinkType.VIDEO) {
                        this.quality = Qualities.P720.value
                        this.referer = "$origin/"
                        this.headers = linkHeaders
                    }
                )
                emitted = true
            }
            emitted
        } catch (_: Exception) {
            false
        }
    }

    // Jika master playlist memakai #EXT-X-MEDIA:TYPE=AUDIO (audio terpisah),
    // kirim master.m3u8 utuh ke ExoPlayer supaya trek video & audio tetap menyatu.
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
            app.get(embedUrl, headers = headers + mapOf("Referer" to refererUrl), timeout = 20L).text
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
        val reqHeaders = mapOf(
            "Referer" to "$origin/", "Origin" to origin, "User-Agent" to userAgent, "Accept" to "*/*"
        )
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
