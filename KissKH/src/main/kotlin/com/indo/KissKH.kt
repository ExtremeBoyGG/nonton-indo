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
import java.net.URLEncoder

// KissKH (kisskh.do, Angular SPA berbasis REST API).
// Katalog: /api/DramaList/List & /api/DramaList/Search
// Detail : /api/DramaList/Drama/{id}?isq=false
// Stream : /api/DramaList/Episode/{epsId}.png?err=false&ts=&time=&kkey=<vidKey>
// Sub    : /api/Sub/{epsId}?kkey=<subKey>
// kkey diperoleh dari endpoint enc-dec.app/api/enc-kisskh.
class KissKH : MainAPI() {
    override var mainUrl = "https://kisskh.do"
    override var name = "KissKH"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama, TvType.TvSeries, TvType.Movie, TvType.Anime
    )

    private val encDecApi = "https://enc-dec.app/api/enc-kisskh"
    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "type=0&sub=0&country=0&status=0&order=1" to "Trending",
        "type=1&sub=0&country=2&status=0&order=2" to "K-Drama Terbaru",
        "type=1&sub=0&country=1&status=0&order=2" to "C-Drama Terbaru",
        "type=1&sub=0&country=3&status=0&order=2" to "J-Drama Terbaru",
        "type=1&sub=0&country=4&status=0&order=2" to "Thailand Drama",
        "type=2&sub=0&country=0&status=0&order=2" to "Film Terbaru",
        "type=3&sub=0&country=0&status=0&order=2" to "Anime",
        "type=4&sub=0&country=0&status=0&order=2" to "Hollywood"
    )

    private fun toSearchResponse(obj: JSONObject): SearchResponse? {
        val id = obj.optInt("id", 0)
        if (id == 0) return null
        val title = obj.optString("title").trim().takeIf { it.isNotBlank() && !it.equals("null", true) } ?: return null
        val thumb = obj.optString("thumbnail").trim().takeIf { it.startsWith("http") }
        val epCount = obj.optInt("episodesCount", 0)
        val url = "$mainUrl/Drama/$id"
        return if (epCount > 1) {
            newTvSeriesSearchResponse(title, url, TvType.AsianDrama) {
                this.posterUrl = thumb
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = thumb
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val res = app.get(
            "$mainUrl/api/DramaList/List?page=$page&${request.data}",
            headers = headers,
            timeout = 20L
        )
        if (res.code != 200) throw ErrorLoadingException("KissKH API error (HTTP ${res.code}).")
        val data = JSONObject(res.text).optJSONArray("data") ?: JSONArray()
        val items = mutableListOf<SearchResponse>()
        for (i in 0 until data.length()) {
            data.optJSONObject(i)?.let { toSearchResponse(it) }?.let { items.add(it) }
        }
        return newHomePageResponse(request.name, items.distinctBy { it.url }, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val res = app.get("$mainUrl/api/DramaList/Search?q=$q&type=0", headers = headers, timeout = 20L)
        if (res.code != 200) return emptyList()
        val arr = JSONArray(res.text)
        val items = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { toSearchResponse(it) }?.let { items.add(it) }
        }
        return items.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = Regex("""[?&]id=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""/(\d+)(?:[/?#]|$)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: throw ErrorLoadingException("ID judul KissKH tidak valid.")

        val res = app.get("$mainUrl/api/DramaList/Drama/$id?isq=false", headers = headers, timeout = 20L)
        if (res.code != 200) throw ErrorLoadingException("Detail KissKH gagal dimuat (HTTP ${res.code}).")
        val json = JSONObject(res.text)
        val title = json.optString("title").trim().takeIf { it.isNotBlank() && !it.equals("null", true) } ?: "KissKH"
        val poster = json.optString("thumbnail").trim().takeIf { it.startsWith("http") }
        val plot = json.optString("description").trim().takeIf { it.isNotBlank() && it != "null" }
        val year = json.optString("releaseDate").take(4).toIntOrNull()
        val country = json.optString("country").trim().takeIf { it.isNotBlank() && it != "null" }
        val typeStr = json.optString("type").trim()
        val season = Regex("""(?i)\bseason\s*(\d{1,2})\b""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val epsArr = json.optJSONArray("episodes") ?: JSONArray()
        val epList = mutableListOf<Episode>()
        for (i in 0 until epsArr.length()) {
            val ep = epsArr.optJSONObject(i) ?: continue
            val epId = ep.optInt("id", 0)
            if (epId == 0) continue
            val epNumRaw = ep.optDouble("number", (i + 1).toDouble())
            val epNum = epNumRaw.toInt().takeIf { it > 0 } ?: (i + 1)
            val labelNum = if (epNumRaw % 1.0 == 0.0) epNum.toString() else epNumRaw.toString()
            epList.add(
                newEpisode("$mainUrl/Episode/$epId") {
                    this.name = "Episode $labelNum"
                    this.season = season
                    this.episode = epNum
                }
            )
        }
        epList.sortBy { it.episode ?: 0 }
        val isMovie = typeStr.equals("Movie", true) && epList.size <= 1
        val response = if (isMovie) {
            val movieData = epList.firstOrNull()?.data ?: url
            newMovieLoadResponse(title, url, TvType.Movie, movieData) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = listOfNotNull(country, typeStr.ifBlank { null })
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.AsianDrama, epList) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = listOfNotNull(country, typeStr.ifBlank { null })
            }
        }
        TmdbHelper.enrich(response, isMovie = isMovie, hints = listOfNotNull(country))
        return response
    }

    private suspend fun getKey(epId: String, type: String): String? {
        return runCatching {
            val raw = app.get("$encDecApi?text=$epId&type=$type", headers = headers, timeout = 10L).text
            JSONObject(raw).optString("result").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epId = Regex("""/Episode/(\d+)""").find(data)?.groupValues?.getOrNull(1)
            ?: Regex("""[?&]ep=(\d+)""").find(data)?.groupValues?.getOrNull(1)
            ?: throw ErrorLoadingException("ID episode KissKH tidak ditemukan.")

        val vidKey = getKey(epId, "vid")
            ?: throw ErrorLoadingException("Token video KissKH (kkey) gagal diperoleh.")
        val srcResp = app.get(
            "$mainUrl/api/DramaList/Episode/$epId.png?err=false&ts=&time=&kkey=$vidKey",
            headers = headers,
            timeout = 20L
        )
        if (srcResp.code != 200) {
            throw ErrorLoadingException("Stream KissKH gagal dimuat (HTTP ${srcResp.code}).")
        }
        val srcJson = JSONObject(srcResp.text)
        var found = false
        val reqHeaders = mapOf(
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "User-Agent" to userAgent,
            "Accept" to "*/*"
        )
        val candidates = listOfNotNull(
            srcJson.optString("Video").takeIf { it.isNotBlank() && it != "null" },
            srcJson.optString("ThirdParty").takeIf { it.isNotBlank() && it != "null" }
        ).distinct()

        for (rawLink in candidates) {
            val link = if (rawLink.startsWith("//")) "https:$rawLink" else rawLink
            runCatching {
                when {
                    link.contains(".m3u8", true) -> {
                        emitM3u8Safely(name, link, "$mainUrl/", reqHeaders, callback)
                        found = true
                    }
                    link.contains(".mp4", true) -> {
                        callback(
                            newExtractorLink(name, name, link, type = ExtractorLinkType.VIDEO) {
                                this.quality = Qualities.P720.value
                                this.referer = "$mainUrl/"
                                this.headers = reqHeaders
                            }
                        )
                        found = true
                    }
                    else -> {
                        val cleaned = link.substringBefore("?").ifBlank { link }
                        loadExtractor(cleaned, "$mainUrl/", subtitleCallback) { l ->
                            found = true
                            callback(l)
                        }
                    }
                }
            }
        }

        // Ambil subtitle (prioritas Indonesia, Inggris, dan lainnya)
        runCatching {
            val subKey = getKey(epId, "sub") ?: return@runCatching
            val subResp = app.get(
                "$mainUrl/api/Sub/$epId?kkey=$subKey",
                headers = headers,
                timeout = 15L
            )
            if (subResp.code == 200) {
                val arr = JSONArray(subResp.text)
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val subUrl = s.optString("src").trim()
                    if (!subUrl.startsWith("http")) continue
                    val label = s.optString("label").ifBlank { s.optString("land") }.ifBlank { "Subtitle" }
                    subtitleCallback(newSubtitleFile(label, subUrl))
                }
            }
        }

        if (!found) {
            throw ErrorLoadingException("Tautan putar KissKH tidak ditemukan.")
        }
        return true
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
