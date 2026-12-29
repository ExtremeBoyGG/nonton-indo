package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

// KawanFilm21 (web.kawanfilm21.co, tema Muvipro WordPress).
// Katalog situs ditampilkan apa adanya, tanpa penyaringan kategori.
// Pemutar dimuat lewat AJAX tema (action=muvipro_player_content,
// tab p1..p5); iframe hasilnya diteruskan ke extractor, Abyss/HydraX
// diekstrak langsung. Subtitle umumnya hardsub.
class KawanFilm : MainAPI() {
    override var mainUrl = "https://web.kawanfilm21.co"
    override var name = "KawanFilm"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime
    )

    private val headers
        get() = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "tv/" to "Serial TV",
        "category/drama/" to "Drama",
        "category/action/" to "Action",
        "category/comedy/" to "Comedy",
        "category/horror/" to "Horror",
        "category/romance/" to "Romance",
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
        val doc = app.get(pageUrl(request.data, page), headers = headers, timeout = 20L).document
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog KawanFilm kosong dari server. Coba lagi sebentar lagi.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
    }

    // "Dune (2021)" -> "Dune"; tahun disimpan terpisah.
    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^(?:Permalink (?:ke|to):)\s*""", RegexOption.IGNORE_CASE), "")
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
        // Teks kartu terpotong ("…"/"..."): judul utuh ada di title attr.
        val rawTitle = if (textTitle != null &&
            (textTitle.endsWith("…") || textTitle.endsWith("..."))
        ) {
            titleEl?.attr("title")?.trim()?.ifBlank { null }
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
        val doc = app.get(url, headers = headers, timeout = 20L).document
        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = cleanPoster(doc.selectFirst("meta[property='og:image']")?.attr("content"))
        val plot = doc.selectFirst(".entry-content[itemprop=description], .entry-content")
            ?.text()?.trim()?.ifBlank { null }
        val meta = doc.select(".gmr-moviedata").map { it.text().trim() }
        fun metaValue(label: String): String? = meta.firstOrNull {
            it.startsWith("$label:", ignoreCase = true)
        }?.substringAfter(":")?.trim()?.ifBlank { null }
        val year = metaValue("Tahun")?.toIntOrNull() ?: yearOf(rawTitle)
        val duration = metaValue("Durasi")?.let { parseDuration(it) }
        val tags = metaValue("Genre")?.split(",")?.map { it.trim() }
            ?.filter { it.isNotBlank() }?.distinct() ?: emptyList()
        val actors = metaValue("Pemain")?.split(",")?.map { it.trim() }
            ?.filter { it.isNotBlank() }?.distinct() ?: emptyList()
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

        // Episode serial: tautan /eps/<slug>-season-N-episode-M/
        val episodeLinks = doc.select("a[href*='/eps/']")
            .mapNotNull { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                // "season-N-episode-M" atau cukup "episode-M" (season 1).
                val m = Regex("""(?:season-(\d+)-)?episode-(\d+)""", RegexOption.IGNORE_CASE).find(href)
                    ?: return@mapNotNull null
                Triple(href, m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toIntOrNull())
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
                listOf(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 })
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
        TmdbHelper.enrich(response, isMovie = !isSeries)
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
        val doc = app.get(data, headers = headers).document
        val postId = doc.selectFirst("#muvipro_player_content_id")?.attr("data-id")
            ?.trim()?.ifBlank { null }
        val embeds = mutableListOf<String>()
        doc.select("iframe[src]").forEach { el ->
            val src = el.attr("src").trim()
            if (src.isNotBlank() && !src.contains("youtube.com/embed")) {
                fixUrlNull(src)?.let { embeds.add(it) }
            }
        }
        if (postId != null) {
            for (tab in listOf("p1", "p2", "p3", "p4", "p5")) {
                val html = try {
                    app.post(
                        "$mainUrl/wp-admin/admin-ajax.php",
                        headers = headers + mapOf(
                            "Referer" to data,
                            "X-Requested-With" to "XMLHttpRequest"
                        ),
                        data = mapOf(
                            "action" to "muvipro_player_content",
                            "tab" to tab,
                            "post_id" to postId
                        ),
                        timeout = 30L
                    ).text
                } catch (_: Exception) {
                    continue
                }
                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(html).forEach { m ->
                        fixUrlNull(m.groupValues[1].trim())?.let { embeds.add(it) }
                    }
            }
        }

        if (embeds.isEmpty()) {
            throw ErrorLoadingException(
                "Tidak ada pemutar di halaman KawanFilm ini " +
                    "(halaman batch/complete mungkin belum punya player). " +
                    "Coba judul/episode lain atau coba lagi sebentar lagi."
            )
        }

        var foundAny = false
        // Link/subtitle yang sama dari tab berbeda hanya dikirim sekali.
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
        for (src in embeds.distinct()) {
            runCatching {
                when {
                    src.contains("abyssplayer") || src.contains("hydrax") ||
                        src.contains("abyss.to") || src.contains("playhydrax") ->
                        extractAbyss(src, data, dedupSubs, counting)
                    src.contains("strp2p") || src.contains("rpmvid") ->
                        extractResolve(src, data, dedupSubs, counting)
                    else -> loadExtractor(src, data, dedupSubs, counting)
                }
            }
        }
        if (!foundAny) {
            throw ErrorLoadingException(
                "Tautan putar KawanFilm gagal diambil dari pemutar. " +
                    "Coba lagi atau ganti jaringan."
            )
        }
        return true
    }

    // Pemutar strp2p/rpmvid: /api/public/resolve?file1=<id>&host=<host>
    // mengembalikan JSON {url: ...}; URL hasil diteruskan ke extractor.
    private suspend fun extractResolve(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val host = Regex("""https?://([^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return
        val fileId = embedUrl.substringAfter("#", "").substringBefore("&").trim()
        if (fileId.isBlank()) return
        val resp = app.get(
            "https://$host/api/public/resolve?file1=$fileId&host=$host",
            headers = headers + mapOf(
                "Referer" to embedUrl,
                "X-Forwarded-Host" to host
            )
        ).text
        val resolved = try {
            JSONObject(resp).optString("url").ifBlank { null }
        } catch (_: Exception) {
            null
        } ?: return
        loadExtractor(resolved, refererUrl, subtitleCallback, callback)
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
            val page = app.get(normEmbed,
                headers = headers + mapOf("Referer" to refererUrl)
            ).text
            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(page)
                ?.groupValues?.getOrNull(1) ?: return false
            extractAbyssSubtitles(enc, subtitleCallback)
            val decRes = runCatching { app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to headers["User-Agent"].orEmpty(),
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
                    "User-Agent" to headers["User-Agent"].orEmpty(),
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
                    newExtractorLink(
                        "HydraX",
                        "HydraX $type",
                        srcUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = quality
                        this.referer = "https://abyssplayer.com/"
                        this.headers = mapOf("Referer" to "https://abyssplayer.com/")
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
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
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
}
