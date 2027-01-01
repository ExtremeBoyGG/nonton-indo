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

// AsianCTV (asianctv.in, WordPress alidramacool).
// Player: iframe catalog.dramavibe.cfd/player_embed.php?episode=<id>
//   -> GET /player_source.php?episode=<id> -> JSON { ok, src, list[] } (video.m3u8 di 2 CDN)
//   -> GET storage.dramavibe.cfd/api/public/video/<uuid>/subtitles?client=cdn2 -> SRT/VTT JSON
class AsianCTV : MainAPI() {
    override var mainUrl = "https://asianctv.in"
    override var name = "AsianCTV"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,id;q=0.8",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "" to "Latest Updates",
        "most-popular-drama/" to "Popular Drama",
        "country/south-korea/" to "Korean Drama",
        "country/china/" to "Chinese Drama",
        "country/japan/" to "Japanese Drama",
        "country/thailand/" to "Thai Drama",
        "country/taiwan/" to "Taiwanese Drama",
        "country/hong-kong/" to "Hong Kong Drama",
        "country/philippines/" to "Philippine Drama"
    )

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""\s+(?:Episode|Ep)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .trim()

    private fun extractYear(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun Element.posterUrl(): String? {
        val src = attr("data-original").ifBlank { null }
            ?: attr("data-src").ifBlank { null }
            ?: attr("data-lazy-src").ifBlank { null }
            ?: attr("src").ifBlank { null }
            ?: return null
        if (src.startsWith("data:")) return null
        return fixUrlNull(src)
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = el.selectFirst("img")
        val rawTitle = el.selectFirst("h2.title, h3.title, .title")?.text()?.trim().orEmpty()
            .ifBlank { img?.attr("alt")?.trim().orEmpty() }
            .ifBlank { a.attr("title").trim() }
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val year = extractYear(rawTitle)
        val epText = el.selectFirst(".ep")?.text()?.trim().orEmpty()
        val epNum = Regex("""(\d+)""").find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return newAnimeSearchResponse(title, href, TvType.AsianDrama) {
            this.posterUrl = img?.posterUrl()
            this.year = year
            if (epNum != null) addSub(epNum)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        val url = when {
            page <= 1 -> "$mainUrl/$path"
            path.isBlank() -> "$mainUrl/page/$page/"
            else -> "$mainUrl/${path.trimEnd('/')}/page/$page/"
        }
        val res = app.get(url, headers = headers, timeout = 20L)
        if (res.code == 404) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val doc = res.document
        val items = doc.select("ul.list-episode-item li, ul.switch-block li")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.size >= 12)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select("ul.list-episode-item li, ul.switch-block li")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var targetUrl = fixUrl(url)
        var doc = app.get(targetUrl, headers = headers, timeout = 20L).document

        // Jika pengguna membuka tautan episode dari Beranda, pindah ke halaman /series/<slug>/
        if (!targetUrl.contains("/series/")) {
            val seriesLink = doc.selectFirst("a[href*=/series/]")?.attr("href")?.let { fixUrlNull(it) }
            if (seriesLink != null) {
                targetUrl = seriesLink
                doc = app.get(targetUrl, headers = headers, timeout = 20L).document
            }
        }

        val rawTitle = doc.selectFirst(".details .info h1, h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val poster = doc.selectFirst(".details .img img, meta[property=og:image]")?.let { el ->
            if (el.tagName() == "meta") el.attr("content") else el.posterUrl()
        }?.let { fixUrlNull(it) }
        val year = extractYear(rawTitle)

        var plot: String? = null
        var country: String? = null
        var season = 1
        doc.select(".details .info p").forEach { p ->
            val label = p.selectFirst("span")?.text()?.trim()?.lowercase().orEmpty()
            val fullText = p.text().trim()
            when {
                label.contains("country") -> country = p.selectFirst("a")?.text()?.trim()
                    ?: fullText.substringAfter(":").trim()
                label.contains("released") -> {
                    Regex("""Season\s*(\d{1,2})""", RegexOption.IGNORE_CASE).find(fullText)
                        ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { season = it }
                }
                label.isBlank() && fullText.length > 25 && plot == null -> plot = fullText
            }
        }
        Regex("""Season\s*(\d{1,2})""", RegexOption.IGNORE_CASE).find(rawTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { season = it }

        val epElements = doc.select("ul.all-episode li a[href], .tab-content ul li a[href]")
        val episodes = epElements.mapNotNull { a ->
            val epHref = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            if (!epHref.contains("episode", ignoreCase = true) && epHref == targetUrl) return@mapNotNull null
            val epTitle = a.selectFirst("h3.title, .title")?.text()?.trim().orEmpty()
                .ifBlank { a.text().trim() }
            val epNum = Regex("""(?i)(?:episode|ep)[\s\-]*(\d+)""").find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""-episode-(\d+)""").find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
            newEpisode(epHref) {
                this.name = epNum?.let { "Episode $it" } ?: epTitle.ifBlank { "Episode" }
                this.season = season
                this.episode = epNum
            }
        }.distinctBy { it.data }.toMutableList()

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode(fixUrl(url)) {
                    this.name = "Episode 1"
                    this.season = season
                    this.episode = 1
                }
            )
        }
        episodes.sortBy { it.episode ?: Int.MAX_VALUE }

        val response = newTvSeriesLoadResponse(title, targetUrl, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
        val hints = listOfNotNull(country?.takeIf { it.isNotBlank() })
        TmdbHelper.enrich(response, isMovie = false, hints = hints)
        return response
    }

    private fun originOf(url: String): String = try {
        val u = URI(url)
        "${u.scheme}://${u.authority}"
    } catch (_: Exception) {
        mainUrl
    }

    private fun normalizeSubLang(code: String): String = when (code.lowercase().trim()) {
        "id", "ind", "in", "indonesia", "indonesian" -> "Indonesian"
        "en", "eng", "english" -> "English"
        "ms", "may", "malay", "melayu" -> "Malay"
        "th", "thai" -> "Thai"
        "vi", "vie", "vietnamese" -> "Vietnamese"
        "zh", "cn", "chi", "chinese" -> "Chinese"
        "ko", "kor", "korean" -> "Korean"
        "ja", "jpn", "japanese" -> "Japanese"
        "es", "spa", "spanish" -> "Spanish"
        "ar", "ara", "arabic" -> "Arabic"
        "fr", "fra", "french" -> "French"
        "de", "deu", "german" -> "German"
        "pt", "por", "portuguese" -> "Portuguese"
        else -> code.uppercase()
    }

    private suspend fun extractDramavibe(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedOrigin = originOf(embedUrl)
        val epId = Regex("""[?&]episode=(\d+)""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: return false

        // Ambil halaman embed untuk mencari endpoint subtitle JSON
        try {
            val embedHtml = app.get(
                embedUrl,
                headers = mapOf("User-Agent" to userAgent, "Referer" to refererUrl),
                timeout = 20L
            ).text
            val subApi = Regex("""https?://[^\s"'<>]+/api/public/video/[^\s"'<>]*subtitles[^\s"'<>]*""")
                .find(embedHtml)?.value
            if (subApi != null) {
                val subRes = app.get(
                    subApi,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to "$embedOrigin/"),
                    timeout = 15L
                ).text
                val arr = JSONArray(subRes)
                val seenSubs = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rawUrl = obj.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
                    if (!seenSubs.add(rawUrl)) continue
                    val rawLang = obj.optString("lang", obj.optString("label", "en"))
                    subtitleCallback(newSubtitleFile(normalizeSubLang(rawLang), rawUrl))
                }
            }
        } catch (_: Exception) {
        }

        val srcRes = app.get(
            "$embedOrigin/player_source.php?episode=$epId",
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to embedUrl,
                "Accept" to "application/json, */*"
            ),
            timeout = 20L
        )
        if (srcRes.code != 200) return false
        val json = JSONObject(srcRes.text)
        if (!json.optBoolean("ok", true)) return false

        val m3u8Urls = mutableListOf<String>()
        json.optString("src").trim().takeIf { it.startsWith("http") }?.let { m3u8Urls.add(it) }
        json.optJSONArray("list")?.let { listArr ->
            for (i in 0 until listArr.length()) {
                listArr.optString(i).trim().takeIf { it.startsWith("http") }?.let { m3u8Urls.add(it) }
            }
        }

        val unique = m3u8Urls.distinct()
        if (unique.isEmpty()) return false

        val linkHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$embedOrigin/",
            "Origin" to embedOrigin,
            "Accept" to "*/*"
        )
        var emitted = false
        unique.forEachIndexed { idx, streamUrl ->
            val label = if (idx == 0) "$name CDN1" else "$name CDN${idx + 1}"
            val hasSplitAudio = runCatching {
                app.get(streamUrl, headers = linkHeaders, timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val parsed = if (hasSplitAudio) emptyList() else try {
                M3u8Helper.generateM3u8(label, streamUrl, "$embedOrigin/", headers = linkHeaders)
            } catch (_: Exception) {
                emptyList()
            }
            if (parsed.isNotEmpty()) {
                parsed.forEach { callback(it) }
                emitted = true
            } else {
                callback(
                    newExtractorLink(label, label, streamUrl, type = ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                        this.referer = "$embedOrigin/"
                        this.headers = linkHeaders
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
        val candidates = linkedSetOf<String>()
        doc.select("[data-video]").forEach { el ->
            el.attr("data-video").trim().takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }?.let { candidates.add(it) }
        }
        doc.select("iframe[src], iframe[data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.isNotBlank()) fixUrlNull(src)?.let { candidates.add(it) }
        }

        var found = false
        for (embedUrl in candidates) {
            if (embedUrl.contains("player_embed.php") || embedUrl.contains("dramavibe")) {
                if (extractDramavibe(embedUrl, data, subtitleCallback, callback)) {
                    found = true
                }
            } else {
                try {
                    if (loadExtractor(embedUrl, data, subtitleCallback, callback)) found = true
                } catch (_: Exception) {
                }
            }
        }
        if (!found) throw ErrorLoadingException("Tautan video $name tidak ditemukan.")
        return true
    }
}
