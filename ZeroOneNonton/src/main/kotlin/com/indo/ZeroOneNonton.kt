package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

// 01NONTON (176.125.243.211, tema Dooplay WordPress).
// Pemutar lewat AJAX action=doo_player_ajax -> embed FirePlayer (cinemaz.cc)
// -> POST ?do=getVideo -> cinemaz.top/video/<id> -> POST /player/index.php?data=<id>&do=getVideo
// -> HLS master.m3u8.
class ZeroOneNonton : MainAPI() {
    override var mainUrl = "https://176.125.243.211"
    override var name = "01NONTON"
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
        "movies/" to "Film Terbaru",
        "tvshows/" to "Serial TV",
        "genre/action/" to "Action",
        "genre/drama/" to "Drama",
        "genre/comedy/" to "Comedy",
        "genre/horror/" to "Horror",
        "genre/thriller/" to "Thriller",
        "genre/romance/" to "Romance",
        "genre/science-fiction/" to "Sci-Fi",
        "genre/animation/" to "Animation"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}page/$page/"
        val doc = fetchDoc(url)
        val items = doc.select("article.item").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        return doc.select("div.result-item article, article.item").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun toSearchResponse(el: Element): SearchResponse? {
        val a = el.selectFirst(".data h3 a, .title a, h3 a, a[href*='/movies/'], a[href*='/tvshows/']") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        if (!href.startsWith(mainUrl) || (!href.contains("/movies/") && !href.contains("/tvshows/"))) return null
        val rawTitle = a.text().trim().ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val img = el.selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
            ?.takeIf { !it.startsWith("data:") }?.let { fixUrlNull(it) }
        val year = el.selectFirst(".data span, .year")?.text()?.let { yearOf(it) } ?: yearOf(rawTitle)
        val score = el.selectFirst(".rating")?.text()?.trim()?.toDoubleOrNull()
        val isSeries = href.contains("/tvshows/")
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
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url)
        val rawTitle = doc.selectFirst(".data h1, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = fixUrlNull(doc.selectFirst("meta[property='og:image']")?.attr("content"))
            ?: fixUrlNull(doc.selectFirst(".poster img")?.attr("src"))
        val plot = doc.selectFirst(".wp-content p, [itemprop='description'] p")?.text()?.trim()?.ifBlank { null }
        val year = doc.selectFirst(".extra .date")?.text()?.let { yearOf(it) } ?: yearOf(rawTitle)
        val score = doc.selectFirst(".dt_rating_vgs, [itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()
        val tags = doc.select(".sgeneros a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val actors = doc.select(".persons .person .name a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val country = doc.selectFirst(".extra .country")?.text()?.trim()
        val isSeries = url.contains("/tvshows/")

        val response = if (isSeries) {
            val episodes = mutableListOf<Episode>()
            doc.select("#seasons .se-c").forEach { seasonEl ->
                val sNum = seasonEl.selectFirst(".se-q .se-t")?.text()?.trim()?.toIntOrNull() ?: 1
                seasonEl.select(".episodios li").forEach { li ->
                    val link = li.selectFirst(".episodiotitle a[href]") ?: return@forEach
                    val epUrl = fixUrlNull(link.attr("href")) ?: return@forEach
                    val epNumText = li.selectFirst(".numerando")?.text().orEmpty()
                    val epNum = Regex("""-\s*(\d+)""").find(epNumText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: Regex("""(\d+)$""").find(epNumText.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val epName = link.text().trim().ifBlank { "Episode ${epNum ?: ""}".trim() }
                    val epThumb = li.selectFirst(".imagen img")?.attr("src")?.let { fixUrlNull(it) }
                    episodes.add(
                        newEpisode(epUrl) {
                            this.name = epName
                            this.season = sNum
                            this.episode = epNum
                            this.posterUrl = epThumb
                        }
                    )
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.distinctBy { it.data }) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actors.map { ActorData(Actor(it, null)) }
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actors.map { ActorData(Actor(it, null)) }
                score?.let { this.score = Score.from10(it) }
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = listOfNotNull(country))
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchDoc(data)
        val options = doc.select(".dooplay_player_option[data-post][data-nume]")
        val embeds = mutableListOf<String>()
        for (opt in options) {
            val postId = opt.attr("data-post").trim()
            val nume = opt.attr("data-nume").trim()
            val type = opt.attr("data-type").trim().ifBlank { "movie" }
            if (postId.isBlank() || nume.isBlank() || nume == "trailer") continue
            runCatching {
                val resp = app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    headers = headers + mapOf("Referer" to data, "X-Requested-With" to "XMLHttpRequest"),
                    data = mapOf("action" to "doo_player_ajax", "post" to postId, "nume" to nume, "type" to type),
                    timeout = 20L
                ).text
                val embedUrl = JSONObject(resp).optString("embed_url").replace("\\/", "/").trim()
                if (embedUrl.startsWith("http")) embeds.add(embedUrl)
            }
        }
        doc.select("iframe[src]").forEach {
            val src = it.attr("src").trim()
            if (src.startsWith("http") && !src.contains("youtube.com") && !src.contains("youtu.be")) {
                embeds.add(src)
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
                if (embedUrl.contains("fireplayer", true) || embedUrl.contains("cinemaz.", true)) {
                    extractFirePlayer(embedUrl, data, counting)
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

    private suspend fun extractFirePlayer(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val uri = URI(embedUrl)
        val origin = "${uri.scheme}://${uri.host}"
        val hash = embedUrl.substringBefore("?").trimEnd('/').substringAfterLast("/")
        if (hash.isBlank()) return false

        // Step 1: cinemaz.cc/fireplayer/video/<hash>?do=getVideo -> { "videoSrc": "https://cinemaz.top/video/<id2>" }
        val step1 = runCatching {
            app.post(
                "$embedUrl?do=getVideo",
                headers = headers + mapOf("Referer" to embedUrl, "Origin" to origin, "X-Requested-With" to "XMLHttpRequest"),
                data = mapOf("hash" to hash, "r" to refererUrl),
                timeout = 20L
            ).text
        }.getOrDefault("")
        val videoSrc = runCatching {
            JSONObject(step1).optString("videoSrc").replace("\\/", "/").trim()
        }.getOrDefault("")

        val targetUrl = if (videoSrc.startsWith("http")) videoSrc else embedUrl
        val tUri = URI(targetUrl)
        val tOrigin = "${tUri.scheme}://${tUri.host}"
        val tHash = targetUrl.substringBefore("?").trimEnd('/').substringAfterLast("/")

        // Step 2: cinemaz.top/player/index.php?data=<id2>&do=getVideo -> { "videoSource": ".../master.m3u8" }
        val step2 = runCatching {
            app.post(
                "$tOrigin/player/index.php?data=$tHash&do=getVideo",
                headers = headers + mapOf("Referer" to targetUrl, "Origin" to tOrigin, "X-Requested-With" to "XMLHttpRequest"),
                data = mapOf("hash" to tHash, "r" to "$origin/"),
                timeout = 20L
            ).text
        }.getOrDefault("")
        val json2 = runCatching { JSONObject(step2) }.getOrNull() ?: return false
        val m3u8 = json2.optString("videoSource").replace("\\/", "/").takeIf { it.startsWith("http") }
            ?: json2.optString("securedLink").replace("\\/", "/").takeIf { it.startsWith("http") }
            ?: return false
        val reqHeaders = mapOf("Referer" to "$tOrigin/", "Origin" to tOrigin, "User-Agent" to userAgent, "Accept" to "*/*")
        val text = runCatching { app.get(m3u8, headers = reqHeaders, timeout = 6L).text }.getOrNull().orEmpty()
        if (text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)) {
            val maxRes = Regex("""RESOLUTION=\d+x(\d+)""").findAll(text)
                .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            val quality = when {
                maxRes >= 1080 -> Qualities.P1080.value
                maxRes >= 720 -> Qualities.P720.value
                maxRes >= 480 -> Qualities.P480.value
                maxRes >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            callback(newExtractorLink(name, name, m3u8, type = ExtractorLinkType.M3U8) {
                this.quality = quality
                this.referer = "$tOrigin/"
                this.headers = reqHeaders
            })
        } else {
            M3u8Helper.generateM3u8(name, m3u8, referer = "$tOrigin/", headers = reqHeaders)
                .filterNot { it.url.contains("iframes-", ignoreCase = true) }
                .forEach(callback)
        }
        return true
    }
}
