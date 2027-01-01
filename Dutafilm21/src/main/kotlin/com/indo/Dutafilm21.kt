package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.mozilla.javascript.Context
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class Dutafilm21 : MainAPI() {
    override var mainUrl = "http://188.166.171.184"
    override var name = "Dutafilm 21"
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
        "" to "Film Terbaru",
        "tv/" to "TV Series",
        "country/korea/" to "Drama Korea",
        "country/china/" to "Drama China",
        "country/indonesia/" to "Film Indonesia",
        "best-rating/" to "Rating Tertinggi"
    )

    private fun pageUrl(data: String, page: Int): String {
        val pagePart = if (page <= 1) "" else "page/$page/"
        return if (data.isEmpty() || data.startsWith("?")) "$mainUrl/$pagePart$data" else "$mainUrl/$data$pagePart"
    }

    private val cardSelector = "article.item-infinite, article.item, #gmr-main-load article, .gmr-box-content article"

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
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        val currentHost = mainUrl.substringAfter("://").substringBefore("/")
        if (!href.contains(currentHost) && !href.contains("188.166.171.184") && !href.contains("178.62.39.119") && !href.contains("dutafilm", ignoreCase = true)) return null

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
        var doc = app.get(url, headers = headers).document

        if (url.contains("/eps/")) {
            doc.selectFirst(".gmr-listseries a[href*='/tv/'], a[href*='/tv/'].button")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?.let { seriesUrl -> runCatching { app.get(seriesUrl, headers = headers).document }.getOrNull() }
                ?.let { doc = it }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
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
        val isSeries = url.contains("/tv/") || url.contains("/eps/") || episodeLinks.isNotEmpty()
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
            }.ifEmpty { listOf(newEpisode(url) { this.name = "Episode 1"; this.season = 1; this.episode = 1 }) }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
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
            ".gmr-embed-responsive iframe, .gmr-pagi-player iframe, #muvipro_player_content_id iframe, iframe[src*='vidhide']"
        )
            .mapNotNull { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }) }
            .filter { it.startsWith("http") && !it.contains("youtube.com") }
    }

    private fun evalAAEncode(script: String): Map<String, String>? {
        val rhino = Context.enter()
        return try {
            rhino.optimizationLevel = -1
            val scope = rhino.initSafeStandardObjects()
            scope.put("window", scope, scope)
            scope.put("self", scope, scope)
            rhino.evaluateString(scope, script, "vidhide_aa", 1, null)

            fun readString(key: String): String {
                val value = scope.get(key, scope)
                return if (value == org.mozilla.javascript.Scriptable.NOT_FOUND || value == null) {
                    ""
                } else {
                    Context.toString(value)
                }
            }

            mapOf(
                "apx" to readString("apx"),
                "kaken" to readString("kaken"),
                "ts" to readString("__ts"),
                "nc" to readString("__nc"),
                "sg" to readString("__sg")
            )
        } catch (_: Exception) {
            null
        } finally {
            Context.exit()
        }
    }

    private fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLen = mac.macLength
        val blocks = (keyLength + hashLen - 1) / hashLen
        val output = ByteArray(blocks * hashLen)

        for (block in 1..blocks) {
            mac.reset()
            mac.update(salt)
            mac.update((block ushr 24).toByte())
            mac.update((block ushr 16).toByte())
            mac.update((block ushr 8).toByte())
            mac.update(block.toByte())
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, output, (block - 1) * hashLen, hashLen)
        }
        return output.copyOfRange(0, keyLength)
    }

    private suspend fun extractVidhideOrg(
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
                ),
                timeout = 12L
            ).text

            val aaScript = Regex("""<script[^>]*>\s*(ﾟωﾟﾉ[\s\S]*?)</script>""")
                .find(html)?.groupValues?.getOrNull(1) ?: return
            val vars = evalAAEncode(aaScript) ?: return
            val apx = vars["apx"].orEmpty().ifBlank { return }
            val kaken = vars["kaken"].orEmpty().ifBlank { return }
            val ts = vars["ts"].orEmpty()
            val nc = vars["nc"].orEmpty()
            val sg = vars["sg"].orEmpty()

            val embedOrigin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1)
                ?: "https://vidhide.org"
            val apiUrl = String(android.util.Base64.decode(apx, android.util.Base64.DEFAULT), Charsets.UTF_8)
                .replace("-config", "")

            val rawResp = app.post(
                apiUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "$embedOrigin/",
                    "Origin" to embedOrigin,
                    "X-Ts" to ts,
                    "X-Nc" to nc,
                    "X-Sg" to sg
                ),
                requestBody = kaken.toRequestBody("text/plain; charset=utf-8".toMediaType()),
                timeout = 12L
            ).text.trim()

            val jsonText = if (rawResp.startsWith("{")) {
                rawResp
            } else {
                val decodedBytes = android.util.Base64.decode(rawResp, android.util.Base64.DEFAULT)
                if (decodedBytes.size <= 16) return
                val salt = decodedBytes.copyOfRange(0, 16)
                val ciphertext = decodedBytes.copyOfRange(16, decodedBytes.size)
                val derived = pbkdf2HmacSha256(
                    (VIDHIDE_SECRET + ts + nc).toByteArray(Charsets.UTF_8),
                    salt,
                    10000,
                    48
                )
                val keyBytes = derived.copyOfRange(0, 32)
                val ivBytes = derived.copyOfRange(32, 48)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            }

            val json = JSONObject(jsonText)
            val sources = json.optJSONArray("sources")
            if (sources != null) {
                for (i in 0 until sources.length()) {
                    val src = sources.optJSONObject(i) ?: continue
                    val file = src.optString("file").ifBlank { src.optString("url") }.trim()
                    if (!file.startsWith("http")) continue
                    val type = src.optString("type").lowercase()
                    val label = src.optString("label").ifBlank { "Auto" }
                    val isHls = type == "hls" || file.contains("/hls/") || file.contains(".m3u8", ignoreCase = true)

                    if (isHls) {
                        val hlsHeaders = mapOf(
                            "Referer" to "$embedOrigin/",
                            "Origin" to embedOrigin,
                            "User-Agent" to userAgent,
                            "Accept" to "*/*"
                        )
                        val hasSplitAudio = runCatching {
                            app.get(file, headers = hlsHeaders, timeout = 6L).text
                                .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                        }.getOrDefault(false)
                        val links = if (hasSplitAudio) emptyList() else runCatching {
                            M3u8Helper.generateM3u8(
                                source = name,
                                streamUrl = file,
                                referer = "$embedOrigin/",
                                headers = hlsHeaders
                            )
                        }.getOrDefault(emptyList())

                        if (links.isNotEmpty()) {
                            links.forEach { callback(it) }
                        } else {
                            callback(
                                newExtractorLink(name, "$name $label", file, type = ExtractorLinkType.M3U8) {
                                    this.referer = "$embedOrigin/"
                                    this.headers = hlsHeaders
                                }
                            )
                        }
                    } else {
                        callback(
                            newExtractorLink(name, "$name $label", file, type = ExtractorLinkType.VIDEO) {
                                this.referer = "$embedOrigin/"
                                this.headers = mapOf(
                                    "Referer" to "$embedOrigin/",
                                    "Origin" to embedOrigin,
                                    "User-Agent" to userAgent,
                                    "Accept" to "*/*"
                                )
                            }
                        )
                    }
                }
            }

            val tracks = json.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(i) ?: continue
                    val file = track.optString("file").trim()
                    if (!file.startsWith("http")) continue
                    val label = track.optString("label").ifBlank { "Subtitle" }
                    subtitleCallback(newSubtitleFile(label, file))
                }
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
        val doc = app.get(data, headers = headers).document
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
                    embed.contains("vidhide.org") -> extractVidhideOrg(embed, subtitleCallback, counting)
                    else -> loadExtractor(embed, data, subtitleCallback, counting)
                }
            }
        }
        return found
    }

    companion object {
        private const val VIDHIDE_SECRET = "V8xK2mP9qR4wT6yA3bN7cJ5dF1gH0eL"
    }
}

