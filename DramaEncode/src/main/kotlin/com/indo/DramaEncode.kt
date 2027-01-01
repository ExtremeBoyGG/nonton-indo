package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

// DramaEncode (dramaencode.autos, WordPress GeneratePress).
// Episode menyediakan tautan streaming Lulustream (lplaygo.com -> luplaylu.com/e/<id>)
// dalam 360p / 540p / 720p (hardsub Indonesia).
class DramaEncode : MainAPI() {
    override var mainUrl = "https://dramaencode.autos"
    override var name = "DramaEncode"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama, TvType.TvSeries, TvType.Movie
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
        "" to "Terbaru",
        "category/drama-korea/" to "Drama Korea",
        "category/drama-china/" to "Drama China",
        "category/drama-jepang/" to "Drama Jepang",
        "category/variety-show/" to "Variety Show",
        "category/ongoing/" to "Ongoing",
        "category/completed/" to "Completed",
        "category/film-korea/" to "Film Korea"
    )

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""\s+Subtitle\s+Indonesia.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Sub\s+Indo.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .trim()

    private fun extractYear(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun Element.posterUrl(): String? {
        val src = attr("data-src").ifBlank { null }
            ?: attr("data-lazy-src").ifBlank { null }
            ?: attr("src").ifBlank { null }
            ?: return null
        if (src.startsWith("data:")) return null
        return fixUrlNull(src)
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst("h2.entry-title a[href], .entry-title a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val rawTitle = a.text().trim()
        if (rawTitle.isBlank()) return null
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val year = extractYear(rawTitle)
        val poster = el.selectFirst(".post-image img, img")?.posterUrl()
        val catText = el.select(".gp-custom-category-section a").text().lowercase()
        val isMovie = catText.contains("film") || catText.contains("movie")
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trimEnd('/')
        val url = when {
            page <= 1 && path.isBlank() -> "$mainUrl/"
            page <= 1 -> "$mainUrl/$path/"
            path.isBlank() -> "$mainUrl/page/$page/"
            else -> "$mainUrl/$path/page/$page/"
        }
        val res = app.get(url, headers = headers, timeout = 20L)
        if (res.code == 404) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val items = res.document.select("article.post")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.size >= 6)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select("article.post")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(fixUrl(url), headers = headers, timeout = 20L).document
        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val year = extractYear(rawTitle)
        val poster = doc.selectFirst(".post-image img, meta[property=og:image]")?.let { el ->
            if (el.tagName() == "meta") el.attr("content") else el.posterUrl()
        }?.let { fixUrlNull(it) }
        val cats = doc.select("a[rel=\"category tag\"], .cat-links a").map { it.text().trim() }.filter { it.isNotBlank() }
        val isMovie = cats.any { it.contains("film", true) || it.contains("movie", true) }
        val season = Regex("""(?i)\bseason\s*(\d{1,2})\b""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val countryHint = when {
            cats.any { it.contains("korea", true) } -> "South Korea"
            cats.any { it.contains("china", true) } -> "China"
            cats.any { it.contains("jepang", true) || it.contains("japan", true) } -> "Japan"
            cats.any { it.contains("thailand", true) } -> "Thailand"
            else -> null
        }

        val content = doc.selectFirst(".entry-content")
        val plot = content?.select("p")?.map { it.text().trim() }
            ?.firstOrNull { it.length > 60 && !it.contains("360p") && !it.contains("Download") && !it.contains("Upfiles") }

        // Kumpulkan semua tautan stream (lplaygo / luplaylu / krakenfiles) per episode
        val epMap = linkedMapOf<Int, MutableList<JSONObject>>()
        var currentEp = 1
        val contentHtml = content?.html().orEmpty()
        val tokens = contentHtml.split(Regex("""(?i)(?=<strong>\s*Episode\s*\d+|<b>\s*Episode\s*\d+)"""))
        for (chunk in tokens) {
            val epHeader = Regex("""(?i)<(?:strong|b)>\s*Episode\s*(\d+)""").find(chunk)
            if (epHeader != null) {
                currentEp = epHeader.groupValues[1].toIntOrNull() ?: currentEp
            }
            val lines = chunk.split(Regex("""<br\s*/?>|</p>"""))
            for (line in lines) {
                val resMatch = Regex("""\b(360p|480p|540p|720p|1080p)\b""", RegexOption.IGNORE_CASE).find(line)
                val resLabel = resMatch?.groupValues?.getOrNull(1)?.lowercase() ?: "auto"
                val links = Regex("""href=["'](https?://(?:lplaygo\.com|luplaylu\.com|lulustream\.com|luluvdo\.com|krakenfiles\.com)/[^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(line)
                    .map { it.groupValues[1] }
                    .toList()
                if (links.isNotEmpty()) {
                    val bucket = epMap.getOrPut(currentEp) { mutableListOf() }
                    links.forEach { link ->
                        bucket.add(JSONObject().put("url", link).put("res", resLabel))
                    }
                }
            }
        }

        val episodes = epMap.entries.sortedBy { it.key }.map { (epNum, list) ->
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            newEpisode(arr.toString()) {
                this.name = "Episode $epNum"
                this.season = season
                this.episode = epNum
            }
        }

        val response = if (isMovie && episodes.size <= 1) {
            val data = episodes.firstOrNull()?.data ?: url
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = cats
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = cats
            }
        }
        val hints = listOfNotNull(countryHint)
        TmdbHelper.enrich(response, isMovie = isMovie && episodes.size <= 1, hints = hints)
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

    private fun originOf(url: String): String = try {
        val u = URI(url)
        "${u.scheme}://${u.authority}"
    } catch (_: Exception) {
        mainUrl
    }

    private fun qualityOf(label: String): Int = when {
        label.contains("1080") -> Qualities.P1080.value
        label.contains("720") -> Qualities.P720.value
        label.contains("540") -> Qualities.P480.value
        label.contains("480") -> Qualities.P480.value
        label.contains("360") -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private suspend fun extractLulustream(
        url: String,
        resLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = app.get(
            url,
            headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/"),
            allowRedirects = true,
            timeout = 20L
        )
        val finalUrl = res.url
        val embedOrigin = originOf(finalUrl)
        val fileCode = finalUrl.substringBefore("?").substringAfterLast("/").takeIf { it.isNotBlank() }

        val candidates = mutableListOf(res.text)
        if (fileCode != null && !finalUrl.contains("/e/")) {
            try {
                val eRes = app.get(
                    "$embedOrigin/e/$fileCode",
                    headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/"),
                    timeout = 20L
                )
                if (eRes.code == 200) candidates.add(0, eRes.text)
            } catch (_: Exception) {
            }
        }

        for (html in candidates) {
            val unpacked = unpackDeanEdwards(html) ?: html
            val stream = Regex("""file\s*:\s*["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']""")
                .find(unpacked)?.groupValues?.getOrNull(1)
                ?: continue
            val isHls = stream.contains(".m3u8", ignoreCase = true)
            val linkHeaders = mapOf(
                "User-Agent" to userAgent,
                "Referer" to "$embedOrigin/",
                "Origin" to embedOrigin,
                "Accept" to "*/*"
            )
            if (isHls) {
                val hasSplitAudio = runCatching {
                    app.get(stream, headers = linkHeaders, timeout = 6L).text
                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                }.getOrDefault(false)
                val parsed = if (hasSplitAudio) emptyList() else try {
                    M3u8Helper.generateM3u8("$name $resLabel", stream, "$embedOrigin/", headers = linkHeaders)
                } catch (_: Exception) {
                    emptyList()
                }
                if (parsed.isNotEmpty()) {
                    parsed.forEach { link ->
                        callback(
                            newExtractorLink(
                                name,
                                "$name $resLabel",
                                link.url,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.quality = if (link.quality > 0) link.quality else qualityOf(resLabel)
                                this.referer = "$embedOrigin/"
                                this.headers = linkHeaders
                            }
                        )
                    }
                    return true
                }
            }
            callback(
                newExtractorLink(
                    name,
                    "$name $resLabel",
                    stream,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = qualityOf(resLabel)
                    this.referer = "$embedOrigin/"
                    this.headers = linkHeaders
                }
            )
            return true
        }
        return false
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!data.trim().startsWith("[")) {
            throw ErrorLoadingException("Tautan streaming belum tersedia untuk judul ini (hanya download).")
        }
        val arr = JSONArray(data)
        var found = false
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val link = obj.optString("url").trim()
            val resLabel = obj.optString("res", "auto")
            if (!link.startsWith("http")) continue
            if (link.contains("lplaygo") || link.contains("luplaylu") || link.contains("lulu")) {
                if (extractLulustream(link, resLabel, callback)) found = true
            } else {
                try {
                    if (loadExtractor(link, "$mainUrl/", subtitleCallback, callback)) found = true
                } catch (_: Exception) {
                }
            }
        }
        if (!found) throw ErrorLoadingException("Tautan video $name tidak ditemukan.")
        return true
    }
}
