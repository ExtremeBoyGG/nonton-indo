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
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// BioskopKeren (bioskopkeren.top, tema WordPress kebioskop).
// Pemutar memakai puterin.biz / putarin.biz / putarin.xyz yang mengenkripsi config
// JSON (window.__PX) dengan AES-256-GCM; kunci sekali-pakai diambil
// dari /api/pk?n=<nonce>. URL "file" bisa relatif (/api/hls?t=...).
class BioskopKeren : MainAPI() {
    override var mainUrl = "https://bioskopkeren.top"
    override var name = "BioskopKeren"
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
        "" to "Beranda",
        "film-terbaru/" to "Film Terbaru",
        "series/" to "Serial & Drama",
        "rating-tertinggi/" to "Rating Tertinggi",
        "genre/aksi/" to "Aksi",
        "genre/drama/" to "Drama",
        "genre/komedi/" to "Komedi",
        "genre/kengerian/" to "Horor",
        "genre/cerita-seru/" to "Thriller",
        "genre/cerita-fiksi/" to "Sci-Fi",
        "genre/fantasi/" to "Fantasi",
        "genre/animasi/" to "Animasi",
        "genre/kejahatan/" to "Kejahatan",
        "genre/keluarga/" to "Keluarga",
        "genre/petualangan/" to "Petualangan",
        "genre/dokumenter/" to "Dokumenter"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}page/$page/"
        val doc = fetchDoc(url)
        val items = doc.select("article.bk-kartu").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return doc.select("article.bk-kartu").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^(?:FILM|NONTON(?:\s+FILM)?)\s+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*SUB(?:TITLE)?\s*INDO(?:NESIA)?.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun toSearchResponse(el: org.jsoup.nodes.Element): SearchResponse? {
        val a = el.selectFirst("a.bk-kartu-tautan, a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        if (!href.contains("bioskopkeren", ignoreCase = true)) return null
        val rawTitle = a.attr("title").trim().ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: el.text().trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val img = el.selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
            ?.takeIf { !it.contains("kosong.png") && !it.startsWith("data:") }
            ?.let { fixUrlNull(it) }
        val year = yearOf(rawTitle)
        val badge = el.selectFirst(".bk-lencana")?.text()?.trim().orEmpty()
        val isSeries = badge.contains("EP", true) ||
            Regex("""\bS\d+\b""", RegexOption.IGNORE_CASE).containsMatchIn(badge)
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                if (badge.isNotBlank()) addQuality(badge)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst("h1.bk-judul-bar-teks, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = fixUrlNull(doc.selectFirst("meta[property='og:image']")?.attr("content"))
            ?: fixUrlNull(doc.selectFirst(".bk-poster img")?.attr("src"))
        val plot = doc.select(".bk-blok p")
            .map { it.text().trim() }
            .firstOrNull { it.length >= 40 && !it.lowercase().contains("bioskopkeren") }
        val year = doc.selectFirst("a[href*='/tahun/']")?.text()?.trim()?.toIntOrNull()
            ?: yearOf(rawTitle)
        val score = doc.selectFirst(".bk-nilai-baris span:last-child")?.text()?.trim()?.toDoubleOrNull()
        val tags = doc.select("a[href*='/genre/']").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val recs = doc.select("article.bk-kartu").mapNotNull { toSearchResponse(it) }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            .take(12)

        val epLinks = doc.select(".bk-eps-baris a.bk-eps-btn")
            .mapNotNull { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                val seasonEp = Regex("""s(\d+)e(\d+)""", RegexOption.IGNORE_CASE).find(href)
                val seasonNum = seasonEp?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val epNum = seasonEp?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: Regex("""(\d+)""").find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""ep(?:isode)?[-/]?(\d+)""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                Triple(href, seasonNum, epNum)
            }
            .distinctBy { it.first }
        val isSeries = epLinks.isNotEmpty()

        val response = if (isSeries) {
            val episodes = epLinks.mapIndexed { idx, (href, seasonNum, epNum) ->
                newEpisode(href) {
                    this.name = "Episode ${epNum ?: (idx + 1)}"
                    this.season = seasonNum
                    this.episode = epNum ?: (idx + 1)
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recs
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recs
                score?.let { this.score = Score.from10(it) }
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
        doc.select("[data-embed]").forEach { el ->
            fixUrlNull(el.attr("data-embed").trim())?.let { embeds.add(it) }
        }
        doc.select("iframe[src], iframe[data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.isNotBlank() && !src.contains("youtube.com") && !src.contains("youtu.be")) {
                fixUrlNull(src)?.let { embeds.add(it) }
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
        val errors = mutableListOf<String>()
        for (embedUrl in unique) {
            val res = runCatching {
                if (embedUrl.contains("puterin.", true) || embedUrl.contains("putarin.", true)) {
                    val ok = extractPutarin(embedUrl, data, subtitleCallback, counting)
                    if (!ok) errors.add("${runCatching { URI(embedUrl).host }.getOrNull() ?: embedUrl}: gagal dekripsi")
                } else {
                    loadExtractor(embedUrl, data, subtitleCallback, counting)
                }
            }
            res.exceptionOrNull()?.let { e ->
                val host = runCatching { URI(embedUrl).host }.getOrNull() ?: embedUrl
                errors.add("$host: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        if (!found) {
            val detail = errors.takeIf { it.isNotEmpty() }?.joinToString("; ")
            throw ErrorLoadingException(
                "Tautan putar $name gagal dimuat" + (detail?.let { " ($it)" } ?: ".")
            )
        }
        return true
    }

    private fun resolveAgainst(baseUrl: String, origin: String, raw: String): String {
        val clean = raw.replace("\\/", "/").trim()
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) return clean
        val scheme = runCatching { URI(origin).scheme }.getOrNull() ?: "https"
        if (clean.startsWith("//")) return "$scheme:$clean"
        return runCatching { URI(baseUrl).resolve(clean).toString() }.getOrElse {
            if (clean.startsWith("/")) "$origin$clean" else "$origin/$clean"
        }
    }

    private suspend fun extractPutarin(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val uri = URI(embedUrl)
        val origin = "${uri.scheme}://${uri.host}"
        val html = app.get(embedUrl, headers = headers + ("Referer" to refererUrl), timeout = 20L).text
        val pxJsonStr = Regex("""window\.__PX\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.getOrNull(1) ?: return false
        val px = JSONObject(pxJsonStr)
        val nonce = px.optString("n").ifBlank { return false }
        val encB64 = px.optString("d").replace("\\/", "/").ifBlank { return false }
        val keyHex = app.get(
            "$origin/api/pk?n=${URLEncoder.encode(nonce, "UTF-8")}",
            headers = headers + mapOf("Referer" to embedUrl, "Origin" to origin),
            timeout = 15L
        ).text.trim()
        if (keyHex.length < 64 || keyHex.length % 2 != 0 || !Regex("^[0-9a-fA-F]+$").matches(keyHex)) {
            return false
        }

        val keyBytes = ByteArray(keyHex.length / 2) { i ->
            keyHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        val raw = Base64.decode(encB64, Base64.DEFAULT)
        if (raw.size <= 28) return false
        val iv = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val player = JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
        val rawFile = player.optString("file").ifBlank { return false }
        val fileUrl = resolveAgainst(embedUrl, origin, rawFile)

        player.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val tr = tracks.optJSONObject(i) ?: continue
                val trFile = tr.optString("file").ifBlank { continue }
                val label = tr.optString("label").ifBlank { "Subtitle" }
                subtitleCallback(newSubtitleFile(label, resolveAgainst(embedUrl, origin, trFile)))
            }
        }

        val reqHeaders = mapOf(
            "Referer" to "$origin/",
            "Origin" to origin,
            "User-Agent" to userAgent,
            "Accept" to "*/*"
        )
        return if (
            fileUrl.contains(".m3u8", true) ||
            fileUrl.contains("/api/hls", true) ||
            player.optString("type").equals("hls", true)
        ) {
            emitM3u8Safely(name, fileUrl, "$origin/", reqHeaders, callback)
            true
        } else {
            callback(
                newExtractorLink(name, name, fileUrl, type = ExtractorLinkType.VIDEO) {
                    this.quality = Qualities.Unknown.value
                    this.referer = "$origin/"
                    this.headers = reqHeaders
                }
            )
            true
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
        val isMaster = text.contains("#EXT-X-STREAM-INF", ignoreCase = true)
        val hasSeparateAudio = text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
        if (hasSeparateAudio || (text.contains("#EXTM3U", ignoreCase = true) && !isMaster)) {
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
