package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class AnimeXin : MainAPI() {
    override var mainUrl = "https://animexin.dev"
    override var name = "AnimeXin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Rilisan Terbaru",
        "$mainUrl/anime/?status=ongoing&order=update" to "Ongoing",
        "$mainUrl/anime/?status=completed&order=update" to "Completed",
        "$mainUrl/anime/?order=popular" to "Populer"
    )

    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        if (!base.contains("?")) return "${base.trimEnd('/')}/page/$page/"
        val (path, query) = base.split("?", limit = 2)
        return "${path.trimEnd('/')}/page/$page/?$query"
    }

    private val cardSelector = ".listupd article.bs, article.bs, .listupd .bsx"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers).document
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers).document
        return doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""\s+(?:Episode|Ep)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Indonesia.*Sub.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+English.*Sub.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Sub(?:title)?\s+Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return fixUrlNull(src)?.let { if (it.contains(".wp.com/")) it.substringBefore("?") else it }
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val a = element.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        if (!href.contains("animexin", ignoreCase = true)) return null

        val rawTitle = element.selectFirst(".tt h2, .tt, h2")?.ownText()?.trim()?.ifBlank { null }
            ?: a.attr("title").trim().ifBlank { null }
            ?: element.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.selectFirst("img")?.imageUrl()
        val typeText = element.selectFirst(".typez, .type")?.text()?.trim().orEmpty()
        val tvType = when {
            typeText.contains("movie", ignoreCase = true) -> TvType.AnimeMovie
            typeText.contains("ova", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
        }

        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = poster
        }
    }

    private fun episodeLinks(doc: Document) =
        doc.select(".eplister li a[href], .episodelist li a[href], ul.clstyle li a[href]")

    override suspend fun load(url: String): LoadResponse {
        var doc = app.get(url, headers = headers).document

        if (episodeLinks(doc).isEmpty()) {
            val seriesHref = doc.selectFirst(".nvs.nvsc a[href], #singlepisode .headlist a[href]")
                ?.attr("href")?.let { fixUrlNull(it) }
            if (!seriesHref.isNullOrBlank() && seriesHref.contains("animexin", ignoreCase = true) && seriesHref != url) {
                runCatching { app.get(seriesHref, headers = headers).document }
                    .getOrNull()
                    ?.let { sDoc ->
                        if (episodeLinks(sDoc).isNotEmpty()) {
                            doc = sDoc
                        }
                    }
            }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")
            ?: name
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst(".bigcontent .thumb img, .thumb img")?.imageUrl()
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst(".entry-content[itemprop=description], .synp .entry-content, .entry-content")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
        val info = doc.select(".spe span, .info-content .spe span").map { it.text() }
        val year = info.firstNotNullOfOrNull { Regex("""\b(19\d{2}|20\d{2})\b""").find(it)?.value?.toIntOrNull() }
        val status = info.firstOrNull { it.startsWith("Status", ignoreCase = true) }
        val tags = doc.select(".genxed a, .info-content .genxed a").map { it.text().trim() }.filter { it.isNotBlank() }
        val score = doc.selectFirst(".rating strong, .numscore")?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.value?.toDoubleOrNull() }
        val actors = doc.select(".spe span:contains(Artis) a, .spe span:contains(Cast) a")
            .map { it.text().trim() }.filter { it.isNotBlank() }
        val trailer = doc.selectFirst("a.trailerbutton[href], iframe[src*='youtube.com/embed']")
            ?.let { it.attr("href").ifBlank { it.attr("src") } }
        val recommendations = doc.select(".listupd article.bs").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }.filterNot { it.url.trimEnd('/') == url.trimEnd('/') }

        val epEls = episodeLinks(doc)
        val typeInfo = info.firstOrNull { it.startsWith("Tipe", ignoreCase = true) || it.startsWith("Type", ignoreCase = true) }
        val isMovie = typeInfo?.contains("Movie", ignoreCase = true) == true && epEls.size <= 1

        if (isMovie) {
            val playUrl = epEls.firstOrNull()?.attr("href")?.let { fixUrlNull(it) } ?: url
            val response = newMovieLoadResponse(title, url, TvType.AnimeMovie, playUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
            TmdbHelper.enrich(response, isMovie = true, hints = tags + info)
            return response
        }

        val episodes = epEls.mapNotNull { a ->
            val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val numText = a.selectFirst(".epl-num")?.text().orEmpty()
            val label = a.selectFirst(".epl-title")?.text()?.trim()?.ifBlank { null } ?: a.text().trim()
            val epNum = Regex("""(\d+)""").find(numText)?.value?.toIntOrNull()
                ?: Regex("""(?:Episode|Ep)\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(epUrl) {
                this.name = if (epNum != null) "Episode $epNum" else label.ifBlank { "Episode" }
                this.episode = epNum
            }
        }.reversed().ifEmpty { listOf(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 }) }

        val response = newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.recommendations = recommendations
            this.showStatus = when {
                status == null -> null
                status.contains("Completed", true) || status.contains("Tamat", true) -> ShowStatus.Completed
                else -> ShowStatus.Ongoing
            }
            addActors(actors)
            addTrailer(trailer)
            score?.let { this.score = Score.from10(it) }
        }
        TmdbHelper.enrich(response, isMovie = false, hints = tags + info)
        return response
    }

    private fun srcFromMirror(value: String): String? {
        if (value.isBlank()) return null
        val srcRegex = Regex("""src\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
        srcRegex.find(value)?.groupValues?.get(1)?.let { return normalizeUrl(it) }
        if (value.startsWith("http") || value.startsWith("//")) return normalizeUrl(value)
        return runCatching {
            val decoded = String(android.util.Base64.decode(value.replace('-', '+').replace('_', '/').let { it + "=".repeat((4 - it.length % 4) % 4) }, android.util.Base64.DEFAULT), Charsets.UTF_8)
            val extracted = srcRegex.find(decoded)?.groupValues?.get(1)
                ?: decoded.trim().takeIf { it.startsWith("http") || it.startsWith("//") }
            extracted?.let { normalizeUrl(it) }
        }.getOrNull()
    }

    private fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    }

    private fun subTagFor(label: String): String {
        return when {
            label.contains("indo", ignoreCase = true) -> "Sub Indo"
            label.contains("eng", ignoreCase = true) -> "Eng Sub"
            else -> ""
        }
    }

    private suspend fun extractOkRu(
        embedUrl: String,
        subTag: String,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "$mainUrl/"
                )
            ).document
            val dataOptions = doc.selectFirst("[data-options]")?.attr("data-options") ?: return
            val optionsJson = JSONObject(dataOptions)
            val flashvars = optionsJson.optJSONObject("flashvars") ?: return
            val metaRaw = flashvars.opt("metadata") ?: return
            val meta = when (metaRaw) {
                is JSONObject -> metaRaw
                is String -> JSONObject(metaRaw)
                else -> return
            }

            val sourceName = if (subTag.isNotBlank()) "OK.ru ($subTag)" else "OK.ru"
            val hlsUrl = meta.optString("hlsManifestUrl").trim()
            if (hlsUrl.startsWith("http")) {
                val okHeaders = mapOf("Referer" to "https://ok.ru/", "Origin" to "https://ok.ru", "User-Agent" to userAgent, "Accept" to "*/*")
                val hasSplitAudio = runCatching {
                    app.get(hlsUrl, headers = okHeaders, timeout = 6L).text
                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                }.getOrDefault(false)
                val links = if (hasSplitAudio) emptyList() else runCatching {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = hlsUrl,
                        referer = "https://ok.ru/",
                        headers = okHeaders
                    )
                }.getOrDefault(emptyList())

                if (links.isNotEmpty()) {
                    links.forEach { callback(it) }
                } else {
                    callback(
                        newExtractorLink(sourceName, sourceName, hlsUrl, type = ExtractorLinkType.M3U8) {
                            this.referer = "https://ok.ru/"
                            this.headers = mapOf("Referer" to "https://ok.ru/", "Origin" to "https://ok.ru", "User-Agent" to userAgent, "Accept" to "*/*")
                        }
                    )
                }
            }

            val videos = meta.optJSONArray("videos") ?: return
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val vUrl = v.optString("url").trim()
                if (!vUrl.startsWith("http")) continue
                val vName = v.optString("name").lowercase()
                val quality = when (vName) {
                    "full" -> Qualities.P1080.value
                    "hd" -> Qualities.P720.value
                    "sd" -> Qualities.P480.value
                    "low" -> Qualities.P360.value
                    "lowest" -> Qualities.P240.value
                    else -> Qualities.Unknown.value
                }
                val qLabel = when (vName) {
                    "full" -> "1080p"
                    "hd" -> "720p"
                    "sd" -> "480p"
                    "low" -> "360p"
                    "lowest" -> "240p"
                    else -> vName.ifBlank { "Auto" }
                }
                callback(
                    newExtractorLink(sourceName, "$sourceName $qLabel", vUrl, type = ExtractorLinkType.VIDEO) {
                        this.quality = quality
                        this.referer = "https://ok.ru/"
                        this.headers = mapOf("Referer" to "https://ok.ru/", "Origin" to "https://ok.ru", "User-Agent" to userAgent, "Accept" to "*/*")
                    }
                )
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun extractDailymotion(
        embedUrl: String,
        refererUrl: String,
        subTag: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val videoId = Regex("""[?&]video=([a-zA-Z0-9]+)""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""/video/([a-zA-Z0-9]+)""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: return

        var dmFound = false
        val dmCounting: (ExtractorLink) -> Unit = {
            dmFound = true
            callback(it)
        }
        runCatching {
            loadExtractor("https://www.dailymotion.com/embed/video/$videoId", refererUrl, subtitleCallback, dmCounting)
        }
        if (dmFound) return

        try {
            val metaText = app.get(
                "https://www.dailymotion.com/player/metadata/video/$videoId",
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "https://geo.dailymotion.com/"
                )
            ).text
            val meta = JSONObject(metaText)
            val autoArr = meta.optJSONObject("qualities")?.optJSONArray("auto") ?: return
            val sourceName = if (subTag.isNotBlank()) "Dailymotion ($subTag)" else "Dailymotion"
            for (i in 0 until autoArr.length()) {
                val m3u8Url = autoArr.optJSONObject(i)?.optString("url")?.trim().orEmpty()
                if (!m3u8Url.startsWith("http")) continue
                val dmHeaders = mapOf("Referer" to "https://geo.dailymotion.com/", "Origin" to "https://geo.dailymotion.com", "User-Agent" to userAgent, "Accept" to "*/*")
                val hasSplitAudio = runCatching {
                    app.get(m3u8Url, headers = dmHeaders, timeout = 6L).text
                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                }.getOrDefault(false)
                val links = if (hasSplitAudio) emptyList() else runCatching {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = m3u8Url,
                        referer = "https://geo.dailymotion.com/",
                        headers = dmHeaders
                    )
                }.getOrDefault(emptyList())
                if (links.isNotEmpty()) {
                    links.forEach { callback(it) }
                } else {
                    callback(
                        newExtractorLink(sourceName, sourceName, m3u8Url, type = ExtractorLinkType.M3U8) {
                            this.referer = "https://geo.dailymotion.com/"
                            this.headers = dmHeaders
                        }
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun extractOdysee(
        embedUrl: String,
        subTag: String,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val html = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "$mainUrl/"
                )
            ).text
            val contentUrl = Regex(""""contentUrl"\s*:\s*"([^"]+)"""")
                .find(html)?.groupValues?.getOrNull(1)?.replace("\\/", "/") ?: return
            if (!contentUrl.startsWith("http")) return
            val sourceName = if (subTag.isNotBlank()) "Odysee ($subTag)" else "Odysee"
            val isM3u8 = contentUrl.contains(".m3u8", ignoreCase = true)
            callback(
                newExtractorLink(
                    sourceName,
                    sourceName,
                    contentUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://odysee.com/"
                    this.headers = mapOf("Referer" to "https://odysee.com/", "Origin" to "https://odysee.com", "User-Agent" to userAgent, "Accept" to "*/*")
                }
            )
        } catch (_: Exception) {
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers).document
        val mirrors = mutableListOf<Pair<String, String>>()

        doc.select("select.mirror option").forEach { opt ->
            val label = opt.text().trim()
            val src = srcFromMirror(opt.attr("value").trim()) ?: return@forEach
            if (src.startsWith("http")) {
                mirrors.add(label to src)
            }
        }

        if (mirrors.isEmpty()) {
            doc.select(".player-embed iframe[src], #pembed iframe[src]").forEach { iframe ->
                val src = fixUrlNull(iframe.attr("src"))?.let { normalizeUrl(it) } ?: return@forEach
                if (src.startsWith("http")) {
                    mirrors.add("" to src)
                }
            }
        }

        val uniqueMirrors = mirrors.distinctBy { it.second }.sortedWith(
            compareByDescending<Pair<String, String>> { (label, _) ->
                label.contains("indo", ignoreCase = true)
            }.thenBy { (_, src) ->
                when {
                    src.contains("ok.ru") -> 0
                    src.contains("dailymotion") -> 1
                    src.contains("odysee") -> 3
                    else -> 2
                }
            }
        )

        var found = false
        val seenUrls = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = {
            if (seenUrls.add(it.url)) { found = true; callback(it) }
        }

        for ((label, src) in uniqueMirrors) {
            val subTag = subTagFor(label)
            runCatching {
                when {
                    src.contains("ok.ru") -> extractOkRu(src, subTag, counting)
                    src.contains("dailymotion") -> extractDailymotion(src, data, subTag, subtitleCallback, counting)
                    src.contains("odysee") -> extractOdysee(src, subTag, counting)
                    else -> loadExtractor(src, data, subtitleCallback, counting)
                }
            }
        }

        return found
    }
}

