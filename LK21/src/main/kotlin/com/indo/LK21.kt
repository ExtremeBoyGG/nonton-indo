package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class LK21 : MainAPI() {
    override var mainUrl = "https://tv1.nontondrama.vip"
    override var name = "LK21"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    // Domain cadangan bila resolusi portal gagal; portal resmi
    // lk21.de (film) dan dramamu.lk21.de (series) mengarah ke sini.
    private val defaultMovieUrl = "https://tv13.lk21official.cc"
    private val defaultSeriesUrl = "https://tv1.nontondrama.vip"

    @Volatile private var resolvedMovieUrl: String? = null
    @Volatile private var resolvedSeriesUrl: String? = null
    @Volatile private var domainsResolved = false

    private val movieUrl: String get() = resolvedMovieUrl ?: defaultMovieUrl
    private val seriesUrl: String get() = resolvedSeriesUrl ?: defaultSeriesUrl

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private fun headersFor(isMovie: Boolean) = mapOf(
        "User-Agent" to userAgent,
        "Referer" to if (isMovie) "$movieUrl/" else "$seriesUrl/"
    )

    private val cfKiller = CloudflareKiller()
    private val cfMutex = Mutex()

    private fun isChallenge(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("just a moment") ||
            lower.contains("challenges.cloudflare.com") ||
            lower.contains("cf-chl") ||
            lower.contains("attention required") ||
            lower.contains("checking your browser")
    }

    // Jalur biasa dulu; CloudflareKiller hanya bila ada challenge dan
    // selalu diserialkan (tidak aman untuk permintaan paralel ke host
    // yang sama). UA desktop tidak dikirim pada jalur killer karena
    // cookie clearance terikat UA WebView perangkat.
    private suspend fun fetchDoc(url: String, reqHeaders: Map<String, String>): Document {
        val killerHeaders = reqHeaders - "User-Agent"
        if (cfKiller.savedCookies.isNotEmpty()) {
            val solved = cfMutex.withLock {
                app.get(url, headers = killerHeaders, interceptor = cfKiller, timeout = 30L).text
            }
            if (!isChallenge(solved)) return Jsoup.parse(solved, url)
        }
        val plain = runCatching {
            app.get(url, headers = reqHeaders, timeout = 20L).text
        }.getOrNull()
        if (!plain.isNullOrBlank() && !isChallenge(plain)) return Jsoup.parse(plain, url)
        val solved = cfMutex.withLock {
            app.get(url, headers = killerHeaders, interceptor = cfKiller, timeout = 30L).text
        }
        if (isChallenge(solved)) {
            throw ErrorLoadingException("LK21 masih tertahan verifikasi Cloudflare. Coba lagi sebentar lagi.")
        }
        return Jsoup.parse(solved, url)
    }

    // "Dune: Part Two (2024)", "Squid Game - Series" -> judul bersih.
    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^(?:Lk21\s*|Nonton(?: movie)?\s*|Streaming\s*)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Sub Indo.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*streaming gratis$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*"""), " ")
            .replace(Regex("""\s*-\s*Series\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    // Kandidat pertama srcset ("url 300w, url2 600w" -> "url").
    private fun firstSrcset(srcset: String?): String? =
        srcset?.split(",")?.firstOrNull()?.trim()?.split(Regex("""\s+"""))?.firstOrNull()
            ?.ifBlank { null }

    /**
     * Ikuti redirect portal resmi sekali saja lalu cache di memori.
     * Kegagalan apa pun tidak mematikan plugin: domain cadangan dipakai.
     * Host hasil hanya diterima bila masih mengandung penanda lama
     * (lk21official / nontondrama) agar logika contains tetap cocok
     * dan portal yang berubah jadi halaman lain tidak diikuti.
     */
    private suspend fun ensureDomains() {
        if (domainsResolved) return
        resolvedMovieUrl = resolvePortal("https://lk21.de/", "lk21official") ?: resolvedMovieUrl
        resolvedSeriesUrl = resolvePortal("https://dramamu.lk21.de/", "nontondrama") ?: resolvedSeriesUrl
        resolvedSeriesUrl?.let { mainUrl = it }
        // Hanya tandai resolved bila kedua portal berhasil; bila gagal,
        // panggilan berikutnya mencoba lagi (domain cadangan tetap dipakai).
        domainsResolved = resolvedMovieUrl != null && resolvedSeriesUrl != null
    }

    private suspend fun resolvePortal(portal: String, hostHint: String): String? {
        return try {
            var current = portal
            var result: String? = null
            for (hop in 0 until 3) {
                val location = app.get(
                    current,
                    headers = mapOf("User-Agent" to userAgent),
                    allowRedirects = false,
                    timeout = 5L
                ).okhttpResponse.header("Location") ?: break
                val absolute = when {
                    location.startsWith("http") -> location
                    location.startsWith("//") -> "https:$location"
                    location.startsWith("/") -> {
                        val origin = Regex("""^(https?://[^/]+)""").find(current)?.groupValues?.getOrNull(1)
                            ?: break
                        origin + location
                    }
                    else -> break
                }
                val host = Regex("""^https?://([^/]+)""").find(absolute)?.groupValues?.getOrNull(1)
                    ?: break
                if (host.contains(hostHint)) {
                    result = "https://$host"
                    break
                }
                current = absolute
            }
            result
        } catch (_: Exception) {
            null
        }
    }

    /** Ganti host lama/cadangan pada URL tersimpan dengan host aktif. */
    private fun rewriteHost(url: String): String = when {
        url.contains("lk21official") ->
            url.replace(Regex("""^https?://[^/]+"""), movieUrl)
        url.contains("nontondrama") ->
            url.replace(Regex("""^https?://[^/]+"""), seriesUrl)
        else -> url
    }

    override val mainPage = mainPageOf(
        "$defaultMovieUrl/latest" to "Film Terbaru",
        "$defaultMovieUrl/populer" to "Film Populer",
        "$defaultMovieUrl/top-movie-today" to "Top Movies / Box Office",
        "$defaultMovieUrl/rating" to "Film Rating Tertinggi",
        "$defaultSeriesUrl/latest" to "Series Terbaru",
        "$defaultSeriesUrl/populer" to "Series Populer",
        "$defaultSeriesUrl/series/ongoing" to "Series Ongoing",
        "$defaultSeriesUrl/series/complete" to "Series Komplit",
        "$defaultSeriesUrl/series/asian" to "Drama Asia",
        "$defaultSeriesUrl/series/west" to "West Series"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureDomains()
        val data = rewriteHost(request.data)
        val url = if (page <= 1) {
            "$data/"
        } else {
            "$data/page/$page"
        }

        val isMovieReq = data.contains("lk21official")
        val reqHeaders = headersFor(isMovieReq)

        val doc = fetchDoc(url, reqHeaders)
        val items = doc.select("article[itemscope], article")
            .mapNotNull { toSearchResponse(it, isMovieReq) }
            .distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            // Baris kosong tidak boleh diam-diam: error jujur agar
            // penyebabnya (challenge/katalog berubah) terlihat.
            throw ErrorLoadingException("Katalog LK21 kosong dari server. Coba lagi sebentar lagi.")
        }
        val hasNext = items.isNotEmpty() && (
            doc.selectFirst(
                "a.next, .pagination a[href*='/page/${page + 1}'], " +
                    "a[href*='page=${page + 1}']"
            ) != null ||
                doc.selectFirst(".pagination, .nav-links") == null
            )
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureDomains()
        val searchUrl = "$seriesUrl/search?s=${query.trim().replace(" ", "+")}"
        // Ambil data-search_url dari halaman pencarian, tetapi kegagalannya
        // (mis. challenge) tidak boleh mematikan search sebelum API sehat
        // dicoba: jatuh ke basis bawaan.
        val doc = runCatching { fetchDoc(searchUrl, headersFor(false)) }.getOrNull()
        val body = doc?.selectFirst("body")
        val apiBase = body?.attr("data-search_url")?.ifBlank { null } ?: "https://gudangvape.com/"
        val thumbBase = body?.attr("data-thumbnail_url")?.ifBlank { null } ?: "https://poster.assetsy.de/wp-content/uploads/"

        val encodedQuery = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val results = mutableListOf<SearchResponse>()
        var totalPages = 1
        var page = 1
        while (page <= minOf(3, totalPages)) {
            val apiUrl = "${apiBase.trimEnd('/')}/search.php?s=$encodedQuery&page=$page"
            val apiRes = runCatching {
                app.get(
                    apiUrl,
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to "$seriesUrl/",
                        "Origin" to seriesUrl
                    )
                ).text
            }.getOrNull()
            if (apiRes.isNullOrBlank()) break
            val json = runCatching { JSONObject(apiRes) }.getOrNull() ?: break
            totalPages = listOf("totalPages", "total_pages", "pages", "lastPage")
                .firstNotNullOfOrNull { json.optInt(it).takeIf { v -> v > 0 } }
                ?: totalPages
            val data = json.optJSONArray("data") ?: break
            if (data.length() == 0) break
            run {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val slug = item.optString("slug").trim().removePrefix("/")
                    if (slug.isBlank()) continue

                    val typeStr = item.optString("type").lowercase()
                    val isSeries = typeStr == "series"
                    val href = if (isSeries) "$seriesUrl/$slug" else "$movieUrl/$slug"

                    val rawTitle = item.optString("title").takeIf { it.isNotBlank() && !it.equals("null", true) } ?: slug
                    val title = cleanTitle(rawTitle).ifBlank { rawTitle }
                    val posterPath = item.optString("poster").takeIf { it.isNotBlank() && !it.equals("null", true) }.orEmpty()
                    val posterUrl = if (posterPath.isNotBlank()) {
                        if (posterPath.startsWith("http")) posterPath else "${thumbBase.trimEnd('/')}/$posterPath"
                    } else null
                    val year = item.optInt("year").takeIf { it > 0 }
                    val rating = item.optDouble("rating").takeIf { !it.isNaN() && it > 0.0 }

                    if (isSeries) {
                        results.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                            this.posterUrl = posterUrl
                            this.year = year
                            rating?.let { this.score = Score.from10(it) }
                        })
                    } else {
                        results.add(newMovieSearchResponse(title, href, TvType.Movie) {
                            this.posterUrl = posterUrl
                            this.year = year
                            rating?.let { this.score = Score.from10(it) }
                        })
                    }
                }
            }
            page++
        }
        if (results.isNotEmpty()) {
            return results.distinctBy { it.url }
        }

        return doc?.select("article[itemscope], article")
            ?.mapNotNull { toSearchResponse(it) }
            ?.distinctBy { it.url }
            ?: emptyList()
    }

    private fun toSearchResponse(element: Element, forceMovie: Boolean? = null): SearchResponse? {
        val link = element.selectFirst("figure a[itemprop=url], a[itemprop=url], figure a, a") ?: return null
        val rawHref = link.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null

        val isSeries = when (forceMovie) {
            true -> false
            false -> true
            null -> element.selectFirst("span.episode") != null || rawHref.contains("nontondrama") || (!rawHref.contains("lk21official") && element.selectFirst(".duration:contains(S.)") != null)
        }

        val base = if (isSeries) seriesUrl else movieUrl
        val href = if (rawHref.startsWith("http")) rawHref else "$base/${rawHref.removePrefix("/")}"

        val rawCardTitle = element.selectFirst("h3.poster-title, [itemprop=name], h3")?.text()?.trim()
            ?: link.attr("title").trim()
        val title = cleanTitle(rawCardTitle)
        if (title.isBlank()) return null

        val poster = firstSrcset(element.selectFirst("picture source[srcset]")?.attr("srcset"))
            ?: element.selectFirst("img[itemprop=image], img")?.let { img ->
                firstSrcset(img.attr("srcset"))
                    ?: img.attr("src").ifBlank { img.attr("data-src") }.ifBlank { null }
            }
        val score = element.selectFirst("span[itemprop=ratingValue]")?.text()?.toDoubleOrNull()
        val year = element.selectFirst("span.year, [itemprop=datePublished]")?.text()?.trim()?.toIntOrNull()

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
        ensureDomains()
        val fixedUrl = rewriteHost(url)
        val isMovieUrl = fixedUrl.contains("lk21official")
        val doc = fetchDoc(fixedUrl, headersFor(isMovieUrl))

        val historyJson = try {
            doc.selectFirst("script#watch-history-data")?.data()?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }

        val rawTitle = historyJson?.optString("title")?.ifBlank { null }
            ?: doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: "LK21"

        val title = cleanTitle(rawTitle).ifBlank { rawTitle.trim() }

        val poster = historyJson?.optString("poster")?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
            ?: doc.selectFirst("figure.poster img, picture img, figure img, .poster img")?.let { img ->
                firstSrcset(img.attr("srcset"))
                    ?: img.attr("src").ifBlank { img.attr("data-src") }.ifBlank { null }
            }

        val plot = doc.selectFirst("div.synopsis, [itemprop=description]")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")

        val year = historyJson?.optInt("year")?.takeIf { it > 0 }
            ?: doc.selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
            ?: doc.selectFirst("div.detail p:contains(Release)")?.text()?.let {
                Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull()
            }

        val tags = doc.select("main a[href*='/genre/'], .meta-info a[href*='/genre/']").map { it.text().trim() }.distinct()
        val score = historyJson?.optDouble("rating")?.takeIf { !it.isNaN() && it > 0.0 }
            ?: doc.selectFirst("[itemprop=ratingValue]")?.text()?.toDoubleOrNull()

        val seasonDataStr = doc.selectFirst("script#season-data")?.data()
        val episodes = mutableListOf<Episode>()

        if (!seasonDataStr.isNullOrBlank()) {
            try {
                val seasonsJson = JSONObject(seasonDataStr)
                val seasonKeys = seasonsJson.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 0 }
                for (sKey in seasonKeys) {
                    val sNum = sKey.toIntOrNull() ?: 1
                    val epArray = seasonsJson.optJSONArray(sKey) ?: continue
                    for (i in 0 until epArray.length()) {
                        val epObj = epArray.optJSONObject(i) ?: continue
                        val epNum = epObj.optInt("episode_no", i + 1)
                        val epSlug = epObj.optString("slug")
                        if (epSlug.isBlank()) continue
                        val epTitle = epObj.optString("title").takeIf { it.isNotBlank() && !it.equals("null", true) } ?: "S${sNum}E$epNum"
                        val epUrl = if (epSlug.startsWith("http")) epSlug else "$seriesUrl/$epSlug"
                        episodes.add(newEpisode(epUrl) {
                            this.name = epTitle
                            this.season = sNum
                            this.episode = epNum
                        })
                    }
                }
            } catch (_: Exception) {}
        }

        val response = if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(title, fixedUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, fixedUrl, TvType.Movie, fixedUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                score?.let { this.score = Score.from10(it) }
            }
        }
        // Host nontondrama adalah series: walau daftar episode kosong,
        // jangan perlakukan sebagai film.
        val isMovie = episodes.isEmpty() && !fixedUrl.contains("nontondrama")
        TmdbHelper.enrich(response, isMovie)
        return response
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
            val newSources = org.json.JSONArray()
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

    private suspend fun decAbyss(enc: String): JSONObject? {
        return try {
            val decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(JSONObject().put("text", enc).toString()),
                timeout = 10L
            ).text
            val decJson = JSONObject(decRes)
            if (decJson.optInt("status") != 200) null else decJson.optJSONObject("result")
        } catch (_: Exception) {
            null
        }
    }

    private fun isAbyssUrl(url: String): Boolean =
        url.contains("abyssplayer") || url.contains("playhydrax") ||
            url.contains("superplayer.my.id") || url.contains("hydrax")

    private suspend fun extractHydrax(
        embedUrl: String,
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        try {
            val areq = app.get(embedUrl.replace("playhydrax.com", "abyssplayer.com"), headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to playerUrl
                )
            ).text

            val enc = Regex("""(?:const|var|let)\s+datas\s*=\s*["']([^"']*)["']""")
                .find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            // enc-dec kadang gagal sesaat: coba ulang 1x, lalu payload
            // yang dibersihkan sebagai jalan terakhir.
            var result = decAbyss(enc) ?: decAbyss(enc)
            if (result == null) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) result = decAbyss(sanitizedEnc)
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
                    "Hydrax",
                    "Hydrax $type",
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureDomains()
        val fixedData = rewriteHost(data)
        val isMovieData = fixedData.contains("lk21official")
        val doc = fetchDoc(fixedData, headersFor(isMovieData))

        val playerElements = doc.select("#player-list li a")
        val playerList = if (playerElements.isNotEmpty()) {
            playerElements.mapNotNull { a ->
                val playerUrl = a.attr("data-url").ifBlank { a.attr("href") }
                if (playerUrl.isNotBlank()) {
                    val name = a.attr("data-server").ifBlank { a.text().trim() }.ifBlank { "Server" }
                    Pair(name, playerUrl)
                } else null
            }
        } else {
            val iframeSrc = doc.selectFirst("iframe#main-player")?.attr("src")
                ?: doc.selectFirst("iframe[src*='videonode']")?.attr("src")
            if (!iframeSrc.isNullOrBlank()) {
                listOf(Pair("Main", iframeSrc))
            } else emptyList()
        }

        // Prioritize Hydrax servers first; server yang sama tidak diproses dua kali.
        val sortedPlayerList = playerList.distinctBy { it.second }
            .sortedByDescending { (name, url) ->
                name.contains("hydrax", ignoreCase = true) || url.contains("hydrax", ignoreCase = true)
            }

        // foundAny hanya true bila callback benar-benar terpanggil.
        // Link dan subtitle yang sama dari server berbeda hanya dikirim sekali.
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

        for ((serverName, playerUrl) in sortedPlayerList) {
            try {
                val match = Regex("""/iframe3/([^/]+)/([^/?&]+)""").find(playerUrl)
                if (match != null) {
                    val host = match.groupValues[1]
                    val id = match.groupValues[2]

                    val postRes = app.post(
                        "https://videonode.de/api.php",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/x-www-form-urlencoded",
                            "Referer" to playerUrl,
                            "Origin" to "https://videonode.de"
                        ),
                        data = mapOf("host" to host, "id" to id)
                    ).text

                    val embedUrl = try { JSONObject(postRes).optString("embedUrl") } catch (e: Exception) { null }
                    if (!embedUrl.isNullOrBlank()) {
                        if (host.equals("hydrax", ignoreCase = true) || isAbyssUrl(embedUrl)) {
                            extractHydrax(embedUrl, playerUrl, dedupSubs, counting)
                        } else if (embedUrl.contains("playcdn.de")) {
                            val slug = embedUrl.substringAfterLast("/").substringBefore("?")
                            val verifyRes = app.get(
                                "https://playcdn.de/verify/$slug",
                                headers = mapOf(
                                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                                    "Referer" to embedUrl,
                                    "X-Requested-With" to "XMLHttpRequest"
                                )
                            ).text

                            val fileUrl = try { JSONObject(verifyRes).optString("fileUrl") } catch (e: Exception) { null }
                            if (!fileUrl.isNullOrBlank()) {
                                try {
                                    val hasSplitAudio = runCatching {
                                        app.get(fileUrl, headers = mapOf("Referer" to "https://playcdn.de/"), timeout = 6L).text
                                            .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                                    }.getOrDefault(false)
                                    val m3u8Links = if (hasSplitAudio) emptyList() else com.lagradost.cloudstream3.utils.M3u8Helper.generateM3u8(
                                        this.name,
                                        fileUrl,
                                        "https://playcdn.de/"
                                    ).filterNot { it.url.contains("iframes-", ignoreCase = true) }
                                    if (m3u8Links.isNotEmpty()) {
                                        m3u8Links.forEach { counting(it) }
                                    } else {
                                        counting(
                                            newExtractorLink(
                                                this.name,
                                                "$name ($serverName)",
                                                fileUrl,
                                                type = ExtractorLinkType.M3U8
                                            ) {
                                                this.referer = "https://playcdn.de/"
                                            }
                                        )
                                    }
                                } catch (e: Exception) {
                                    counting(
                                        newExtractorLink(
                                            this.name,
                                            "$name ($serverName)",
                                            fileUrl,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = "https://playcdn.de/"
                                        }
                                    )
                                }
                            }
                        } else {
                            loadExtractor(embedUrl, playerUrl, dedupSubs, counting)
                        }
                    }
                } else if (isAbyssUrl(playerUrl)) {
                    extractHydrax(playerUrl, fixedData, dedupSubs, counting)
                } else {
                    loadExtractor(playerUrl, fixedData, dedupSubs, counting)
                }
            } catch (e: Exception) {
                // Abaikan server bermasalah, lanjutkan ke server berikutnya
            }
        }

        if (!foundAny) {
            throw ErrorLoadingException(
                "Tautan putar LK21 tidak ditemukan dari server mana pun. " +
                    "Coba lagi atau ganti jaringan."
            )
        }
        return true
    }
}
