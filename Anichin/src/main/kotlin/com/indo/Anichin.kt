package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

// Anichin (anichin.moe, WordPress AnimeStream).
// Fansub donghua subtitle Indonesia. Dropdown server memakai Base64 iframe
// (OK.ru, Dailymotion, Rumble, Morencius packed HLS, play.d.tube).
class Anichin : MainAPI() {
    override var mainUrl = "https://anichin.moe"
    override var name = "Anichin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime, TvType.AsianDrama, TvType.TvSeries, TvType.Movie
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Rilisan Terbaru",
        "anime/?status=ongoing&order=update" to "Donghua Ongoing",
        "anime/?status=completed&order=update" to "Donghua Tamat",
        "anime/?type=movie&order=update" to "Donghua Movie",
        "anime/?order=popular" to "Donghua Populer"
    )

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""\s+(?:Episode|Ep)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Subtitle\s+Indonesia.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Sub\s+Indo.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Tamat\b.*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun Element.posterUrl(): String? {
        val src = attr("data-src").ifBlank { null }
            ?: attr("data-lazy-src").ifBlank { null }
            ?: attr("src").ifBlank { null }
            ?: return null
        if (src.startsWith("data:")) return null
        return fixUrlNull(src)
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst(".bsx a[href], a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = el.selectFirst("img")
        val rawTitle = a.attr("title").trim()
            .ifBlank { el.selectFirst(".tt, h2, h3")?.text()?.trim().orEmpty() }
            .ifBlank { img?.attr("alt")?.trim().orEmpty() }
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val epText = el.selectFirst(".epx")?.text()?.trim().orEmpty()
        val epNum = Regex("""(?:Ep|Episode)\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val typeText = el.selectFirst(".typez")?.text()?.trim().orEmpty()
        val isMovie = typeText.equals("Movie", true)
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = img?.posterUrl()
            }
        } else {
            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = img?.posterUrl()
                if (epNum != null) addSub(epNum)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val url = when {
            data.isBlank() && page <= 1 -> "$mainUrl/"
            data.isBlank() -> "$mainUrl/page/$page/"
            data.contains("?") -> if (page <= 1) "$mainUrl/$data" else "$mainUrl/$data&page=$page"
            else -> if (page <= 1) "$mainUrl/$data" else "$mainUrl/${data.trimEnd('/')}/page/$page/"
        }
        val res = app.get(url, headers = headers, timeout = 20L)
        if (res.code == 404) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val items = res.document.select("article.bs, .listupd article")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.size >= 10)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select("article.bs, .listupd article")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val originalUrl = fixUrl(url)
        var targetUrl = originalUrl
        var doc = app.get(targetUrl, headers = headers, timeout = 20L).document

        // Jika dibuka dari tautan episode beranda, pindah ke halaman seri
        if (!targetUrl.contains("/series/")) {
            val seriesLink = doc.selectFirst("a[href*='/series/'], .allc a[href], .nvs.nvsc a[href]")
                ?.attr("href")?.let { fixUrlNull(it) }
            if (seriesLink != null && !seriesLink.endsWith("/series/") && !seriesLink.endsWith("/anime/")) {
                targetUrl = seriesLink
                doc = app.get(targetUrl, headers = headers, timeout = 20L).document
            }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val poster = doc.selectFirst(".thumb img, meta[property=og:image]")?.let { el ->
            if (el.tagName() == "meta") el.attr("content") else el.posterUrl()
        }?.let { fixUrlNull(it) }
        val plot = doc.selectFirst(".entry-content[itemprop=description], .synp .entry-content, .desc")
            ?.text()?.trim()?.takeIf { it.length > 15 }
        val genres = doc.select(".genxed a, .genres a").map { it.text().trim() }.filter { it.isNotBlank() }
        val year = doc.selectFirst(".spe span:contains(Released), .spe span:contains(Rilis)")
            ?.text()?.let { Regex("""\b((?:19|20)\d{2})\b""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        val typeText = doc.selectFirst(".spe span:contains(Type), .spe span:contains(Tipe)")?.text().orEmpty()
        val isMovie = typeText.contains("Movie", true)
        val season = Regex("""(?i)\b(?:season|s)\s*(\d{1,2})\b""").find(rawTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

        val episodes = doc.select(".eplister ul li a[href]").mapNotNull { a ->
            val epHref = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val numStr = a.selectFirst(".epl-num")?.text()?.trim().orEmpty()
            val epTitle = a.selectFirst(".epl-title")?.text()?.trim().orEmpty()
            val epNum = Regex("""(\d+)""").find(numStr)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""episode[\s\-]*(\d+)""", RegexOption.IGNORE_CASE).find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
            newEpisode(epHref) {
                this.name = epNum?.let { "Episode $it" } ?: epTitle.ifBlank { "Episode" }
                this.season = season
                this.episode = epNum
            }
        }.distinctBy { it.data }.sortedBy { it.episode ?: Int.MAX_VALUE }.toMutableList()

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode(originalUrl) {
                    this.name = if (isMovie) "Movie" else "Episode 1"
                    this.season = season
                    this.episode = 1
                }
            )
        }

        val response = if (isMovie && episodes.size <= 1) {
            newMovieLoadResponse(title, targetUrl, TvType.Movie, episodes.first().data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
            }
        } else {
            newTvSeriesLoadResponse(title, targetUrl, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
            }
        }
        TmdbHelper.enrich(response, isMovie = isMovie && episodes.size <= 1, hints = listOf("China"))
        return response
    }

    private fun unpackDeanEdwards(html: String): String? {
        val m = Regex(
            """eval\(function\(p,a,c,k,e,d\)\{.+?\}\('((?:\\.|[^'])*)',(\d+),(\d+),'((?:\\.|[^'])*)'\.split\('\|'\)(?:,0,\{\})?\)\)""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        ).find(html) ?: return null
        var p = m.groupValues[1]
        val radix = m.groupValues[2].toIntOrNull() ?: return null
        val count = m.groupValues[3].toIntOrNull() ?: return null
        val words = m.groupValues[4].split('|')
        val alpha = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun toBase(n: Int, b: Int): String {
            if (n == 0) return "0"
            var num = n
            val sb = StringBuilder()
            while (num > 0) {
                sb.append(alpha[num % b])
                num /= b
            }
            return sb.reverse().toString()
        }
        for (i in count - 1 downTo 0) {
            val w = words.getOrNull(i)
            if (!w.isNullOrEmpty()) {
                val tok = toBase(i, radix)
                p = p.replace(Regex("""\b${Regex.escape(tok)}\b"""), Regex.escapeReplacement(w))
            }
        }
        return p
    }

    private suspend fun extractPackedMedia(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = runCatching {
            URI(embedUrl).let { "${it.scheme}://${it.authority}" }
        }.getOrDefault(mainUrl)
        val html = app.get(
            embedUrl,
            headers = mapOf("User-Agent" to userAgent, "Referer" to refererUrl),
            timeout = 20L
        ).text
        val unpacked = unpackDeanEdwards(html) ?: html
        val stream = Regex("""file\s*:\s*["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']""")
            .find(unpacked)?.groupValues?.getOrNull(1)
            ?: return false
        val linkHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$origin/",
            "Origin" to origin,
            "Accept" to "*/*"
        )
        val isHls = stream.contains(".m3u8", true)
        if (isHls) {
            val hasSplitAudio = runCatching {
                app.get(stream, headers = linkHeaders, timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val parsed = if (hasSplitAudio) emptyList() else runCatching {
                M3u8Helper.generateM3u8(name, stream, "$origin/", headers = linkHeaders)
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                parsed.forEach { callback(it) }
                return true
            }
        }
        callback(
            newExtractorLink(
                name,
                "$name Mirror",
                stream,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = "$origin/"
                this.headers = linkHeaders
            }
        )
        return true
    }

    private suspend fun extractOkRu(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(
            embedUrl,
            headers = mapOf("User-Agent" to userAgent, "Referer" to refererUrl),
            timeout = 20L
        ).text
        val rawOpt = Regex("""data-options=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
            ?: return false
        val decoded = rawOpt
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&#34;", "\"")
            .replace("&#39;", "'")
        val metaStr = JSONObject(decoded).optJSONObject("flashvars")?.optString("metadata")
            ?.takeIf { it.isNotBlank() && it != "null" } ?: return false
        val meta = JSONObject(metaStr)
        val okHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "https://ok.ru/",
            "Accept" to "*/*"
        )
        var emitted = false
        val hlsUrl = meta.optString("hlsManifestUrl").trim()
        if (hlsUrl.startsWith("http")) {
            val hasSplitAudio = runCatching {
                app.get(hlsUrl, headers = okHeaders, timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val parsed = if (hasSplitAudio) emptyList() else runCatching {
                M3u8Helper.generateM3u8("OK.ru", hlsUrl, "https://ok.ru/", headers = okHeaders)
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                parsed.forEach { callback(it) }
                emitted = true
            } else {
                callback(
                    newExtractorLink("OK.ru", "OK.ru HLS", hlsUrl, type = ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                        this.referer = "https://ok.ru/"
                        this.headers = okHeaders
                    }
                )
                emitted = true
            }
        }
        val videos = meta.optJSONArray("videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val vUrl = v.optString("url").trim()
                if (!vUrl.startsWith("http")) continue
                val vName = v.optString("name").lowercase()
                val q = when {
                    vName.contains("full") || vName.contains("1080") -> Qualities.P1080.value
                    vName.contains("hd") || vName.contains("720") -> Qualities.P720.value
                    vName.contains("sd") || vName.contains("480") -> Qualities.P480.value
                    vName.contains("low") || vName.contains("360") -> Qualities.P360.value
                    vName.contains("lowest") || vName.contains("240") -> Qualities.P240.value
                    else -> Qualities.Unknown.value
                }
                callback(
                    newExtractorLink("OK.ru", "OK.ru ${vName.uppercase()}", vUrl, type = ExtractorLinkType.VIDEO) {
                        this.quality = q
                        this.referer = "https://ok.ru/"
                        this.headers = okHeaders
                    }
                )
                emitted = true
            }
        }
        return emitted
    }

    private suspend fun extractDailymotion(
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val dmId = Regex("""(?:video/|player/[^?]+\.html\?video=|dai\.ly/)([a-zA-Z0-9]+)""")
            .find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
        val metaText = app.get(
            "https://www.dailymotion.com/player/metadata/video/$dmId",
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to "https://geo.dailymotion.com/"
            ),
            timeout = 20L
        ).text
        val m3u8Url = Regex(""""type"\s*:\s*"application/x-mpegURL"\s*,\s*"url"\s*:\s*"([^"]+)"""")
            .find(metaText)?.groupValues?.getOrNull(1)?.replace("\\/", "/")
            ?: Regex(""""url"\s*:\s*"([^"]+\.m3u8[^"]*)"""")
                .find(metaText)?.groupValues?.getOrNull(1)?.replace("\\/", "/")
            ?: return false
        val dmHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "https://www.dailymotion.com/",
            "Accept" to "*/*"
        )
        val hasSplitAudio = runCatching {
            app.get(m3u8Url, headers = dmHeaders, timeout = 6L).text
                .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
        }.getOrDefault(false)
        val parsed = if (hasSplitAudio) emptyList() else runCatching {
            M3u8Helper.generateM3u8("Dailymotion", m3u8Url, "https://www.dailymotion.com/", headers = dmHeaders)
        }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) {
            parsed.forEach { callback(it) }
            return true
        }
        callback(
            newExtractorLink("Dailymotion", "Dailymotion", m3u8Url, type = ExtractorLinkType.M3U8) {
                this.quality = Qualities.Unknown.value
                this.referer = "https://www.dailymotion.com/"
                this.headers = dmHeaders
            }
        )
        return true
    }

    private suspend fun extractRumble(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val rid = Regex("""/embed/([a-zA-Z0-9]+)""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: return false
        val text = app.get(
            "https://rumble.com/embedJS/u3/?request=video&ver=2&v=$rid",
            headers = mapOf("User-Agent" to userAgent, "Referer" to refererUrl),
            timeout = 20L
        ).text
        val uaObj = JSONObject(text).optJSONObject("ua") ?: return false
        var emitted = false
        val rHeaders = mapOf("User-Agent" to userAgent, "Referer" to "https://rumble.com/", "Accept" to "*/*")
        for (fmt in listOf("hls", "mp4")) {
            val fObj = uaObj.optJSONObject(fmt) ?: continue
            val keys = fObj.keys()
            while (keys.hasNext()) {
                val resKey = keys.next()
                val vUrl = fObj.optJSONObject(resKey)?.optString("url")?.trim().orEmpty()
                if (!vUrl.startsWith("http")) continue
                val isHls = fmt == "hls" || vUrl.contains(".m3u8", true)
                val q = resKey.toIntOrNull() ?: Qualities.Unknown.value
                callback(
                    newExtractorLink(
                        "Rumble",
                        "Rumble ${resKey}p",
                        vUrl,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.quality = q
                        this.referer = "https://rumble.com/"
                        this.headers = rHeaders
                    }
                )
                emitted = true
            }
        }
        return emitted
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 20L).document
        val embeds = linkedSetOf<String>()

        // 1. Iframe aktif di halaman
        doc.select("iframe[src], iframe[data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.isNotBlank() && !src.contains("youtube")) fixUrlNull(src)?.let { embeds.add(it) }
        }

        // 2. Dropdown server Base64 (<option value="PH..."><iframe ...>)
        doc.select("select.mirror option[value], option[value]").forEach { opt ->
            val rawVal = opt.attr("value").trim()
            if (rawVal.length < 20) return@forEach
            val decoded = runCatching {
                String(Base64.decode(rawVal, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: return@forEach
            Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(decoded)
                ?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.startsWith("http") || it.startsWith("//") }
                ?.let { fixUrlNull(it) }
                ?.let { embeds.add(it) }
        }

        if (embeds.isEmpty()) {
            throw ErrorLoadingException("Tautan video $name tidak ditemukan.")
        }

        var found = false
        val seen = mutableSetOf<String>()
        val failedHosts = mutableListOf<String>()
        val counting: (ExtractorLink) -> Unit = { link ->
            if (seen.add(link.url)) {
                found = true
                callback(link)
            }
        }
        for (embed in embeds) {
            val before = seen.size
            runCatching {
                when {
                    embed.contains("ok.ru/videoembed", true) ->
                        extractOkRu(embed, data, counting)
                    embed.contains("dailymotion.com", true) || embed.contains("dai.ly", true) ->
                        extractDailymotion(embed, counting)
                    embed.contains("rumble.com/embed", true) ->
                        extractRumble(embed, data, counting)
                    embed.contains("morencius", true) || embed.contains("earnvid", true) ->
                        extractPackedMedia(embed, data, counting)
                    else -> Unit
                }
                if (seen.size == before) {
                    loadExtractor(embed, data, subtitleCallback, counting)
                }
                if (seen.size == before && embed.contains("embed", true)) {
                    extractPackedMedia(embed, data, counting)
                }
            }
            if (seen.size == before) {
                val h = runCatching { URI(embed).host }.getOrNull() ?: embed
                failedHosts.add(h)
            }
        }
        if (!found) {
            throw ErrorLoadingException(
                "Gagal mengekstrak video dari $name. Host gagal: ${failedHosts.distinct().joinToString(", ")}"
            )
        }
        return true
    }
}
