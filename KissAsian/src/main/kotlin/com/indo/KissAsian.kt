package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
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
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// KissAsian (kissasians.pro, tema Dramacool/AnimeStream).
// Episode memuat iframe dramavideo.se yang membuka player.dramavideo.se
// dengan payload AES-256-CBC (keyHex/ivHex/encData di HTML).
class KissAsian : MainAPI() {
    override var mainUrl = "https://kissasians.pro"
    override var name = "KissAsian"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama, TvType.TvSeries, TvType.Movie
    )

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9,id;q=0.8",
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
        "drama/?status=&type=&order=update" to "Latest Update",
        "drama/?status=&type=&order=popular" to "Popular Drama",
        "drama/?country%5B%5D=south-korea&order=update" to "Korean Drama",
        "drama/?country%5B%5D=japan&order=update" to "Japanese Drama",
        "drama/?country%5B%5D=china&order=update" to "Chinese Drama",
        "drama/?country%5B%5D=thailand&order=update" to "Thai Drama",
        "drama/?country%5B%5D=taiwan&order=update" to "Taiwan Drama",
        "genres/romance/" to "Romance",
        "genres/action/" to "Action",
        "genres/fantasy/" to "Fantasy",
        "genres/comedy/" to "Comedy"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl/${request.data}"
        } else {
            val base = request.data.substringBefore("?")
            val query = request.data.substringAfter("?", "")
            val suffix = if (query.isNotBlank()) "?$query" else ""
            "$mainUrl/${base}page/$page/$suffix"
        }
        val doc = fetchDoc(url)
        val items = doc.select("article.bs, div.bs").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return doc.select("article.bs, div.bs").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""\s+(?:Episode|Ep\.?)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return if (src.startsWith("data:")) null else fixUrlNull(src)
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val rawTitle = el.selectFirst(".eggtitle, .tt")?.text()?.trim()?.ifBlank { null }
            ?: a.attr("title").trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val poster = el.selectFirst("img")?.imageUrl()
        val year = yearOf(rawTitle)
        return newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
            this.posterUrl = poster
            this.year = year
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var doc = fetchDoc(url)
        var targetUrl = url
        // Bila user membuka kartu episode langsung, lompat ke halaman induk drama.
        if (url.contains("-episode-", true)) {
            val parent = doc.selectFirst(".allc a[href], .breadcrumb a[href*='/drama/']")
                ?.let { fixUrlNull(it.attr("href")) }
            if (parent != null) {
                targetUrl = parent
                doc = fetchDoc(parent)
            }
        }
        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = fixUrlNull(doc.selectFirst("meta[property='og:image']")?.attr("content"))
            ?: doc.selectFirst(".thumb img")?.imageUrl()
        val plot = doc.selectFirst(".entry-content p, [itemprop='description'] p")
            ?.text()?.trim()?.ifBlank { null }
        val year = yearOf(rawTitle) ?: doc.selectFirst(".spe span:contains(Released)")?.text()?.let { yearOf(it) }
        val tags = doc.select(".genxed a, a[href*='/genres/']").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val country = doc.selectFirst(".spe a[href*='/country/']")?.text()?.trim()
        val recs = doc.select("article.bs, div.bs").mapNotNull { toSearchResponse(it) }
            .filterNot { it.url == targetUrl }
            .take(12)

        val epLinks = doc.select(".eplister ul li a[href]")
            .mapNotNull { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                val num = a.selectFirst(".epl-num")?.text()?.trim()?.toIntOrNull()
                    ?: Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val epName = a.selectFirst(".epl-title")?.text()?.trim()?.ifBlank { null }
                Triple(href, num, epName)
            }
            .distinctBy { it.first }
            .sortedBy { it.second ?: 0 }

        val episodes = if (epLinks.isNotEmpty()) {
            epLinks.mapIndexed { idx, (href, num, epName) ->
                newEpisode(href) {
                    this.name = epName ?: "Episode ${num ?: (idx + 1)}"
                    this.season = 1
                    this.episode = num ?: (idx + 1)
                }
            }
        } else {
            listOf(newEpisode(url) { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
        }

        val response = newTvSeriesLoadResponse(title, targetUrl, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.recommendations = recs
        }
        TmdbHelper.enrich(response, isMovie = false, hints = listOfNotNull(country))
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
        doc.select("iframe[src], iframe[data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.isNotBlank() && !src.contains("youtube.com") && !src.contains("youtu.be")) {
                fixUrlNull(src)?.let { embeds.add(it) }
            }
        }
        doc.select("select.mirror option[value]").forEach { opt ->
            val valStr = opt.attr("value").trim()
            if (valStr.length > 10) {
                runCatching {
                    val decoded = String(Base64.decode(valStr, Base64.DEFAULT), Charsets.UTF_8)
                    Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                        .find(decoded)?.groupValues?.getOrNull(1)?.let { fixUrlNull(it) }?.let { embeds.add(it) }
                }
            }
        }
        val unique = embeds.distinct()
        if (unique.isEmpty()) {
            throw ErrorLoadingException("Tidak ada pemutar di halaman $name ini.")
        }
        var found = false
        val counting: (ExtractorLink) -> Unit = { link ->
            found = true
            callback(link)
        }
        for (embedUrl in unique) {
            runCatching {
                if (embedUrl.contains("dramavideo.", true)) {
                    extractDramaVideo(embedUrl, data, subtitleCallback, counting)
                } else {
                    loadExtractor(embedUrl, data, subtitleCallback, counting)
                }
            }
        }
        if (!found) {
            throw ErrorLoadingException("Tautan putar $name gagal diambil dari pemutar.")
        }
        return true
    }

    private suspend fun extractDramaVideo(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(embedUrl, headers = headers + ("Referer" to refererUrl), timeout = 20L).text
        val servers = Regex(
            """class="linkserver"[^>]*data-provider="([^"]+)"[^>]*data-video="([^"]+)"|data-video="([^"]+)"[^>]*data-provider="([^"]+)"""",
            RegexOption.IGNORE_CASE
        ).findAll(html).map { m ->
            val sv = m.groupValues[1].ifBlank { m.groupValues[4] }
            val vid = m.groupValues[2].ifBlank { m.groupValues[3] }
            sv to vid
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() }.distinct().toList()

        val uri = URI(embedUrl)
        val playerBase = "https://player.${uri.host.removePrefix("player.")}"
        var any = false
        for ((sv, vid) in servers) {
            runCatching {
                val pUrl = "$playerBase/?id=${URLEncoder.encode(vid, "UTF-8")}&sv=${URLEncoder.encode(sv, "UTF-8")}&pre=1"
                val pHtml = app.get(pUrl, headers = headers + ("Referer" to embedUrl), timeout = 20L).text
                val decoded = decryptDramaVideo(pHtml) ?: pHtml
                val clean = decoded.replace("\\/", "/")
                val reqHeaders = mapOf(
                    "Referer" to "$playerBase/",
                    "Origin" to playerBase,
                    "User-Agent" to userAgent,
                    "Accept" to "*/*"
                )
                Regex("""https?://[^"'\\\s<>]+?\.(?:m3u8|mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
                    .findAll(clean).map { it.value }.distinct().take(4).forEach { mediaUrl ->
                        if (mediaUrl.contains(".m3u8", true)) {
                            emitM3u8Safely("$name $sv", mediaUrl, "$playerBase/", reqHeaders, callback)
                            any = true
                        } else {
                            callback(
                                newExtractorLink("$name $sv", "$name $sv", mediaUrl, type = ExtractorLinkType.VIDEO) {
                                    this.quality = Qualities.Unknown.value
                                    this.referer = "$playerBase/"
                                    this.headers = reqHeaders
                                }
                            )
                            any = true
                        }
                    }
                Regex("""https?://[^"'\\\s<>]+?\.(?:vtt|srt)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
                    .findAll(clean).map { it.value }.distinct().take(4).forEach { subUrl ->
                        subtitleCallback(newSubtitleFile("English", subUrl))
                    }
                if (!any) {
                    Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                        .findAll(clean).forEach { mr ->
                            val subEmbed = fixUrlNull(mr.groupValues[1]) ?: return@forEach
                            loadExtractor(subEmbed, pUrl, subtitleCallback) { l ->
                                any = true
                                callback(l)
                            }
                        }
                }
            }
        }
        return any
    }

    private fun decryptDramaVideo(html: String): String? {
        return try {
            val encData = Regex("""encData\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
                ?: Regex("""const\s+\w+\s*=\s*["']([A-Za-z0-9+/=]{64,})["']""").find(html)?.groupValues?.getOrNull(1)
                ?: return null
            val keyHex = Regex("""keyHex\s*=\s*["']([0-9a-fA-F]{32,64})["']""").find(html)?.groupValues?.getOrNull(1)
                ?: return null
            val ivHex = Regex("""ivHex\s*=\s*["']([0-9a-fA-F]{32})["']""").find(html)?.groupValues?.getOrNull(1)
                ?: return null
            val key = ByteArray(keyHex.length / 2) { i -> keyHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            val iv = ByteArray(ivHex.length / 2) { i -> ivHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            val ct = Base64.decode(encData, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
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
}
