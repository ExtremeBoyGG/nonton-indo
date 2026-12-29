package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

// DutaFilm (https://dutafilm.in) — film bioskop, serial TV, & drama Asia subtitle Indonesia.
// Satu platform dengan DrakorKita: katalog HTML (/explore?..., /watch/<slug>.html),
// halaman detail memuat script base64-digit ter-encode yang menunjuk API
// https://api.drakor.bid/c_api:
//   episode_mob.php    -> daftar episode (untuk film berisi 1 item "unnamed")
//   server_mob.php     -> daftar server (loc + P2P/Hydrax/SB/Filemoon)
//   video.php          -> playlist HLS 480p/720p/1080p langsung (wajib header X-Hls-Key)
//   video_<server>.php -> URL embed untuk extractor bawaan
class DutaFilm : MainAPI() {
    override var mainUrl = "https://dutafilm.in"
    override var name = "DutaFilm"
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
            "Accept" to "text/html,application/xhtml+xml,application/json,*/*",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    private val desktopHeaders
        get() = headers + mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )

    override val mainPage = mainPageOf(
        "$mainUrl/explore?media_type=movie" to "Film Terbaru",
        "$mainUrl/explore?media_type=tv" to "Serial & Drama Terbaru",
        "$mainUrl/explore?country=korea&media_type=tv" to "Drama Korea",
        "$mainUrl/explore?country=korea&media_type=movie" to "Film Korea",
        "$mainUrl/explore?country=united%20states&media_type=movie" to "Film Barat",
        "$mainUrl/explore?country=japan&media_type=movie" to "Film Jepang",
        "$mainUrl/explore?country=india&media_type=movie" to "Film India",
        "$mainUrl/explore?country=thailand&media_type=tv" to "Drama Thailand",
        "$mainUrl/explore?category=1&media_type=movie" to "Anime Movie",
        "$mainUrl/explore?category=1&media_type=tv" to "Anime Series"
    )

    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        return base + (if (base.contains("?")) "&" else "?") + "page=$page"
    }

    private suspend fun fetchCatalog(url: String): Document {
        val first = runCatching { app.get(url, headers = headers, timeout = 20L).document }.getOrNull()
        if (first != null && first.selectFirst("a[href*='/watch/']") != null) return first
        val second = runCatching { app.get(url, headers = desktopHeaders, timeout = 20L).document }.getOrNull()
        if (second != null && second.selectFirst("a[href*='/watch/']") != null) return second
        val answered = second ?: first
        if (answered != null) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        throw ErrorLoadingException("$name tidak menjawab, coba lagi sebentar lagi.")
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""(?i)^(?:nonton|streaming)\s+(?:film|drama korea|serial)?\s*"""), "")
        .replace(Regex("""(?i)\s+subtitle?\s*indonesia.*$"""), "")
        .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun yearOf(raw: String, href: String): Int? =
        Regex("""\((\d{4})\)""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""-(\d{4})-[a-z0-9]+\.html$""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun toSearchResponse(el: Element, defaultIsMovie: Boolean): SearchResponse? {
        val href = fixUrlNull(el.attr("href")) ?: return null
        if (!href.contains("/watch/", ignoreCase = true)) return null
        val rawTitle = el.attr("title").trim().ifBlank { null }
            ?: el.selectFirst(".mv-desc")?.ownText()?.trim()?.ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim()?.takeIf { !it.equals("movie poster", true) }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val year = yearOf(rawTitle, href)
        val img = el.selectFirst("img.mv-poster, img")
        val poster = img?.let {
            val s = it.attr("data-src").ifBlank { it.attr("src") }.trim()
            if (s.contains("default.png", true) || s.startsWith("data:")) null else fixUrlNull(s)
        }
        val qual = el.selectFirst(".mv-qual")?.text()?.trim()?.ifBlank { null }
        val descText = el.selectFirst(".mv-desc")?.text().orEmpty()
        val isSeries = when {
            Regex("""\b(?:ep|eps|episode)\s*\d+""", RegexOption.IGNORE_CASE).containsMatchIn(descText) -> true
            Regex("""\bS\d+\b""", RegexOption.IGNORE_CASE).containsMatchIn(qual.orEmpty()) -> true
            else -> !defaultIsMovie
        }
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                if (qual != null && !qual.contains("EP", true)) addQuality(qual)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetchCatalog(pageUrl(request.data, page))
        val isMovieSection = request.data.contains("media_type=movie")
        val items = doc.select("a[href*='/watch/']:has(img.mv-poster), a[href*='/watch/']:has(.mv)")
            .mapNotNull { toSearchResponse(it, isMovieSection) }
            .distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchCatalog("$mainUrl/explore?q=$q")
        return doc.select("a[href*='/watch/']:has(img.mv-poster), a[href*='/watch/']:has(.mv)")
            .mapNotNull { toSearchResponse(it, defaultIsMovie = true) }
            .distinctBy { it.url }
    }

    private data class DetailGlobals(
        val movieId: String,
        val cat: String,
        val tag: String,
        val c: String,
        val t: String,
        val apiHost: String,
        val movieTitle: String?
    )

    private fun decodeGlobals(html: String): DetailGlobals? {
        val scriptMatches = Regex("""<script>[A-Za-z0-9_]+='([A-Za-z0-9+/=.]+)';""").findAll(html)
        for (match in scriptMatches) {
            val encoded = match.groupValues[1]
            if (encoded.length < 300 || encoded.length > 40_000) continue
            val decoded = runCatching {
                encoded.split(".").joinToString("") { part ->
                    if (part.isBlank()) return@joinToString ""
                    val padded = part + "=".repeat((4 - part.length % 4) % 4)
                    val raw = String(Base64.decode(padded, Base64.DEFAULT), Charsets.ISO_8859_1)
                    val digits = raw.filter { it.isDigit() }
                    if (digits.isEmpty()) "" else digits.toInt().toChar().toString()
                }
            }.getOrNull() ?: continue
            val init = Regex("""initEpisodeList\('([^']+)',\s*'([^']+)',\s*'([^']+)'\)""").find(decoded)
                ?: continue
            fun global(name: String): String? =
                Regex("""var\s+$name\s*=\s*'([^']*)'""").find(decoded)?.groupValues?.get(1)
            return DetailGlobals(
                movieId = init.groupValues[1],
                cat = init.groupValues[2],
                tag = init.groupValues[3],
                c = global("c") ?: "",
                t = global("t") ?: "",
                apiHost = global("c_api_host") ?: "https://api.drakor.bid/c_api",
                movieTitle = global("movie_title")
            )
        }
        return null
    }

    private fun apiUrl(globals: DetailGlobals, endpoint: String, params: String): String =
        "${globals.apiHost}/$endpoint?is_mob=1&is_uc=0&$params&c=${globals.c}&t=${globals.t}"

    private fun parseClockDuration(raw: String): Int? {
        val parts = raw.trim().split(":").mapNotNull { it.trim().toIntOrNull() }
        val minutes = when (parts.size) {
            3 -> parts[0] * 60 + parts[1]
            2 -> parts[0]
            else -> return null
        }
        return minutes.takeIf { it > 0 }
    }

    override suspend fun load(url: String): LoadResponse {
        val html = app.get(url, headers = headers, timeout = 20L).text
        val doc = Jsoup.parse(html, url)
        val globals = decodeGlobals(html)
            ?: throw ErrorLoadingException("Gagal membaca data pemutar $name.")

        val rawTitle = globals.movieTitle?.ifBlank { null }
            ?: doc.selectFirst(".vid-details-right h3")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[itemprop='name']")?.attr("content")?.trim()?.ifBlank { null }
            ?: name
        val year = yearOf(rawTitle, url)
            ?: doc.selectFirst("a[href*='/explore?year=']")?.text()?.trim()?.toIntOrNull()
        val title = cleanTitle(rawTitle)
        val poster = fixUrlNull(doc.selectFirst("meta[itemprop='image']")?.attr("content"))
            ?: fixUrlNull(doc.selectFirst(".vid-details-left img")?.attr("src"))
        val plot = doc.selectFirst(".vid-details-right p")?.text()?.trim()?.ifBlank { null }
        val tags = doc.select(".vid-details-right a[href*='/explore?genre=']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val countries = doc.select(".vid-details-right a[href*='/explore?country=']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val rating = doc.selectFirst("span[itemprop='ratingValue']")?.text()?.trim()
            ?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
        val duration = Regex("""\b(\d+:\d{2}(?::\d{2})?)\b""")
            .find(doc.selectFirst(".vid-details-right")?.text().orEmpty())
            ?.groupValues?.getOrNull(1)?.let(::parseClockDuration)
        val actors = doc.select("[itemprop='actor'] a, a[href*='cast=']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
            .map { Actor(it) }
        val recs = doc.select("a[href*='/watch/']:has(img.mv-poster), a[href*='/watch/']:has(.mv)")
            .mapNotNull { toSearchResponse(it, defaultIsMovie = true) }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            .distinctBy { it.url }
            .take(12)

        val episodeJson = JSONObject(
            app.get(
                apiUrl(
                    globals, "episode_mob.php",
                    "movie_id=${globals.movieId}&cat=${globals.cat}&tag=${globals.tag}"
                ),
                headers = headers + ("Referer" to url),
                timeout = 20L
            ).text
        )
        val activeCat = episodeJson.optString("active_cat").ifBlank { globals.cat }
        val activeTag = episodeJson.optString("active_tag").ifBlank { globals.tag }
        val episodeDoc = Jsoup.parse(episodeJson.optString("episode_lists"))
        val episodeEls = episodeDoc.select("a[data-epid]")

        fun episodeData(epId: String, serverXid: String): String = JSONObject()
            .put("epId", epId)
            .put("cat", activeCat)
            .put("tag", activeTag)
            .put("serverXid", serverXid)
            .put("c", globals.c)
            .put("t", globals.t)
            .put("apiHost", globals.apiHost)
            .put("detailUrl", url)
            .toString()

        val firstEpText = episodeEls.firstOrNull()?.text()?.trim().orEmpty()
        val isMovie = episodeEls.size <= 1 && (
            episodeEls.isEmpty() ||
                firstEpText.equals("unnamed", true) ||
                firstEpText.equals("full", true) ||
                doc.selectFirst("[itemtype*='schema.org/Movie']") != null
            )

        val response = if (isMovie) {
            val first = episodeEls.firstOrNull()
            val data = if (first != null) {
                episodeData(
                    first.attr("data-epid"),
                    first.attr("data-server_xid").ifBlank { episodeJson.optString("server_xid") }
                )
            } else {
                episodeData(
                    episodeJson.optString("first_ep_id"),
                    episodeJson.optString("server_xid")
                )
            }
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recs
                rating?.let { this.score = Score.from10(it) }
                if (actors.isNotEmpty()) addActors(actors)
            }
        } else {
            val episodes = episodeEls.mapIndexedNotNull { idx, a ->
                val epId = a.attr("data-epid").ifBlank { return@mapIndexedNotNull null }
                val epNum = a.text().trim().toIntOrNull()
                    ?: Regex("""epz-(\d+)""").find(a.className())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (idx + 1)
                newEpisode(
                    episodeData(
                        epId,
                        a.attr("data-server_xid").ifBlank { episodeJson.optString("server_xid") }
                    )
                ) {
                    this.name = "Episode $epNum"
                    this.season = 1
                    this.episode = epNum
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recs
                rating?.let { this.score = Score.from10(it) }
                if (actors.isNotEmpty()) addActors(actors)
            }
        }

        TmdbHelper.enrich(response, isMovie = isMovie, hints = tags + countries)
        return response
    }

    private fun qualityOf(res: String?): Int = when {
        res == null -> Qualities.Unknown.value
        res.contains("2160") -> Qualities.P2160.value
        res.contains("1440") -> Qualities.P1440.value
        res.contains("1080") -> Qualities.P1080.value
        res.contains("720") -> Qualities.P720.value
        res.contains("480") -> Qualities.P480.value
        res.contains("360") -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val epId = payload.optString("epId").ifBlank { return false }
        val cat = payload.optString("cat").ifBlank { "hs" }
        val tag = payload.optString("tag").ifBlank { "ind" }
        val serverXid = payload.optString("serverXid")
        val detailUrl = payload.optString("detailUrl").ifBlank { "$mainUrl/" }
        val globals = DetailGlobals(
            movieId = "",
            cat = cat,
            tag = tag,
            c = payload.optString("c"),
            t = payload.optString("t"),
            apiHost = payload.optString("apiHost").ifBlank { "https://api.drakor.bid/c_api" },
            movieTitle = null
        )
        val apiHeaders = headers + ("Referer" to detailUrl)
        var found = false
        val counting: (ExtractorLink) -> Unit = { link ->
            found = true
            callback(link)
        }

        val serverJson = runCatching {
            JSONObject(
                app.get(
                    apiUrl(
                        globals, "server_mob.php",
                        "episode_id=$epId&cat=$cat&tag=$tag&server_xid=$serverXid"
                    ),
                    headers = apiHeaders,
                    timeout = 20L
                ).text
            )
        }.getOrNull()
        val serverData = serverJson?.optJSONObject("data")
        val qua = serverData?.optString("qua")?.ifBlank { "web" } ?: "web"
        val serverId = serverData?.optString("server_id")?.ifBlank { serverXid } ?: serverXid

        runCatching {
            val videoJson = JSONObject(
                app.get(
                    apiUrl(
                        globals, "video.php",
                        "id=$epId&qua=$qua&server_id=$serverId&cat=$cat&tag=$tag"
                    ),
                    headers = apiHeaders,
                    timeout = 20L
                ).text
            )
            val hlsKey = videoJson.optString("hls_key")
            val fileField = videoJson.optString("file")
            val entries = Regex("""\[([^\]]*)\](https?://[^\s,\]]+)""").findAll(fileField)
            for (entry in entries) {
                val label = entry.groupValues[1].replace(Regex("<[^>]+>"), " ")
                val streamUrl = entry.groupValues[2]
                val res = Regex("""(\d{3,4})p""").find(label)?.groupValues?.getOrNull(1)
                counting(
                    newExtractorLink(
                        name,
                        "$name ${res?.plus("p") ?: "HLS"}",
                        streamUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.quality = qualityOf(res)
                        this.referer = "$mainUrl/"
                        val h = mutableMapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
                        if (hlsKey.isNotBlank()) h["X-Hls-Key"] = hlsKey
                        this.headers = h
                    }
                )
            }
            val subtitleField = videoJson.optString("subtitle")
            if (subtitleField.isNotBlank() && !subtitleField.equals("off", true)) {
                for (entry in Regex("""\[([^\]]+)\](https?://[^\s,\]]+)""").findAll(subtitleField)) {
                    subtitleCallback(newSubtitleFile(entry.groupValues[1].trim(), entry.groupValues[2]))
                }
            }
        }

        val serverLists = serverJson?.optString("server_lists").orEmpty()
        val embedCalls = Regex(
            """loadVideo(P2P|HYDRAX|SB|FILEMOON)\('([^']+)','([^']*)','([^']*)','([^']*)','([^']*)','([^']*)'"""
        ).findAll(serverLists)
            .map { it.groupValues }
            .distinctBy { "${it[1]}|${it[4]}" }
            .toList()
        for (call in embedCalls) {
            val serverName = call[1].lowercase()
            runCatching {
                val embedJson = JSONObject(
                    app.get(
                        apiUrl(
                            globals, "video_$serverName.php",
                            "id=${call[2]}&qua=${call[3]}&res=${call[4]}" +
                                "&server_id=${call[5]}&cat=${call[6]}&tag=${call[7]}"
                        ),
                        headers = apiHeaders,
                        timeout = 15L
                    ).text
                )
                val embedUrl = embedJson.optString("${serverName}_url")
                    .ifBlank { embedJson.optString("url") }
                if (embedUrl.startsWith("http")) {
                    loadExtractor(embedUrl, detailUrl, subtitleCallback, counting)
                }
            }
        }

        if (!found) {
            throw ErrorLoadingException("Tautan putar $name tidak ditemukan dari server.")
        }
        return true
    }
}
