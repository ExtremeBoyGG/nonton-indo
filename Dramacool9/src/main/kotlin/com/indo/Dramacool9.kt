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
import java.net.URLEncoder

// Dramacool9 (dramacool9.com.ro, WordPress dramacool).
// Server utama : wp-content/plugins/kisskh-player-wp-plugin/kisskh-fast.php?r=player&id=<id>
//   -> GET ?r=source&id=<id> -> JSON { status, source (.m3u8), tracks[] (multi-sub incl. Indonesia!) }
// Cadangan     : vidbasic.top/embed/<id>
class Dramacool9 : MainAPI() {
    override var mainUrl = "https://dramacool9.com.ro"
    override var name = "Dramacool9"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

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
        "category/latest-asian-drama-releases-hd/" to "Latest Updates",
        "country/south-korea" to "Korean Drama",
        "country/china" to "Chinese Drama",
        "country/japan" to "Japanese Drama",
        "country/thailands1" to "Thai Drama",
        "country/hong-kong" to "Hong Kong Drama",
        "category/kshows" to "KShows"
    )

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""\s+(?:Episode|Ep)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+English\s+Sub.*$""", RegexOption.IGNORE_CASE), "")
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
        val a = el.selectFirst("a.mask[href], a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = el.selectFirst("img")
        val rawTitle = a.attr("title").trim()
            .ifBlank { el.selectFirst("h3, h2")?.text()?.trim().orEmpty() }
            .ifBlank { img?.attr("alt")?.trim().orEmpty() }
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
        val base = request.data.trimEnd('/')
        val url = if (page <= 1) "$mainUrl/$base/" else "$mainUrl/$base/page/$page/"
        val res = app.get(url, headers = headers, timeout = 20L)
        if (res.code == 404) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val doc = res.document
        val items = doc.select("ul.box li")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.size >= 12)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select("ul.box li")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val originalUrl = fixUrl(url)
        var targetUrl = originalUrl
        var doc = app.get(targetUrl, headers = headers, timeout = 20L).document

        // Jika dibuka dari tautan episode (-episode-N.html), pindah ke halaman detail seri
        if (targetUrl.contains(Regex("""-episode-\d+\.html$""", RegexOption.IGNORE_CASE))) {
            val baseGuess = targetUrl.replace(Regex("""-episode-\d+\.html$""", RegexOption.IGNORE_CASE), "")
            val seriesLink = doc.selectFirst("a[href=\"$baseGuess\"], a[href=\"$baseGuess/\"]")?.attr("href")
                ?: baseGuess
            val seriesRes = app.get(seriesLink, headers = headers, timeout = 20L)
            if (seriesRes.code == 200) {
                targetUrl = seriesLink
                doc = seriesRes.document
            }
        }

        val rawTitle = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle).ifBlank { rawTitle }
        val poster = doc.selectFirst(".details img, .img img, meta[property=og:image]")?.let { el ->
            if (el.tagName() == "meta") el.attr("content") else el.posterUrl()
        }?.let { fixUrlNull(it) }
        val plot = doc.selectFirst(".synopsis p:not(:empty), .synopsis")?.text()
            ?.removePrefix("Synopsis:")?.trim()?.takeIf { it.length > 10 }
        val year = doc.selectFirst("p.release-year a")?.text()?.trim()?.toIntOrNull()
            ?: extractYear(rawTitle)
        val country = doc.selectFirst("p.country a")?.text()?.trim()
        val tags = doc.select("p.genres a").map { it.text().trim() }.filter { it.isNotBlank() }
        val season = Regex("""Season\s*(\d{1,2})""", RegexOption.IGNORE_CASE).find(rawTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

        val epLinks = doc.select("#all-episodes ul.list li a[href], ul.list li a[href]")
            .filter { it.attr("href").contains(".html") }
        val episodes = epLinks.mapNotNull { a ->
            val epHref = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val epText = a.attr("title").ifBlank { a.text() }.trim()
            val epNum = Regex("""(?i)(?:episode|ep)[\s\-]*(\d+)""").find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""-episode-(\d+)\.html""").find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
            newEpisode(epHref) {
                this.name = epNum?.let { "Episode $it" } ?: epText.ifBlank { "Episode" }
                this.season = season
                this.episode = epNum
            }
        }.distinctBy { it.data }.toMutableList()

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode(originalUrl) {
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
            this.tags = tags
        }
        val hints = listOfNotNull(country?.takeIf { it.isNotBlank() })
        TmdbHelper.enrich(response, isMovie = false, hints = hints)
        return response
    }

    private suspend fun extractKisskhFast(
        playerUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("""[?&]id=(\d+)""").find(playerUrl)?.groupValues?.getOrNull(1) ?: return false
        val base = playerUrl.substringBefore("?")
        val srcUrl = "$base?r=source&id=$id"
        val res = app.get(
            srcUrl,
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to refererUrl,
                "Accept" to "application/json, */*"
            ),
            timeout = 20L
        )
        if (res.code != 200) return false
        val json = JSONObject(res.text)
        if (json.optString("status") != "ok") return false
        val streamUrl = json.optString("source").trim()
        if (!streamUrl.startsWith("http")) return false

        // Subtitle tracks (termasuk Indonesia, English, Malay, dll.)
        val tracks = json.optJSONArray("tracks") ?: JSONArray()
        for (i in 0 until tracks.length()) {
            val t = tracks.optJSONObject(i) ?: continue
            val file = t.optString("file").trim()
            if (!file.startsWith("http")) continue
            val label = t.optString("label").trim().ifBlank { "Subtitle" }
            subtitleCallback(newSubtitleFile(label, file))
        }

        val linkHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "Accept" to "*/*"
        )
        val isHls = json.optString("type").equals("hls", true) || streamUrl.contains("m3u8", true)
        if (isHls) {
            val hasSplitAudio = runCatching {
                app.get(streamUrl, headers = linkHeaders, timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val parsed = if (hasSplitAudio) emptyList() else try {
                M3u8Helper.generateM3u8(name, streamUrl, "$mainUrl/", headers = linkHeaders)
            } catch (_: Exception) {
                emptyList()
            }
            if (parsed.isNotEmpty()) {
                parsed.forEach { callback(it) }
                return true
            }
        }
        callback(
            newExtractorLink(
                name,
                "$name KissKH",
                streamUrl,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = "$mainUrl/"
                this.headers = linkHeaders
            }
        )
        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 20L).document
        val candidates = linkedSetOf<String>()
        doc.select("iframe[src], iframe[data-src], [data-src], [data-video]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.ifBlank { el.attr("data-video") }.trim()
            if (src.startsWith("http") || src.startsWith("//")) {
                fixUrlNull(src)?.let { candidates.add(it.replace("&#038;", "&")) }
            }
        }

        var found = false
        for (embed in candidates) {
            if (embed.contains("kisskh-fast.php")) {
                if (extractKisskhFast(embed, data, subtitleCallback, callback)) found = true
            } else if (!embed.contains("googletagmanager") && !embed.contains("histats")) {
                try {
                    if (loadExtractor(embed, data, subtitleCallback, callback)) found = true
                } catch (_: Exception) {
                }
            }
        }
        if (!found) throw ErrorLoadingException("Tautan video $name tidak ditemukan.")
        return true
    }
}
