package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

// AdikFilm (tv3.adikfilm.bond) — tema Muvipro dengan link download/stream terenkode go.adikfilm.link
// (Base64 -> kurangi (index % 5) -> reverse). Mendukung Pixeldrain direct MKV (480p–1080p/x265),
// Gofile/Acefile/TBox (via loadExtractor), serta subtitle langsung bila tersedia.
class AdikFilm : MainAPI() {
    override var mainUrl = "https://tv3.adikfilm.bond"
    override var name = "AdikFilm"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "best-rating/" to "Rating Tertinggi",
        "tv/" to "Serial TV",
        "category/action/" to "Action",
        "category/adventure/" to "Adventure",
        "category/animation/" to "Animation",
        "category/comedy/" to "Comedy",
        "category/crime/" to "Crime",
        "category/drama/" to "Drama",
        "category/fantasy/" to "Fantasy",
        "category/horror/" to "Horror",
        "category/mystery/" to "Mystery",
        "category/romance/" to "Romance",
        "category/science-fiction/" to "Sci-Fi",
        "category/thriller/" to "Thriller"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trimStart('/')
        val url = when {
            page <= 1 -> "$mainUrl/$path"
            path.isEmpty() -> "$mainUrl/page/$page/"
            else -> "$mainUrl/${path.trimEnd('/')}/page/$page/"
        }
        val doc = app.get(url, headers = headers, timeout = 20L).document
        val items = parseCards(doc)
        val hasNext = doc.selectFirst("a.next.page-numbers, a[rel='next'], .pagination a.next") != null
        return newHomePageResponse(request.name, items, hasNext = hasNext && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()
        val doc = app.get("$mainUrl/?s=$q&post_type[]=post&post_type[]=tv", headers = headers, timeout = 20L).document
        return parseCards(doc)
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        return doc.select("article.item-infinite, div.gmr-item-modulepost")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val link = el.selectFirst("h2.entry-title a[href], .content-thumbnail a[href]") ?: return null
        val href = fixUrlNull(link.attr("href")) ?: return null
        if (href.contains("/category/") || href.contains("/quality/") || href.contains("/director/")) return null
        val rawTitle = el.selectFirst("h2.entry-title a")?.text()?.trim()?.ifBlank { null }
            ?: link.attr("title").removePrefix("Permalink ke:").trim().ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val title = rawTitle.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim().ifBlank { rawTitle }
        val img = el.selectFirst("img")
        val poster = bestPoster(img)
        val rating = el.selectFirst(".gmr-rating-item")?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull() }
        val qualityText = el.selectFirst(".gmr-quality-item")?.text()?.trim().orEmpty()
        val isTv = href.contains("/tv/") || href.contains("/series/") ||
            qualityText.contains("EPS", ignoreCase = true) || el.selectFirst(".gmr-numbeps") != null

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                rating?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
                if (qualityText.isNotBlank()) this.quality = getQualityFromString(qualityText)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                rating?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
                if (qualityText.isNotBlank()) this.quality = getQualityFromString(qualityText)
            }
        }
    }

    private fun bestPoster(img: Element?): String? {
        if (img == null) return null
        val srcset = img.attr("srcset")
        if (srcset.isNotBlank()) {
            val best = srcset.split(",")
                .mapNotNull { part ->
                    val seg = part.trim().split(Regex("""\s+"""))
                    val u = seg.firstOrNull()?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                    val w = seg.getOrNull(1)?.filter { it.isDigit() }?.toIntOrNull() ?: 0
                    w to u
                }
                .maxByOrNull { it.first }
                ?.second
            if (!best.isNullOrBlank()) return best
        }
        val raw = img.attr("data-src").ifBlank { img.attr("src") }.trim()
        return raw.takeIf { it.startsWith("http") }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers, timeout = 20L).document
        val rawTitle = doc.selectFirst("h1.entry-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")
                ?.substringBefore(" - Adikfilm")?.trim()
            ?: name
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val title = rawTitle.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim().ifBlank { rawTitle }
        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: bestPoster(doc.selectFirst(".gmr-movie-data img, .content-thumbnail img"))
        val plot = doc.selectFirst(".entry-content p, meta[name='description']")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.trim()?.ifBlank { null }
        val tags = doc.select(".gmr-movie-data a[href*='/category/'], .gmr-movie-on a[href*='/category/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val rating = doc.selectFirst(".gmr-meta-rating [itemprop='ratingValue'], .gmr-rating-item")?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull() }
        val duration = doc.selectFirst("[property='duration'], .gmr-duration-item")?.text()
            ?.let { Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }

        val epLinks = doc.select(".gmr-listseries a.button[href]")
            .filter { !it.text().contains("Pilih Episode", ignoreCase = true) }
            .mapNotNull { a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                if (epUrl == url) return@mapNotNull null
                val epText = a.text().trim()
                val epNum = Regex("""(\d+)""").find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                newEpisode(epUrl) {
                    this.name = epText.ifBlank { epNum?.let { "Episode $it" } ?: "Episode" }
                    this.episode = epNum
                }
            }
            .distinctBy { it.data }

        val response = if (epLinks.isNotEmpty() || url.contains("/tv/") || url.contains("/series/")) {
            val eps = epLinks.ifEmpty {
                listOf(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 })
            }.sortedBy { it.episode ?: Int.MAX_VALUE }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                rating?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                rating?.takeIf { it > 0.0 }?.let { this.score = Score.from10(it) }
            }
        }
        TmdbHelper.enrich(response, isMovie = response !is TvSeriesLoadResponse)
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 20L).document
        var foundAny = false
        val seenUrls = mutableSetOf<String>()
        val seenSubs = mutableSetOf<String>()
        val subLock = Any()

        val counting: (ExtractorLink) -> Unit = { link ->
            val added = synchronized(seenUrls) { seenUrls.add(link.url) }
            if (added) {
                foundAny = true
                callback(link)
            }
        }
        val safeSub: (SubtitleFile) -> Unit = { sub ->
            synchronized(subLock) {
                if (seenSubs.add(sub.url)) subtitleCallback(sub)
            }
        }

        // 1) Kumpulkan link terenkode dari kotak download (.adikdown li) + iframe player
        data class Candidate(val label: String, val qualityLabel: String, val targetUrl: String)
        val candidates = mutableListOf<Candidate>()

        for (li in doc.select(".adikdown li, .gmr-download-list li")) {
            val qLabel = li.selectFirst("strong, b")?.text()?.trim().orEmpty()
            for (a in li.select("a[href]")) {
                val rawHref = a.attr("href").trim()
                val decoded = decodeGoLink(rawHref) ?: rawHref.takeIf { it.startsWith("http") && !it.contains("go.adikfilm.link") }
                    ?: continue
                val lbl = a.text().trim()
                if (lbl.equals("disini", ignoreCase = true) || decoded.contains("dropbox.com")) {
                    if (decoded.endsWith(".srt", true) || decoded.endsWith(".vtt", true)) {
                        safeSub(newSubtitleFile("Indonesian", decoded))
                    }
                    continue
                }
                candidates.add(Candidate(lbl, qLabel, decoded))
            }
        }

        // Juga periksa link go.adikfilm.link di luar <li> (mis. tombol subtitle / mirror tambahan)
        for (a in doc.select("a[href*='go.adikfilm.link']")) {
            val decoded = decodeGoLink(a.attr("href").trim()) ?: continue
            val lbl = a.text().trim()
            if (lbl.equals("disini", ignoreCase = true) || decoded.contains("dropbox.com")) continue
            if (candidates.none { it.targetUrl == decoded }) {
                candidates.add(Candidate(lbl, "", decoded))
            }
        }

        val iframes = doc.select(".gmr-embed-responsive iframe[src], iframe[src]")
            .mapNotNull { it.attr("src").trim().takeIf { u -> u.startsWith("http") && !u.contains("youtube.com/embed") } }
            .distinct()

        // 2) Ekstrak secara paralel: Pixeldrain direct MKV + host lain via loadExtractor
        coroutineScope {
            val candJobs = candidates.distinctBy { it.targetUrl }.map { cand ->
                async {
                    when {
                        cand.targetUrl.contains("pixeldrain.com/u/") || cand.targetUrl.contains("pixeldrain.com/api/file/") -> {
                            extractPixeldrain(cand.targetUrl, cand.qualityLabel, counting)
                        }
                        else -> {
                            runCatching { loadExtractor(cand.targetUrl, "$mainUrl/", safeSub, counting) }
                        }
                    }
                }
            }
            val iframeJobs = iframes.map { src ->
                async {
                    runCatching { loadExtractor(src, data, safeSub, counting) }
                }
            }
            (candJobs + iframeJobs).awaitAll()
        }

        if (!foundAny) {
            throw ErrorLoadingException("Tautan putar $name tidak ditemukan untuk judul ini.")
        }
        return true
    }

    private suspend fun extractPixeldrain(
        url: String,
        qualityLabel: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = Regex("""pixeldrain\.com/(?:u|api/file)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.getOrNull(1)
            ?: return
        val infoRaw = runCatching {
            app.get("https://pixeldrain.com/api/file/$id/info", headers = mapOf("User-Agent" to userAgent), timeout = 10L).text
        }.getOrNull()
        val fileName = runCatching { infoRaw?.let { JSONObject(it) } }
            .getOrNull()
            ?.takeIf { it.optBoolean("success", false) }
            ?.optString("name")
            .orEmpty()
        if (infoRaw != null && fileName.isBlank() && infoRaw.contains("\"success\":false")) return

        val qStr = qualityLabel.ifBlank { fileName }
        val qVal = when {
            qStr.contains("2160") || qStr.contains("4K", ignoreCase = true) -> Qualities.P2160.value
            qStr.contains("1080") || qStr.contains(".108.") -> Qualities.P1080.value
            qStr.contains("720") || qStr.contains(".72.") -> Qualities.P720.value
            qStr.contains("480") || qStr.contains(".48.") -> Qualities.P480.value
            qStr.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
        val tag = buildString {
            append("$name Pixeldrain")
            if (qualityLabel.isNotBlank()) append(" $qualityLabel")
            else if (fileName.contains("x265", ignoreCase = true)) append(" x265")
        }
        callback(
            newExtractorLink(name, tag, "https://pixeldrain.com/api/file/$id", type = ExtractorLinkType.VIDEO) {
                this.referer = "https://pixeldrain.com/"
                this.headers = mapOf("User-Agent" to userAgent)
                this.quality = qVal
            }
        )
    }

    // Dekoder go.adikfilm.link/?url=<base64>&origin=adikfilm:
    // Base64 decode -> tiap karakter dikurangi (index % 5) -> balik urutan string.
    private fun decodeGoLink(href: String): String? {
        if (!href.contains("go.adikfilm.link")) return null
        val encoded = Regex("""[?&]url=([^&]+)""").find(href)?.groupValues?.getOrNull(1) ?: return null
        return runCatching {
            val b64 = URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8")
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val decoded = String(bytes, Charsets.ISO_8859_1)
            val shifted = CharArray(decoded.length) { i ->
                (decoded[i].code - (i % 5)).toChar()
            }
            String(shifted.reversedArray()).takeIf { it.startsWith("http") }
        }.getOrNull()
    }
}
