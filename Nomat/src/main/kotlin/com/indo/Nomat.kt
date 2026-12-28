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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

// NOMAT (nomat.world) — film dan serial subtitle Indonesia.
// Kartu beranda/pencarian memakai a[href*='/play/'] berisi .item dengan poster
// pada inline style .poster. Halaman detail mengarahkan tombol putar ke
// https://nontonhemat.link/?id=<id> yang memuat daftar server base64
// (.server-item[data-url]: FileLions, StreamWish, FileMoon, StreamHide).
class Nomat : MainAPI() {
    override var mainUrl = "https://nomat.world"
    override var name = "Nomat"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime
    )

    private val playerHost = "https://nontonhemat.link"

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
        "slug/film-baru-terpopuler/" to "Film Baru Terpopuler",
        "slug/film-terbaru/" to "Film Terbaru",
        "slug/film-terfavorit/" to "Film Terfavorit",
        "slug/film-box-office/" to "Box Office",
        "category/genre/serial-tv/" to "Serial TV",
        "category/genre/action/" to "Action",
        "category/genre/horror/" to "Horror",
        "category/genre/sci-fi/" to "Sci-Fi",
        "category/genre/romance/" to "Romance",
        "category/genre/history/" to "History",
        "category/genre/animasi/" to "Animasi"
    )

    private fun pageUrl(data: String, page: Int): String {
        val base = data.trim('/')
        return if (page <= 1) "$mainUrl/$base/" else "$mainUrl/$base/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetchDoc(pageUrl(request.data, page))
        val items = doc.select("a[href*='/play/']").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server. Coba lagi sebentar lagi.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/search/?searchval=$q")
        return doc.select("a[href*='/play/']").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun bgUrlOf(element: Element?): String? {
        if (element == null) return null
        val style = element.attr("style").ifBlank { element.attr("data-style") }
        val raw = Regex("""url\(\s*['"]?([^'")]+)['"]?\s*\)""", RegexOption.IGNORE_CASE)
            .find(style)?.groupValues?.getOrNull(1)?.trim()
            ?: element.attr("data-bg").trim().ifBlank { null }
            ?: element.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("data-lazy-src") }.ifBlank { img.attr("src") }
            }?.trim()?.ifBlank { null }
            ?: return null
        return fixUrlNull(raw)
            ?.replace(Regex("""(themoviedb\.org/t/p/)w\d+(?:_and_h\d+_face)?/"""), "${'$'}1w500/")
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^Nonton\s+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun toSearchResponse(linkEl: Element): SearchResponse? {
        val item = linkEl.selectFirst(".item") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        if (!href.contains("nomat", ignoreCase = true) && !href.contains("/play/", ignoreCase = true)) return null
        val rawTitle = item.selectFirst(".title")?.text()?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val poster = bgUrlOf(item.selectFirst(".poster")) ?: bgUrlOf(item)
        val score = item.selectFirst(".rtg")?.text()?.let {
            Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
        val year = yearOf(rawTitle)
        val quality = item.selectFirst(".qual")?.text()?.trim()?.ifBlank { null }
        val isSeries = Regex("""\b(?:season\s*\d+|s0*\d{1,2}|episode\s*\d+|serial)\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawTitle) ||
            href.contains("-season-", ignoreCase = true) ||
            href.contains("/serial-tv/", ignoreCase = true)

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
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst(".video-title h1, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = bgUrlOf(doc.selectFirst(".video-poster"))
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst(".video-synopsis")?.text()?.trim()
            ?.replace(Regex("""^Sinopsis\s*:\s*""", RegexOption.IGNORE_CASE), "")
            ?.takeIf { text ->
                val low = text.lowercase()
                text.length >= 20 && !low.contains("nonton film sub indo") && !low.contains("streaming gratis di nomat")
            }
        val tags = doc.select(".video-genre a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val countries = doc.select(".video-country a").map { it.text().trim() }.filter { it.isNotBlank() }
        val actors = doc.select(".video-actor a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val score = doc.selectFirst(".video-rating")?.text()?.let {
            Regex("""(\d+(?:\.\d+)?)\s*/\s*10""").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
        val year = doc.selectFirst(".video-duration a[href*='/category/year/']")?.text()?.trim()?.toIntOrNull()
            ?: yearOf(rawTitle)
        val duration = doc.select(".video-duration").map { it.text().trim() }
            .firstOrNull { it.contains("Durasi", true) }
            ?.let { parseDuration(it) }
        val recommendations = doc.select("a[href*='/play/']")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }

        val season = Regex("""(?:\bseason\s*|\bs0*)(\d{1,2})\b""", RegexOption.IGNORE_CASE)
            .find(rawTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1

        // Cek tautan episode di .video-episodes bila halaman adalah serial TV.
        val epLinks = doc.select(".video-episodes a[href]")
            .mapNotNull { el ->
                val href = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                if (!href.contains("nontonhemat", true) && !href.contains("/play/", true)) return@mapNotNull null
                val epNum = Regex("""(\d+)""").find(el.text().trim())?.groupValues?.get(1)?.toIntOrNull()
                Pair(href, epNum)
            }
            .distinctBy { it.first }
            .sortedBy { it.second ?: 0 }

        val isSeries = epLinks.isNotEmpty() ||
            Regex("""\b(?:season\s*\d+|s0*\d{1,2}|serial)\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawTitle) ||
            url.contains("-season-", ignoreCase = true)

        val playerDataUrl = doc.selectFirst(".video-player a[href*='nontonhemat']")
            ?.attr("href")?.let { fixUrlNull(it) }
            ?: doc.selectFirst(".video-player iframe[src], .video-player iframe[data-src]")
                ?.let { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }) }
            ?: url

        val response = if (isSeries) {
            val episodes = if (epLinks.isNotEmpty()) {
                epLinks.mapIndexed { idx, (href, epNum) ->
                    val n = epNum ?: (idx + 1)
                    newEpisode(href) {
                        this.name = "Episode $n"
                        this.season = season
                        this.episode = n
                    }
                }
            } else {
                listOf(
                    newEpisode(playerDataUrl) {
                        this.name = "Episode 1"
                        this.season = season
                        this.episode = 1
                    }
                )
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                addActors(actors)
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, playerDataUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                addActors(actors)
                score?.let { this.score = Score.from10(it) }
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = countries + tags)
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

    private fun decodeEmbedAttr(raw: String): String {
        val cleaned = raw.trim()
            .replace("&amp;", "&")
            .replace("&#038;", "&")
        if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true)) return cleaned
        if (cleaned.startsWith("//")) return "https:$cleaned"
        val urlSafe = cleaned.replace('-', '+').replace('_', '/')
        val pad = (4 - urlSafe.length % 4) % 4
        val padded = urlSafe + "=".repeat(pad)
        return runCatching {
            val decoded = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
                .replace("&amp;", "&")
            when {
                decoded.startsWith("http://", true) || decoded.startsWith("https://", true) -> decoded
                decoded.startsWith("//") -> "https:$decoded"
                else -> cleaned
            }
        }.getOrDefault(cleaned)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val playerUrl = when {
            data.contains("nontonhemat", true) -> data
            else -> {
                val fromPage = runCatching {
                    val d = fetchDoc(data)
                    d.selectFirst(".video-player a[href*='nontonhemat']")?.attr("href")
                        ?: d.selectFirst(".video-player iframe[src], .video-player iframe[data-src]")
                            ?.let { it.attr("src").ifBlank { it.attr("data-src") } }
                }.getOrNull()
                if (!fromPage.isNullOrBlank()) {
                    fixUrlNull(fromPage) ?: fromPage
                } else {
                    val slugPart = data.substringBefore('?').trimEnd('/')
                    val id = slugPart.substringAfterLast("-").takeIf { it.all { ch -> ch.isDigit() } }
                        ?: Regex("""[?&]id=([^&]+)""").find(data)?.groupValues?.getOrNull(1)
                        ?: slugPart.substringAfterLast("-")
                    if (id.isBlank()) throw ErrorLoadingException("ID pemutar $name tidak ditemukan.")
                    "$playerHost/?id=$id"
                }
            }
        }

        val playerDoc = fetchDoc(playerUrl, headers + mapOf("Referer" to "$mainUrl/", "Origin" to mainUrl))
        val playerText = playerDoc.text().trim()
        if (playerText.contains("Invalid Credentials", ignoreCase = true)) {
            throw ErrorLoadingException("Server pemutar $name (nontonhemat.link) menolak akses / ID tidak valid. Situs mungkin mengganti domain pemutar.")
        }

        val embeds = mutableListOf<String>()
        playerDoc.select(".server-item[data-url], [data-url], [data-embed], [data-src]").forEach { el ->
            val raw = el.attr("data-url")
                .ifBlank { el.attr("data-embed") }
                .ifBlank { el.attr("data-src") }
                .trim()
            if (raw.isBlank()) return@forEach
            val decoded = decodeEmbedAttr(raw)
            if (decoded.startsWith("http", true)) embeds.add(decoded)
        }
        playerDoc.select("iframe[src], iframe[data-src]").forEach { el ->
            val raw = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            fixUrlNull(raw)?.let { embeds.add(it) }
        }

        val uniqueEmbeds = embeds
            .filterNot { it.contains("youtube.com", true) || it.contains("youtu.be", true) || it.contains("google.com/recaptcha", true) }
            .distinct()
        if (uniqueEmbeds.isEmpty()) {
            throw ErrorLoadingException("Tidak ada server pemutar di halaman $name ini (host: ${runCatching { URI(playerUrl).host }.getOrDefault(playerHost)}).")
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

        val diagnostics = mutableListOf<String>()
        for (src in uniqueEmbeds) {
            val hostLabel = runCatching { URI(src).host.orEmpty().removePrefix("www.") }.getOrDefault("embed")
            runCatching {
                val before = seenLinks.size
                loadExtractor(src, playerUrl, dedupSubs, counting)
                if (seenLinks.size == before) {
                    extractPackedMedia(src, playerUrl, counting)
                }
                if (seenLinks.size == before) diagnostics.add("$hostLabel: kosong")
            }.onFailure { err ->
                diagnostics.add("$hostLabel: ${err.javaClass.simpleName}")
            }
        }
        if (!foundAny) {
            val detail = if (diagnostics.isNotEmpty()) " (${diagnostics.take(4).joinToString(", ")})" else ""
            throw ErrorLoadingException("Tautan putar $name gagal diambil dari server$detail.")
        }
        return true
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
