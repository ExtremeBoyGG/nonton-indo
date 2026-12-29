package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder

// PencuriMovie (pencurimovie.cfd, tema WordPress Sahifa).
// Halaman detail memuat iframe pencuri-sub-scraper/player.php?id=...
// yang menyertakan embed HGCloud, ID VOE (dari URL subtitle vtt/<id>_*.srt),
// dan file subtitle Malay/English/Indonesian (.srt).
class PencuriMovie : MainAPI() {
    override var mainUrl = "https://pencurimovie.cfd"
    override var name = "PencuriMovie"
    override val hasMainPage = true
    override var lang = "ms"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.AsianDrama
    )

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Accept-Language" to "ms-MY,ms;q=0.9,id;q=0.8,en;q=0.7",
            "Referer" to "$mainUrl/"
        )

    private suspend fun fetchDoc(url: String): Document {
        var lastError: Exception? = null
        repeat(2) {
            try {
                return app.get(url, headers = headers, timeout = 20L).document
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw ErrorLoadingException("$name tidak menjawab: ${lastError?.message ?: "timeout"}")
    }

    override val mainPage = mainPageOf(
        "category/pencuri-movie/" to "Pencuri Movie",
        "category/kepala-bergetar-malay-drama/" to "Kepala Bergetar",
        "" to "Terbaru"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}page/$page/"
        val doc = fetchDoc(url)
        val items = parseCards(doc)
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return parseCards(doc)
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val containers = doc.select("article.item-list, li.first-news, li.other-news, .cat-box-content li")
        for (el in containers) {
            val a = el.selectFirst("h2.post-box-title a, h2.post-title a, .post-thumbnail a, a[href]") ?: continue
            val href = fixUrlNull(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl) || href.contains("/category/") || href.contains("/tag/")) continue
            val rawTitle = el.selectFirst("h2.post-box-title a, h2.post-title a")?.text()?.trim()?.ifBlank { null }
                ?: a.attr("title").trim().ifBlank { null }
                ?: continue
            if (!seen.add(href)) continue
            val poster = el.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }.takeIf { !it.startsWith("data:") }
            }?.let { fixUrlNull(it) }
                ?.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
            val title = cleanTitle(rawTitle)
            val year = yearOf(rawTitle)
            val isSeries = Regex("""(?i)\b(?:episod|episode|ep)\s*\d+\b""").containsMatchIn(rawTitle)
            results.add(
                if (isSeries) {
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
            )
        }
        return results
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""(?i)\s+(?:sub|dub)\s*(?:in\s+)?malay.*$"""), "")
        .replace(Regex("""(?i)\s+malay\s+dub.*$"""), "")
        .replace(Regex("""(?i)\s+pencuri\s+movies?.*$"""), "")
        .replace(Regex("""(?i)\s+tonton\s+drama.*$"""), "")
        .replace(Regex("""(?i)\s+episod\s*\d+.*$"""), "")
        .replace(Regex("""\s+(?:19|20)\d{2}$"""), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst("h1.post-title, h1.entry-title, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = fixUrlNull(doc.selectFirst("meta[property='og:image']")?.attr("content"))
            ?.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
        val plot = doc.select(".entry p")
            .map { it.text().trim() }
            .firstOrNull { it.length >= 40 && !it.lowercase().contains("pencuri movie") }
        val year = yearOf(rawTitle)
        val epNum = Regex("""(?i)\bepisod\s*(\d+)\b""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val isSeries = epNum != null
        val tags = doc.select(".post-cats a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val response = if (isSeries) {
            val episodes = listOf(
                newEpisode(url) {
                    this.name = "Episode $epNum"
                    this.season = 1
                    this.episode = epNum
                }
            )
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
        val hints = if (tags.any { it.contains("Kepala Bergetar", true) || it.contains("Malay Drama", true) }) {
            listOf("Malaysia")
        } else emptyList()
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = hints)
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchDoc(data)
        val iframes = doc.select("iframe[src], iframe[data-src]")
            .mapNotNull { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }.trim()) }
            .filterNot { it.contains("youtube.com") || it.contains("youtu.be") }
            .distinct()
        if (iframes.isEmpty()) {
            throw ErrorLoadingException("Tidak ada pemutar di halaman $name ini.")
        }
        var found = false
        val counting: (ExtractorLink) -> Unit = { link ->
            found = true
            callback(link)
        }
        val seenSubs = mutableSetOf<String>()
        for (embedUrl in iframes) {
            runCatching {
                if (embedUrl.contains("pencuri-sub-scraper/player.php", true)) {
                    val pHtml = app.get(embedUrl, headers = headers + ("Referer" to data), timeout = 20L).text
                    // Subtitle Malay/English/Indonesian dari player.php
                    Regex("""https?://[^"'\\\s<>]+\.(?:srt|vtt)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
                        .findAll(pHtml).map { it.value }.distinct().forEach { subUrl ->
                            if (seenSubs.add(subUrl)) {
                                val lang = when {
                                    subUrl.contains("_id", true) -> "Indonesian"
                                    subUrl.contains("_ms", true) -> "Malay"
                                    subUrl.contains("_en", true) -> "English"
                                    else -> "Subtitle"
                                }
                                subtitleCallback(newSubtitleFile(lang, subUrl))
                            }
                        }
                    // VOE ID muncul di path subtitle vtt/<id>_*.srt — resolusi dari IP perangkat
                    val voeIds = Regex("""/vtt/([a-z0-9]{8,20})_[a-z]{2}\.(?:srt|vtt)""", RegexOption.IGNORE_CASE)
                        .findAll(pHtml).map { it.groupValues[1] }.distinct().toList()
                    for (vid in voeIds) {
                        if (extractVoe("https://voe.sx/e/$vid", embedUrl, counting)) break
                    }
                    // Mirror embed eksternal (hgcloud.to, voe.sx, dsb.)
                    val mirrors = Regex(
                        """https?://(?:hgcloud\.to|voe\.sx|streamtape\.com|morencius\.com|luplaylu\.com|filemoon\.[a-z]+)/[^\s"'\\<>]+""",
                        RegexOption.IGNORE_CASE
                    ).findAll(pHtml.replace("\\/", "/")).map { it.value }.distinct().take(6).toList()
                    for (mirror in mirrors) {
                        runCatching {
                            when {
                                mirror.contains("voe.", true) -> extractVoe(mirror, embedUrl, counting)
                                mirror.contains("hgcloud", true) || mirror.contains("streamhg", true) ||
                                    mirror.contains("vibuxer", true) || mirror.contains("ghbrisk", true) ->
                                    extractStreamHg(mirror, embedUrl, counting)
                                mirror.contains("morencius", true) ->
                                    extractPackedMedia(mirror, embedUrl, counting, sourceLabel = "EarnVid")
                                else -> loadExtractor(mirror, embedUrl, subtitleCallback, counting)
                            }
                        }
                    }
                } else if (embedUrl.contains("voe.", true)) {
                    extractVoe(embedUrl, data, counting)
                } else {
                    loadExtractor(embedUrl, data, subtitleCallback, counting)
                }
            }
        }
        if (!found) {
            throw ErrorLoadingException("Tautan putar $name gagal diambil dari server.")
        }
        return true
    }

    private suspend fun extractVoe(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            var html = app.get(embedUrl, headers = headers + ("Referer" to refererUrl), timeout = 20L).text
            var finalUrl = embedUrl
            val redir = Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""")
                .find(html)?.groupValues?.getOrNull(1)
            if (redir != null) {
                finalUrl = redir
                html = app.get(redir, headers = headers + ("Referer" to embedUrl), timeout = 20L).text
            }
            val jsonTag = Regex(
                """<script\s+type="application/json"[^>]*>([\s\S]*?)</script>""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)?.trim() ?: return false
            val encoded = JSONArray(jsonTag).optString(0)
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

    private suspend fun extractStreamHg(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val code = Regex("""/(?:e|embed|d|v)/([A-Za-z0-9_-]+)""")
            .find(embedUrl)?.groupValues?.getOrNull(1)
        val candidates = if (code != null) {
            listOf("https://vibuxer.com/e/$code", "https://ghbrisk.com/e/$code", embedUrl).distinct()
        } else listOf(embedUrl)
        for (candidate in candidates) {
            if (extractPackedMedia(candidate, refererUrl, callback, sourceLabel = "StreamHG")) return true
        }
        return false
    }

    private suspend fun extractPackedMedia(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit,
        sourceLabel: String = name
    ): Boolean {
        val html = runCatching {
            app.get(embedUrl, headers = headers + mapOf("Referer" to refererUrl), timeout = 15L).text
        }.getOrNull() ?: return false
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
        if (urls.isEmpty()) return false
        val reqHeaders = if (sourceLabel.equals("EarnVid", ignoreCase = true)) {
            mapOf(
                "Referer" to "$origin/",
                "User-Agent" to (headers["User-Agent"] ?: "Mozilla/5.0"),
                "Accept" to "*/*"
            )
        } else {
            mapOf(
                "Referer" to "$origin/", "Origin" to origin,
                "User-Agent" to (headers["User-Agent"] ?: "Mozilla/5.0"),
                "Accept" to "*/*"
            )
        }
        var emitted = false
        for (url in urls) {
            if (url.contains(".m3u8", true)) {
                emitM3u8Safely(sourceLabel, url, "$origin/", reqHeaders, callback)
                emitted = true
            } else {
                callback(
                    newExtractorLink(sourceLabel, sourceLabel, url, type = ExtractorLinkType.VIDEO) {
                        this.quality = Qualities.Unknown.value
                        this.referer = "$origin/"
                        this.headers = reqHeaders
                    }
                )
                emitted = true
            }
        }
        return emitted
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
