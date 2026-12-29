package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

// AyoNonton (AyoNontonofficial.onl, tema Muvipro WordPress).
// Daftar server dimuat dinamis dari POST https://sharer.link/data.php (movie=<slug>).
// Tiap provider (g-hydrax, gdframe, dll.) dipanggil langsung tanpa wrapper iklan
// play-ads.php; playhydrax.com/?v=<id> dinormalisasi ke abyssplayer.com/?v=<id>.
class AyoNonton : MainAPI() {
    override var mainUrl = "https://ayononton.digital"
    override var name = "AyoNonton"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime
    )

    private val sharerBase = "https://sharer.link"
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
            lower.contains("cf-chl")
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
        "genre/action/" to "Action",
        "genre/adventure/" to "Adventure",
        "genre/animation/" to "Animation",
        "genre/comedy/" to "Comedy",
        "genre/crime/" to "Crime",
        "genre/drama/" to "Drama",
        "genre/fantasy/" to "Fantasy",
        "genre/horror/" to "Horror",
        "genre/mystery/" to "Mystery",
        "genre/romance/" to "Romance",
        "genre/science-fiction/" to "Sci-Fi",
        "genre/thriller/" to "Thriller"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}page/$page/"
        val doc = fetchDoc(url)
        val items = doc.select("article.item, .item-infinite").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return doc.select("article.item, .item-infinite").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^(?:Nonton\s+Film\s*:?|Permalink (?:ke|to):)\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun Element.imageUrl(): String? {
        val srcset = selectFirst("source[srcset]")?.attr("srcset")?.substringBefore(",")?.substringBefore(" ")
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { srcset.orEmpty() }.ifBlank { attr("src") }
        return if (src.startsWith("data:")) null else cleanPoster(fixUrlNull(src))
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst("h2.entry-title a, .entry-title a, a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val rawTitle = el.selectFirst("h2.entry-title a, .entry-title a")?.text()?.trim()?.ifBlank { null }
            ?: a.attr("title").trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val poster = el.selectFirst("picture")?.imageUrl() ?: el.selectFirst("img")?.imageUrl()
        val score = el.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        val year = yearOf(rawTitle)
        val isSeries = href.contains("/tv/") || href.contains("/series/")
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
            ?: doc.selectFirst(".gmr-movie-data img")?.imageUrl()
        val plot = doc.selectFirst(".entry-content[itemprop=description], .entry-content p")
            ?.text()?.trim()?.ifBlank { null }
        val meta = doc.select(".gmr-moviedata").map { it.text().trim() }
        fun metaValue(label: String): String? = meta.firstOrNull {
            it.startsWith("$label:", ignoreCase = true)
        }?.substringAfter(":")?.trim()?.ifBlank { null }
        val year = metaValue("Tahun")?.toIntOrNull()
            ?: metaValue("Year")?.toIntOrNull()
            ?: yearOf(rawTitle)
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
        val recs = doc.select("article.item, .item-infinite").mapNotNull { toSearchResponse(it) }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            .take(12)

        val response = newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.recommendations = recs
            addActors(actors)
            addTrailer(trailer)
            score?.let { this.score = Score.from10(it) }
        }
        val tmdbHints = listOfNotNull(metaValue("Country"), metaValue("Negara"))
        TmdbHelper.enrich(response, isMovie = true, hints = tmdbHints)
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val slug = data.substringBefore("?").trimEnd('/').substringAfterLast('/')
        if (slug.isBlank()) throw ErrorLoadingException("Slug film AyoNonton tidak valid.")

        val dataHtml = runCatching {
            app.post(
                "$sharerBase/data.php",
                headers = headers + mapOf("Referer" to data, "Content-Type" to "application/x-www-form-urlencoded"),
                data = mapOf("movie" to slug),
                timeout = 20L
            ).text
        }.getOrDefault("")

        val providers = mutableListOf<String>()
        Regex("""[?&]iframe=([a-zA-Z0-9_-]+)""").findAll(dataHtml).forEach { m ->
            providers.add(m.groupValues[1])
        }
        if (providers.isEmpty() && !dataHtml.trim().equals("none", true)) {
            // Fallback ke dua provider standar AyoNonton bila data.php tidak mengembalikan link
            providers.addAll(listOf("g-hydrax", "gdframe"))
        }

        val uniqueProviders = providers.distinct()
        if (uniqueProviders.isEmpty()) {
            throw ErrorLoadingException("Server video belum tersedia untuk judul AyoNonton ini.")
        }

        var found = false
        val seenLinks = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = { link ->
            if (seenLinks.add(link.url)) {
                found = true
                callback(link)
            }
        }
        val seenSubs = mutableSetOf<String>()
        val dedupSubs: (SubtitleFile) -> Unit = { sub ->
            if (seenSubs.add(sub.url)) subtitleCallback(sub)
        }

        for (prov in uniqueProviders) {
            runCatching {
                val pUrl = "$sharerBase/$prov.php?movie=${URLEncoder.encode(slug, "UTF-8")}"
                val pHtml = app.get(
                    pUrl,
                    headers = headers + mapOf("Referer" to "$sharerBase/play-ads.php?movie=$slug&iframe=$prov"),
                    timeout = 20L
                ).text
                val iframes = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(pHtml).map { m ->
                        val raw = m.groupValues[1].trim()
                        if (raw.startsWith("//")) "https:$raw" else raw
                    }.distinct().toList()
                for (rawEmbed in iframes) {
                    val vidParam = Regex("""[?&]v=([A-Za-z0-9_-]+)""").find(rawEmbed)?.groupValues?.getOrNull(1)
                    when {
                        rawEmbed.contains("playhydrax", true) || rawEmbed.contains("abyss", true) || rawEmbed.contains("hydrax", true) -> {
                            // playhydrax.com gagal TLS di beberapa jaringan; normalisasi ke abyssplayer.com
                            val abyssUrl = if (vidParam != null) "https://abyssplayer.com/?v=$vidParam" else rawEmbed
                            if (!extractAbyss(abyssUrl, pUrl, dedupSubs, counting) && vidParam != null) {
                                extractAbyss("https://player.abyssplayer.com/$vidParam", pUrl, dedupSubs, counting)
                            }
                        }
                        else -> {
                            loadExtractor(rawEmbed, pUrl, dedupSubs, counting)
                        }
                    }
                }
            }
        }
        if (!found) {
            throw ErrorLoadingException("Tautan putar AyoNonton belum tersedia atau gagal dibuka.")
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
            val page = app.get(embedUrl, headers = headers + mapOf("Referer" to refererUrl), timeout = 20L).text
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
}
