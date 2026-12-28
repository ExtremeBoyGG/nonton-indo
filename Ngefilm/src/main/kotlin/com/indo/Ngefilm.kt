package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.delay
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONObject
import org.json.JSONArray
import com.lagradost.nicehttp.JsonAsString
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

// Ngefilm21 runs the Muvipro WordPress theme (same family as BlurayUFR and LK21).
class Ngefilm : MainAPI() {
    override var mainUrl = "https://new40.ngefilm.site"
    override var name = "Ngefilm"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    private val headers
        get() = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    private val cfKiller = CloudflareKiller()

    // Situs kadang menjawab halaman verifikasi ("One moment" / "Mohon tunggu");
    // ulangi pengambilan dokumen sampai 5x dengan backoff. Bila akhir masih
    // challenge, lempar error jujur — jangan kembalikan halaman verifikasi
    // seolah detail/katalog (judul palsu "Ngefilm").
    private suspend fun getDocument(url: String): Document {
        var res = app.get(url, headers = headers, interceptor = cfKiller, timeout = 15L)
        var doc = res.document
        var attempt = 1
        while (attempt < 2 && isChallengePage(doc)) {
            delay(1_200L * attempt)
            res = app.get(url, headers = headers, interceptor = cfKiller, timeout = 15L)
            doc = res.document
            attempt++
        }
        if (isChallengePage(doc)) {
            throw ErrorLoadingException("Ngefilm masih tertahan verifikasi. Coba lagi sebentar lagi.")
        }
        // Kode galat sesudah challenge selesai jangan diparse
        // seolah katalog/detail kosong.
        if (res.code >= 400) {
            throw ErrorLoadingException(
                "Ngefilm menjawab HTTP ${res.code}. Coba lagi sebentar lagi."
            )
        }
        return doc
    }

    // Rating 7.0 persis adalah placeholder situs, bukan rating asli;
    // perlakukan sebagai kosong agar TMDB bisa mengisi.
    private fun realScore(raw: Double?): Double? =
        raw?.takeIf { it > 0.0 && it != 7.0 }

    private fun isChallengePage(doc: Document): Boolean {
        val title = doc.title()
        val titleMarkers = listOf(
            "one moment", "mohon tunggu", "just a moment",
            "verifikasi", "attention required", "checking your browser"
        )
        if (titleMarkers.any { title.contains(it, ignoreCase = true) }) return true
        val text = doc.body()?.text()?.take(2_000).orEmpty()
        val bodyMarkers = listOf(
            "one moment", "mohon tunggu", "just a moment", "please wait",
            "sedang memverifikasi", "verifikasi keamanan", "verify you are human",
            "checking your browser"
        )
        return bodyMarkers.any { text.contains(it, ignoreCase = true) }
    }

    override val mainPage = mainPageOf(
        "" to "Upload Terbaru",
        "?s=&search=advanced&post_type=tv&orderby=date" to "Series Terbaru",
        "?s=&search=advanced&post_type=tv&country=korea" to "Drama Korea",
        "?s=&search=advanced&post_type=movie&country=indonesia" to "Film Indonesia",
        "country/china/" to "China",
        "?s=&search=advanced&post_type=movie&orderby=popular" to "Film Populer"
    )

    // Query sections page as /page/N/?s=..., path sections (country/china/) as /country/china/page/N/.
    private fun pageUrl(data: String, page: Int): String {
        val pagePart = if (page <= 1) "" else "page/$page/"
        return if (data.isEmpty() || data.startsWith("?")) "$mainUrl/$pagePart$data" else "$mainUrl/$data$pagePart"
    }

    private val cardSelector = "article.item-infinite, article.item, #gmr-main-load article, .gmr-box-content article"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = getDocument(pageUrl(request.data, page))
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (page <= 1 && items.isEmpty()) {
            throw ErrorLoadingException(
                "Katalog Ngefilm kosong dari server. Coba lagi sebentar lagi."
            )
        }
        // hasNext jujur dari tautan pagination bila markupnya ada.
        val nextLink = doc.selectFirst(
            "a.next, .pagination a[href*='/page/${page + 1}/'], " +
                ".pagination a[href*='paged=${page + 1}'], a[href*='/page/${page + 1}/?s=']"
        )
        val hasPagination = doc.selectFirst(".pagination, .nav-links, .page-numbers") != null
        val hasNext = items.isNotEmpty() && (nextLink != null || !hasPagination)
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = getDocument("$mainUrl/?s=$q&post_type[]=post&post_type[]=tv")
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^(?:Permalink (?:ke|to):|Nonton(?: Film)?)\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*"""), " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return cleanPoster(fixUrlNull(src))
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("h2.entry-title a, .entry-title a, .content-thumbnail a, a[href]") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        // Pola domain situs, bukan host persis: rotasi
        // new39 -> new40 (atau TLD lain) tidak boleh membuang
        // semua kartu diam-diam.
        if (!Regex(
                """^https?://(?:[a-z0-9-]+\.)*ngefilm(?:21)?\.[a-z]{2,}(?:[:/]|$)""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(href)
        ) return null

        val rawTitle = element.selectFirst(".entry-title a, .entry-title")?.text()?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: element.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.selectFirst(".content-thumbnail img, img")?.imageUrl()
        val score = realScore(element.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull())
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val quality = element.selectFirst(".gmr-quality-item a, .gmr-quality-item")?.text()?.trim()
        val isSeries = href.contains("/tv/") || href.contains("/eps/") ||
            element.selectFirst(".gmr-numbeps") != null || element.text().contains("Eps:")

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
                if (!quality.isNullOrBlank()) addQuality(quality)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var doc = getDocument(url)

        // An episode page links back to its series page; load the series so all episodes show.
        if (url.contains("/eps/")) {
            doc.selectFirst(".gmr-listseries a[href*='/tv/'], a[href*='/tv/'].button")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?.let { seriesUrl -> runCatching { getDocument(seriesUrl) }.getOrNull() }
                ?.let { doc = it }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle)
        if (title.isBlank() || title.equals(name, ignoreCase = true)) {
            // Detail palsu dari halaman verifikasi/kosong tidak boleh tampil.
            throw ErrorLoadingException("Detail Ngefilm tidak terbaca dari server. Coba lagi sebentar lagi.")
        }
        val poster = doc.selectFirst("figure.pull-left img, .gmr-movie-data img, .content-thumbnail img")?.imageUrl()
            ?: cleanPoster(doc.selectFirst("meta[property='og:image']")?.attr("content"))
        val plot = doc.select(".entry-content[itemprop=description] p, .entry-content p")
            .map { it.text().trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("Download", ignoreCase = true) }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
        val score = realScore(doc.selectFirst("[itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull())
        val yearEl = doc.selectFirst(".gmr-moviedata a[href*='/year/']")
        val year = yearEl?.text()
            ?.let { Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: yearEl?.attr("href")
                ?.let { Regex("""/year/(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: doc.selectFirst(".gmr-moviedata time")?.text()
                ?.let { Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val tags = doc.select(".gmr-moviedata a[href*='/genre/' i], .gmr-moviedata a[rel='category tag']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val actors = doc.select(".gmr-moviedata [itemprop='actors'] a, .gmr-moviedata a[href*='/cast/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val trailer = doc.select(
            "a.gmr-trailer-popup[href], a[href*='youtube.com/watch'], a[href*='youtu.be/'], iframe[src*='youtube.com/embed']"
        ).firstNotNullOfOrNull { el ->
            val href = el.attr("href").ifBlank { el.attr("src") }
            Regex(
                """(?:youtube\.com/(?:watch\?v=|embed/|shorts/)|youtu\.be/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])"""
            ).find(href)?.groupValues?.getOrNull(1)
        }?.let { "https://www.youtube.com/watch?v=$it" }
        val recommendations = run {
            val relatedTitle = doc.selectFirst(".gmr-related-title")
            val cards: List<Element> = if (relatedTitle != null) {
                // Naik maks 3 tingkat ke wadah terdekat yang memuat kartu
                // terkait; memanjat sampai body akan mengambil seluruh
                // katalog/sidebar sebagai "rekomendasi".
                var container: Element? = relatedTitle.parent()
                var found: List<Element> = emptyList()
                var depth = 0
                while (container != null && found.isEmpty() && depth < 3) {
                    if (container.tagName() == "body" || container.tagName() == "main") break
                    found = container.select("article.item, article.item-infinite")
                    container = container.parent()
                    depth++
                }
                found
            } else {
                doc.select(".gmr-related-post article, #gmr-related article")
            }
            cards.mapNotNull { toSearchResponse(it) }
                .distinctBy { it.url }
                .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
                .take(20)
        }

        val duration = parseDuration(doc.select(".gmr-moviedata").text())
        val episodeLinks = doc.select(".gmr-listseries a[href*='/eps/']")
        val isSeries = url.contains("/tv/") || url.contains("/eps/") || episodeLinks.isNotEmpty()

        // Season bawaan dari judul/URL halaman (mis. "Squid Game Season 3"
        // bukan Season 1) bila label episode tidak menyebut season.
        val titleSeason = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""season-(\d+)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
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
                        ?: urlMatch?.groupValues?.get(1)?.toIntOrNull() ?: titleSeason
                    this.episode = sMatch?.groupValues?.get(2)?.toIntOrNull()
                        ?: urlMatch?.groupValues?.get(2)?.toIntOrNull()
                        ?: epOnly?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1)
                }
            }.ifEmpty { listOf(newEpisode(url) { this.name = "Episode 1"; this.season = titleSeason; this.episode = 1 }) }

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

    // "Durasi: 131 Min", "Durasi: 1 hr. 10 min" -> menit.
    private fun parseDuration(infoText: String): Int? {
        val seg = Regex("""Durasi\s*:?\s*([^|]+)""", RegexOption.IGNORE_CASE)
            .find(infoText)?.groupValues?.getOrNull(1) ?: return null
        val hours = Regex("""(\d+)\s*(?:hr|jam|h)\b""", RegexOption.IGNORE_CASE)
            .find(seg)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*(?:mins?|menit|m)\b""", RegexOption.IGNORE_CASE)
            .find(seg)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
    }

    private fun iframesOf(doc: Document): List<String> {
        return doc.select(".gmr-embed-responsive iframe, .gmr-pagi-player iframe, #muvipro_player_content_id iframe")
            .mapNotNull { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }) }
            .filter { it.startsWith("http") && !it.contains("youtube.com") }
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
            val normEmbed = embedUrl.replace("playhydrax.com", "abyssplayer.com")
            val areq = app.get(normEmbed,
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
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/json",
                            "Origin" to "https://playhydrax.com",
                            "Referer" to "https://playhydrax.com/"
                        ),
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

    private suspend fun extractVidhide(url: String, callback: (ExtractorLink) -> Unit) {
        try {
            val html = app.get(url, referer = "$mainUrl/").text
            val packed = Regex(
                """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)\s*\{[\s\S]*?\}\s*\(\s*'((?:[^'\\]|\\.)*+)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'([^']+)'\s*\.split\s*\(\s*'\|\s*'\s*\)\s*\)""",
                RegexOption.IGNORE_CASE
            ).find(html) ?: return

            val encoded = packed.groupValues[1]
            val radix = packed.groupValues[2].toIntOrNull() ?: return
            val count = packed.groupValues[3].toIntOrNull() ?: return
            val dictStr = packed.groupValues[4]
            val dictionary = dictStr.split("|")

            var result = encoded
            for (i in (count - 1) downTo 0) {
                val replacement = dictionary.getOrNull(i)
                if (!replacement.isNullOrEmpty()) {
                    val word = i.toString(radix)
                    result = result.replace(Regex("\\b" + Regex.escape(word) + "\\b"), replacement)
                }
            }

            val m3u8Url = Regex("""['"]file['"]\s*:\s*['"]((?:[^'"]|\\.)*+)['"]""").find(result)?.groupValues?.getOrNull(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(result)?.value ?: return

            val hasSplitAudio = runCatching {
                app.get(m3u8Url, headers = mapOf("Referer" to url), timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val links = if (hasSplitAudio) emptyList() else M3u8Helper.generateM3u8(
                source = "VidHide",
                streamUrl = m3u8Url,
                referer = url,
                headers = mapOf("Referer" to url)
            ).filterNot { it.url.contains("iframes-", ignoreCase = true) }
            if (links.isNotEmpty()) {
                links.forEach { callback(it) }
            } else {
                callback.invoke(
                    newExtractorLink("VidHide", "VidHide", m3u8Url) {
                        this.referer = url
                        this.type = ExtractorLinkType.M3U8
                    }
                )
            }
        } catch (_: Exception) { }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = getDocument(data)
        val embeds = linkedSetOf<String>()
        embeds.addAll(iframesOf(doc))

        // Each server is its own page: Server 1 is the post itself, the rest are ?player=N.
        doc.select(".muvipro-player-tabs a[href]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filter { it.contains("player=") && it != data }
            .distinct()
            .forEach { tabUrl ->
                runCatching { embeds.addAll(iframesOf(getDocument(tabUrl))) }
            }

        var found = false
        val counting: (ExtractorLink) -> Unit = { found = true; callback(it) }
        for (embed in embeds) {
            runCatching {
                when {
                    embed.contains("abyssplayer") || embed.contains("hydrax") || embed.contains("abysscdn") ->
                        extractAbyss(embed, data, subtitleCallback, counting)
                    embed.contains("morencius") || embed.contains("minochinos") || embed.contains("vidhide") ->
                        extractVidhide(embed, counting)
                    else -> loadExtractor(embed, data, subtitleCallback, counting)
                }
            }
        }
        return found
    }
}
