package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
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

// Filmapik (filmapik.college) — film dan serial TV subtitle Indonesia.
// Kartu menggunakan article.card; daftar server film ada di halaman /play/
// (.player-option[data-url]), episode serial di /episodes/<slug>/.
class Filmapik : MainAPI() {
    override var mainUrl = "https://filmapik.college"
    override var name = "Filmapik"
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
        "category/action" to "Action",
        "category/drama" to "Drama",
        "category/comedy" to "Comedy",
        "category/horror" to "Horror",
        "category/thriller" to "Thriller",
        "category/adventure" to "Adventure",
        "category/crime" to "Crime",
        "category/science-fiction" to "Sci-Fi",
        "category/family" to "Family",
        "tvshows-genre/k-drama" to "K-Drama",
        "tvshows-genre/west-series" to "Serial Barat",
        "tvshows-genre/anime" to "Anime"
    )

    private fun pageUrl(data: String, page: Int): String {
        val base = data.trim('/')
        return when {
            base.isEmpty() && page <= 1 -> "$mainUrl/"
            base.isEmpty() -> "$mainUrl/page/$page"
            page <= 1 -> "$mainUrl/$base"
            else -> "$mainUrl/$base/page/$page"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetchDoc(pageUrl(request.data, page))
        val items = doc.select("article.card").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server. Coba lagi sebentar lagi.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return doc.select("article.card").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^Nonton\s+(?:Film|Serial|Drama)?\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return fixUrlNull(src)
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val img = element.selectFirst("img")
        val rawTitle = element.selectFirst("h2, h3, .card-title")?.text()?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val poster = img?.imageUrl()
        val year = yearOf(rawTitle)
        val isSeries = href.contains("/tvshows/") || href.contains("/episodes/")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
            ?: name
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content")?.let { fixUrlNull(it) }
            ?: doc.selectFirst("article img, main img")?.imageUrl()
        val plot = doc.select("meta[property='og:description']")
            .attr("content").trim().ifBlank { null }
            ?.takeUnless { it.lowercase().contains("nonton film") && it.lowercase().contains("subtitle indonesia") }
        val year = yearOf(rawTitle)
        val tags = doc.select("a[href*='/category/'], a[href*='/tvshows-genre/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct().take(10)
        val actors = doc.select("a[href*='/actor/'], a[href*='/cast/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct().take(15)
        val recommendations = doc.select("article.card")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            .take(12)

        val epLinks = doc.select("a[href*='/episodes/']").mapNotNull { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val m = Regex("""(?:season-(\d+)-)?episode-(\d+)""", RegexOption.IGNORE_CASE).find(href)
                ?: return@mapNotNull null
            Triple(href, m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toIntOrNull())
        }.distinctBy { it.first }.sortedWith(compareBy({ it.second }, { it.third ?: 0 }))

        val isSeries = url.contains("/tvshows/") || url.contains("/episodes/") || epLinks.isNotEmpty()
        val response = if (isSeries) {
            val episodes = if (epLinks.isNotEmpty()) {
                epLinks.map { (href, season, ep) ->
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
                this.recommendations = recommendations
                addActors(actors)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                addActors(actors)
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries)
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchDoc(data)
        val embeds = mutableListOf<String>()

        fun collect(d: Document) {
            d.select(".player-option[data-url], [data-server][data-url]").forEach { el ->
                fixUrlNull(el.attr("data-url").trim())?.let { embeds.add(it) }
            }
            d.select("iframe[src], iframe[data-src]").forEach { el ->
                val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
                if (src.isNotBlank() && !src.contains("youtube.com") && !src.contains("youtu.be")) {
                    fixUrlNull(src)?.let { embeds.add(it) }
                }
            }
        }
        collect(doc)

        // Film menyimpan server di sub-halaman /play/.
        if (embeds.isEmpty() && !data.trimEnd('/').endsWith("/play")) {
            val playUrl = doc.selectFirst("a[href$='/play/'], a[href$='/play']")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?: (data.trimEnd('/') + "/play/")
            runCatching { collect(fetchDoc(playUrl, headers + ("Referer" to data))) }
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
