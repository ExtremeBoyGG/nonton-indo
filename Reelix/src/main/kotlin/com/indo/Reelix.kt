package com.indo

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
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

// Reelix (reelix.ac) — katalog Movie, TV Series, & Anime berbasis TMDB ID.
// Stream utama via punkflix.net/<movie|tv>/<tmdbId>.json (HLS hingga 4K) + subtitle,
// dengan fallback paralel ke embed di halaman /watch/... (vidlink, vidbolt, vsembed, dll.).
class Reelix : MainAPI() {
    override var mainUrl = "https://reelix.ac"
    override var name = "Reelix"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Referer" to "$mainUrl/"
        )

    private val playerOrigin = "https://player.cinezo.live"
    private val punkflixBase = "https://punkflix.net"

    override val mainPage = mainPageOf(
        "movies" to "Movies",
        "tv" to "TV Shows",
        "anime" to "Anime",
        "api:action" to "Action",
        "api:drama" to "Drama",
        "api:comedy" to "Comedy",
        "api:horror" to "Horror",
        "api:thriller" to "Thriller",
        "api:romance" to "Romance",
        "api:sci-fi" to "Sci-Fi",
        "api:mystery" to "Mystery",
        "api:animation" to "Animation"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = if (request.data.startsWith("api:")) {
            val slug = request.data.removePrefix("api:")
            val raw = app.get(
                "$mainUrl/api/home/genre/$slug?page=$page&hl=en",
                headers = headers + ("Accept" to "application/json"),
                timeout = 20L
            ).text
            val html = runCatching { JSONObject(raw).optString("html") }.getOrDefault("")
            Jsoup.parse(html, mainUrl)
        } else {
            val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}?page=$page"
            app.get(url, headers = headers, timeout = 20L).document
        }
        val items = doc.select("article.media-card[data-id], article.media-card").mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty() && !request.data.startsWith("api:"))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val raw = app.get(
            "$mainUrl/api/search?q=$q",
            headers = headers + ("Accept" to "application/json"),
            timeout = 15L
        ).text
        val titles = runCatching { JSONObject(raw).optJSONArray("titles") }.getOrNull() ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until titles.length()) {
            val item = titles.optJSONObject(i) ?: continue
            val id = item.optInt("id", 0)
            val slug = item.optString("slug").trim()
            val title = item.optString("title").trim()
            if (id <= 0 || slug.isBlank() || title.isBlank()) continue
            val type = item.optString("type", "movie").lowercase()
            val isSeries = type == "tv" || type == "series" || type == "anime"
            val href = if (isSeries) "$mainUrl/tv/$slug" else "$mainUrl/movie/$slug"
            val poster = item.optString("poster").trim().takeIf { it.startsWith("http") }
            val year = item.optString("year").take(4).toIntOrNull()
            val rating = item.optDouble("rating", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
            out.add(
                if (isSeries) {
                    newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                        this.posterUrl = poster; this.year = year; rating?.let { this.score = Score.from10(it) }
                    }
                } else {
                    newMovieSearchResponse(title, href, TvType.Movie) {
                        this.posterUrl = poster; this.year = year; rating?.let { this.score = Score.from10(it) }
                    }
                }
            )
        }
        return out.distinctBy { it.url }
    }

    private fun toSearchResponse(el: Element): SearchResponse? {
        val link = el.selectFirst("a[href*='/movie/'], a[href*='/tv/'], a[href*='/anime/']") ?: return null
        val href = fixUrlNull(link.attr("href")) ?: return null
        val title = el.attr("data-title").trim().ifBlank { null }
            ?: el.selectFirst("h3, h2, .media-title, .title")?.text()?.trim()?.ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val poster = el.attr("data-poster").trim().takeIf { it.startsWith("http") }
            ?: el.selectFirst("img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }?.takeIf { it.startsWith("http") }
        val dataType = el.attr("data-type").lowercase()
        val isSeries = dataType == "tv" || dataType == "series" || href.contains("/tv/")
        val isAnime = dataType == "anime" || href.contains("/anime/")
        return when {
            isAnime -> newAnimeSearchResponse(title, href, TvType.Anime) { this.posterUrl = poster }
            isSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            else -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers, timeout = 20L).document
        val isSeries = url.contains("/tv/") || doc.selectFirst("[data-tv-id]") != null
        val tmdbId = doc.selectFirst("[data-tv-id]")?.attr("data-tv-id")?.toIntOrNull()
            ?: Regex("""/watch/(?:movie|tv)/(\d+)""").find(doc.html())?.groupValues?.getOrNull(1)?.toIntOrNull()
        val ogTitle = doc.selectFirst("meta[property='og:title']")?.attr("content")?.substringBefore(" full HD")
            ?.removePrefix("Watch ")?.trim()
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: ogTitle
            ?: doc.title().substringBefore(" full HD").removePrefix("Watch ").trim().ifBlank { null }
            ?: name
        val year = Regex("""\b((?:19|20)\d{2})\b""").find(ogTitle.orEmpty() + " " + doc.title())?.groupValues?.getOrNull(1)?.toIntOrNull()
        val title = rawTitle.replace(Regex("""\s*\(?(?:19|20)\d{2}\)?\s*$"""), "").trim().ifBlank { rawTitle }
        val rawPoster = doc.selectFirst("meta[property='og:image']")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst("img[src*='image.tmdb.org']")?.attr("src")
        val poster = rawPoster?.let {
            if (it.contains("wsrv.nl/") && it.contains("url=")) {
                runCatching {
                    val enc = Regex("""[?&]url=([^&]+)""").find(it)?.groupValues?.getOrNull(1)
                    enc?.let { u -> java.net.URLDecoder.decode(u, "UTF-8") }?.takeIf { u -> u.startsWith("http") }
                }.getOrNull() ?: it
            } else it
        }
        val plot = doc.selectFirst("meta[name='description'], meta[property='og:description']")?.attr("content")
            ?.trim()?.ifBlank { null }

        val response = if (isSeries && tmdbId != null) {
            val seasonNums = doc.select("[data-season]")
                .mapNotNull { it.attr("data-season").toIntOrNull() }
                .filter { it > 0 }
                .distinct()
                .sorted()
                .ifEmpty { listOf(1) }
            val episodes = coroutineScope {
                seasonNums.take(12).map { sNum ->
                    async {
                        runCatching {
                            val raw = app.get(
                                "$mainUrl/api/title/tv/$tmdbId/seasons/$sNum",
                                headers = headers + ("Accept" to "application/json"),
                                timeout = 12L
                            ).text
                            val arr = JSONObject(raw).optJSONArray("episodes") ?: return@runCatching emptyList()
                            (0 until arr.length()).mapNotNull { idx ->
                                val ep = arr.optJSONObject(idx) ?: return@mapNotNull null
                                val epNum = ep.optInt("number", idx + 1)
                                newEpisode("tv|$tmdbId|$sNum|$epNum") {
                                    this.name = ep.optString("title").ifBlank { "Episode $epNum" }
                                    this.season = sNum
                                    this.episode = epNum
                                    this.description = ep.optString("overview").ifBlank { null }
                                    this.posterUrl = ep.optString("still").takeIf { it.startsWith("http") }
                                    this.runTime = ep.optInt("runtime", 0).takeIf { it > 0 }
                                }
                            }
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.ifEmpty {
                listOf(newEpisode("tv|$tmdbId|1|1") { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
            }) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            val data = if (tmdbId != null) "movie|$tmdbId" else url
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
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
        val parts = data.split('|')
        val isTv = parts.firstOrNull() == "tv" && parts.size >= 4
        val tmdbId = when {
            isTv -> parts[1].toIntOrNull()
            parts.firstOrNull() == "movie" && parts.size >= 2 -> parts[1].toIntOrNull()
            else -> Regex("""/(?:movie|tv)/(\d+)""").find(data)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } ?: throw ErrorLoadingException("TMDB ID $name tidak ditemukan.")
        val season = if (isTv) parts[2].toIntOrNull() ?: 1 else null
        val episode = if (isTv) parts[3].toIntOrNull() ?: 1 else null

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
            val added = synchronized(subLock) { seenSubs.add(sub.url) }
            if (added) subtitleCallback(sub)
        }

        // 1) Sumber utama: Punkflix JSON API (1080p–4K HLS + subtitles)
        val pfUrl = if (isTv) "$punkflixBase/tv/$tmdbId/$season/$episode.json" else "$punkflixBase/movie/$tmdbId.json"
        val pfEmbedRef = if (isTv) "$playerOrigin/embed/tv/$tmdbId/$season/$episode" else "$playerOrigin/embed/movie/$tmdbId"
        runCatching {
            val resp = app.get(
                pfUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to pfEmbedRef,
                    "Origin" to playerOrigin,
                    "Accept" to "application/json"
                ),
                timeout = 12L
            )
            if (resp.code in 200..299 && resp.text.isNotBlank()) {
                val root = JSONObject(resp.text)
                val stream = root.optJSONObject("stream") ?: root
                val hls = stream.optString("hls").ifBlank { null }
                    ?: stream.optString("url").takeIf { it.contains(".m3u8") }
                if (!hls.isNullOrBlank() && hls.startsWith("http")) {
                    val resStr = when (val qRaw = stream.opt("quality") ?: root.opt("quality")) {
                        is JSONObject -> qRaw.optString("resolution")
                        is String -> qRaw
                        else -> ""
                    }
                    val mRes = Regex("""(\d+)\s*[xX]\s*(\d+)""").find(resStr)
                    val w = mRes?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    val h = mRes?.groupValues?.getOrNull(2)?.toIntOrNull() ?: resStr.filter { it.isDigit() }.toIntOrNull() ?: 0
                    val quality = when {
                        w >= 3800 || h >= 2160 -> Qualities.P2160.value
                        w >= 2500 || h >= 1440 -> Qualities.P1440.value
                        w >= 1900 || h >= 1080 -> Qualities.P1080.value
                        w >= 1260 || h >= 720 -> Qualities.P720.value
                        w >= 840 || h >= 480 -> Qualities.P480.value
                        w >= 600 || h >= 360 -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }
                    counting(
                        newExtractorLink(name, "$name HLS", hls, type = ExtractorLinkType.M3U8) {
                            this.referer = "$playerOrigin/"
                            this.headers = mapOf(
                                "User-Agent" to userAgent,
                                "Origin" to playerOrigin,
                                "Referer" to "$playerOrigin/"
                            )
                            this.quality = quality
                        }
                    )
                }
                val subs = root.optJSONArray("subtitles") ?: stream.optJSONArray("subtitles")
                if (subs != null) {
                    for (i in 0 until subs.length()) {
                        val item = subs.optJSONObject(i) ?: continue
                        val subUrl = item.optString("url").ifBlank { item.optString("file") }.trim()
                        if (!subUrl.startsWith("http")) continue
                        val rawLang = item.optString("lang").ifBlank { item.optString("label") }.ifBlank { "Subtitle" }
                        val label = when (rawLang.lowercase()) {
                            "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                            "en", "eng", "english" -> "English"
                            else -> rawLang
                        }
                        safeSub(newSubtitleFile(label, subUrl))
                    }
                }
            }
        }

        // 2) Fallback paralel: embed dari halaman /watch/...
        if (!foundAny) {
            val watchUrl = if (isTv) "$mainUrl/watch/tv/$tmdbId?season=$season&episode=$episode" else "$mainUrl/watch/movie/$tmdbId"
            val embeds = runCatching {
                val doc = app.get(watchUrl, headers = headers, timeout = 12L).document
                doc.select("[data-embed-url]").mapNotNull { it.attr("data-embed-url").trim().takeIf { u -> u.startsWith("http") } }
                    .distinct()
            }.getOrDefault(emptyList())
            coroutineScope {
                embeds.map { src ->
                    async {
                        runCatching { loadExtractor(src, watchUrl, safeSub, counting) }
                    }
                }.awaitAll()
            }
        }

        if (!foundAny) {
            throw ErrorLoadingException("Tautan putar $name belum tersedia untuk judul ini (biasanya film bioskop/belum rilis digital).")
        }
        return true
    }
}
