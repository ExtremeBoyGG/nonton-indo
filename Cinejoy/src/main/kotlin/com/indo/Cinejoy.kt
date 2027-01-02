package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

// Cinejoy (cinejoy.pk) — katalog & 21 Provider persis seperti halaman beranda Cinejoy
// berbasis TMDB API (bisa diakses meski cinejoy.pk diblokir ISP).
// Stream utama via Punkflix HLS (1080p–4K) + subtitle OpenSubtitles v3 Stremio paralel,
// dengan fallback otomatis ke embed Reelix berbasis TMDB ID.
class Cinejoy : MainAPI() {
    override var mainUrl = "https://cinejoy.pk"
    override var name = "Cinejoy"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbApiKey = "e6333b32409e02a4a6eba6fb7ff866bb"
    private val tmdbBase = "https://api.themoviedb.org/3"
    private val imgW500 = "https://image.tmdb.org/t/p/w500"
    private val imgW1280 = "https://image.tmdb.org/t/p/w1280"
    private val playerOrigin = "https://player.cinezo.live"
    private val punkflixBase = "https://punkflix.net"
    private val reelixFallback = "https://reelix.ac"
    private val opensubtitlesAddon = "https://opensubtitles-v3.strem.io"

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val jsonHeaders = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "application/json"
    )

    private val bibliographicToTerminology = mapOf(
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my",
        "chi" to "zh", "cze" to "cs", "dut" to "nl", "fre" to "fr",
        "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is",
        "mac" to "mk", "mao" to "mi", "may" to "ms", "per" to "fa",
        "rum" to "ro", "slo" to "sk", "tib" to "bo", "wel" to "cy"
    )

    override val mainPage = mainPageOf(
        "tmdb:/trending/movie/day" to "Trending Movies",
        "tmdb:/trending/tv/day" to "Trending Series",
        "tmdb:/movie/top_rated" to "Top Rated Movies",
        "tmdb:/tv/top_rated" to "Top Rated Series",
        "tmdb:/movie/popular" to "Popular Movies",
        "tmdb:/tv/popular" to "Popular Series",
        "tmdb:/movie/now_playing" to "Now Playing",
        "tmdb:/tv/airing_today" to "Airing Today",
        "provider:8" to "Netflix",
        "provider:9" to "Amazon Prime Video",
        "provider:337" to "Disney Plus",
        "provider:350" to "Apple TV+",
        "provider:15" to "Hulu",
        "provider:1899" to "HBO Max",
        "provider:2303" to "Paramount Plus",
        "provider:386" to "Peacock Premium",
        "provider:283" to "Crunchyroll",
        "provider:43" to "Starz",
        "provider:526" to "AMC+",
        "provider:34" to "MGM Plus",
        "provider:520" to "Discovery+",
        "provider:99" to "Shudder",
        "provider:151" to "BritBox",
        "provider:258" to "Criterion Channel",
        "provider:11" to "MUBI",
        "provider:188" to "YouTube Premium",
        "provider:207" to "The Roku Channel",
        "provider:73" to "Tubi TV",
        "provider:300" to "Pluto TV"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = if (request.data.startsWith("provider:")) {
            val providerId = request.data.removePrefix("provider:")
            coroutineScope {
                val moviesDef = async {
                    fetchTmdbList(
                        "$tmdbBase/discover/movie?api_key=$tmdbApiKey&with_watch_providers=$providerId&watch_region=US&sort_by=popularity.desc&page=$page",
                        isMovieDefault = true
                    )
                }
                val seriesDef = async {
                    fetchTmdbList(
                        "$tmdbBase/discover/tv?api_key=$tmdbApiKey&with_watch_providers=$providerId&watch_region=US&sort_by=popularity.desc&page=$page",
                        isMovieDefault = false
                    )
                }
                interleave(moviesDef.await(), seriesDef.await())
            }
        } else {
            val path = request.data.removePrefix("tmdb:")
            val isMovie = !path.contains("/tv/")
            fetchTmdbList("$tmdbBase$path?api_key=$tmdbApiKey&language=en-US&page=$page", isMovieDefault = isMovie)
        }
        return newHomePageResponse(request.name, items.distinctBy { it.url }, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()
        return fetchTmdbList(
            "$tmdbBase/search/multi?api_key=$tmdbApiKey&language=en-US&include_adult=false&query=$q&page=1",
            isMovieDefault = true
        ).distinctBy { it.url }
    }

    private suspend fun fetchTmdbList(url: String, isMovieDefault: Boolean): List<SearchResponse> {
        val raw = runCatching { app.get(url, headers = jsonHeaders, timeout = 15L).text }.getOrNull() ?: return emptyList()
        val results = runCatching { JSONObject(raw).optJSONArray("results") }.getOrNull() ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val mediaType = item.optString("media_type").lowercase()
            if (mediaType == "person") continue
            val isTv = when (mediaType) {
                "tv" -> true
                "movie" -> false
                else -> !isMovieDefault
            }
            toSearchResponse(item, isTv)?.let { out.add(it) }
        }
        return out
    }

    private fun toSearchResponse(item: JSONObject, isTv: Boolean): SearchResponse? {
        val id = item.optInt("id", 0)
        if (id <= 0) return null
        val title = (if (isTv) item.optString("name") else item.optString("title"))
            .ifBlank { item.optString("title").ifBlank { item.optString("name") } }
            .trim()
        if (title.isBlank()) return null
        val posterPath = item.optString("poster_path").takeIf { it.isNotBlank() && it != "null" }
        val poster = posterPath?.let { "$imgW500$it" }
        val dateStr = if (isTv) item.optString("first_air_date") else item.optString("release_date")
        val year = dateStr.take(4).toIntOrNull()
        val rating = item.optDouble("vote_average", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
        val dataUrl = if (isTv) "$mainUrl/tv/$id" else "$mainUrl/movie/$id"
        return if (isTv) {
            newTvSeriesSearchResponse(title, dataUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                rating?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, dataUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                rating?.let { this.score = Score.from10(it) }
            }
        }
    }

    private fun interleave(a: List<SearchResponse>, b: List<SearchResponse>): List<SearchResponse> {
        val max = maxOf(a.size, b.size)
        val out = ArrayList<SearchResponse>(a.size + b.size)
        for (i in 0 until max) {
            if (i < a.size) out.add(a[i])
            if (i < b.size) out.add(b[i])
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val isTv = url.contains("/tv/") || url.contains("/series/")
        val tmdbId = Regex("""/(?:movie|tv|series)/(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: throw ErrorLoadingException("TMDB ID Cinejoy tidak valid.")
        val type = if (isTv) "tv" else "movie"
        val raw = app.get(
            "$tmdbBase/$type/$tmdbId?api_key=$tmdbApiKey&language=en-US&append_to_response=credits,videos,external_ids,recommendations",
            headers = jsonHeaders,
            timeout = 18L
        ).text
        val obj = JSONObject(raw)

        val title = (if (isTv) obj.optString("name") else obj.optString("title"))
            .ifBlank { obj.optString("original_title").ifBlank { obj.optString("original_name") } }
            .ifBlank { name }
        val poster = obj.optString("poster_path").takeIf { it.isNotBlank() && it != "null" }?.let { "$imgW500$it" }
        val backdrop = obj.optString("backdrop_path").takeIf { it.isNotBlank() && it != "null" }?.let { "$imgW1280$it" }
        val plot = obj.optString("overview").trim().ifBlank { null }
        val dateStr = if (isTv) obj.optString("first_air_date") else obj.optString("release_date")
        val year = dateStr.take(4).toIntOrNull()
        val rating = obj.optDouble("vote_average", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
        val runtime = if (isTv) {
            obj.optJSONArray("episode_run_time")?.optInt(0, 0)?.takeIf { it > 0 }
        } else {
            obj.optInt("runtime", 0).takeIf { it > 0 }
        }
        val genres = obj.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { g -> g.isNotBlank() } }
        }.orEmpty()
        val imdbId = obj.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }
            ?: obj.optString("imdb_id").takeIf { it.startsWith("tt") }
            ?: ""

        val cast = obj.optJSONObject("credits")?.optJSONArray("cast")?.let { arr ->
            (0 until minOf(arr.length(), 15)).mapNotNull { idx ->
                val c = arr.optJSONObject(idx) ?: return@mapNotNull null
                val cName = c.optString("name").trim().ifBlank { return@mapNotNull null }
                val cImg = c.optString("profile_path").takeIf { it.isNotBlank() && it != "null" }?.let { "$imgW500$it" }
                val role = c.optString("character").trim().ifBlank { null }
                ActorData(Actor(cName, cImg), roleString = role)
            }
        }.orEmpty()

        val trailerUrl = obj.optJSONObject("videos")?.optJSONArray("results")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .firstOrNull {
                    it.optString("site").equals("YouTube", ignoreCase = true) &&
                        it.optString("type").equals("Trailer", ignoreCase = true) &&
                        it.optString("key").isNotBlank()
                }
                ?.optString("key")
                ?.let { "https://www.youtube.com/watch?v=$it" }
        }

        val recommendations = obj.optJSONObject("recommendations")?.optJSONArray("results")?.let { arr ->
            (0 until minOf(arr.length(), 15)).mapNotNull { arr.optJSONObject(it)?.let { item -> toSearchResponse(item, isTv) } }
        }.orEmpty()

        return if (isTv) {
            val seasonNums = obj.optJSONArray("seasons")?.let { arr ->
                (0 until arr.length()).mapNotNull {
                    arr.optJSONObject(it)?.optInt("season_number", -1)?.takeIf { s -> s > 0 }
                }
            }?.distinct()?.sorted().orEmpty().ifEmpty { listOf(1) }

            val episodes = coroutineScope {
                seasonNums.take(16).map { sNum ->
                    async {
                        runCatching {
                            val sRaw = app.get(
                                "$tmdbBase/tv/$tmdbId/season/$sNum?api_key=$tmdbApiKey&language=en-US",
                                headers = jsonHeaders,
                                timeout = 12L
                            ).text
                            val epArr = JSONObject(sRaw).optJSONArray("episodes") ?: return@runCatching emptyList()
                            (0 until epArr.length()).mapNotNull { idx ->
                                val ep = epArr.optJSONObject(idx) ?: return@mapNotNull null
                                val epNum = ep.optInt("episode_number", idx + 1)
                                newEpisode("tv|$tmdbId|$sNum|$epNum|$imdbId") {
                                    this.name = ep.optString("name").ifBlank { "Episode $epNum" }
                                    this.season = sNum
                                    this.episode = epNum
                                    this.description = ep.optString("overview").trim().ifBlank { null }
                                    this.posterUrl = ep.optString("still_path")
                                        .takeIf { it.isNotBlank() && it != "null" }?.let { "$imgW500$it" }
                                    this.runTime = ep.optInt("runtime", 0).takeIf { it > 0 }
                                }
                            }
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.ifEmpty {
                listOf(newEpisode("tv|$tmdbId|1|1|$imdbId") { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
            }) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = genres
                this.duration = runtime
                this.actors = cast
                this.recommendations = recommendations
                this.syncData["tmdb"] = tmdbId.toString()
                rating?.let { this.score = Score.from10(it) }
                trailerUrl?.let { this.trailers.add(TrailerData(it, null, false)) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, "movie|$tmdbId|$imdbId") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = genres
                this.duration = runtime
                this.actors = cast
                this.recommendations = recommendations
                this.syncData["tmdb"] = tmdbId.toString()
                rating?.let { this.score = Score.from10(it) }
                trailerUrl?.let { this.trailers.add(TrailerData(it, null, false)) }
            }
        }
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
            else -> Regex("""/(?:movie|tv|series)/(\d+)""").find(data)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } ?: throw ErrorLoadingException("TMDB ID $name tidak ditemukan.")
        val season = if (isTv) parts[2].toIntOrNull() ?: 1 else null
        val episode = if (isTv) parts[3].toIntOrNull() ?: 1 else null
        val imdbId = when {
            isTv && parts.size >= 5 -> parts[4].takeIf { it.startsWith("tt") }
            !isTv && parts.size >= 3 -> parts[2].takeIf { it.startsWith("tt") }
            else -> null
        }

        var foundAny = false
        val seenUrls = mutableSetOf<String>()
        val seenSubs = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = { link ->
            val added = synchronized(seenUrls) { seenUrls.add(link.url) }
            if (added) {
                foundAny = true
                callback(link)
            }
        }
        val subLock = Any()
        val syncSub: (SubtitleFile) -> Unit = { sub ->
            synchronized(subLock) {
                if (seenSubs.add(sub.url)) subtitleCallback(sub)
            }
        }

        coroutineScope {
            // 1) Subtitle OpenSubtitles v3 Stremio paralel (Indonesia, English, dll.)
            val subJob = launch {
                val resolvedImdb = imdbId ?: fetchImdbId(tmdbId, isTv)
                if (!resolvedImdb.isNullOrBlank()) {
                    fetchOpenSubtitles(resolvedImdb, season, episode, syncSub)
                }
            }

            // 2) Sumber utama: Punkflix JSON API (HLS hingga 4K)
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
                    timeout = 15L
                )
                if (resp.code in 200..299 && resp.text.isNotBlank()) {
                    val root = JSONObject(resp.text)
                    val stream = root.optJSONObject("stream") ?: root
                    val hls = stream.optString("hls").takeIf { it.startsWith("http") }
                        ?: stream.optString("url").takeIf { it.contains(".m3u8") && it.startsWith("http") }
                    val resStr = when (val qRaw = stream.opt("quality") ?: root.opt("quality")) {
                        is JSONObject -> qRaw.optString("resolution")
                        is String -> qRaw
                        else -> ""
                    }
                    val quality = parseQuality(resStr)
                    if (!hls.isNullOrBlank()) {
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
                    } else {
                        val orig = stream.optString("original").takeIf { it.startsWith("http") }
                        if (!orig.isNullOrBlank() && root.optBoolean("direct_playable", false)) {
                            val type = if (orig.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            counting(
                                newExtractorLink(name, "$name Direct", orig, type = type) {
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
                    }
                    val subs: JSONArray? = root.optJSONArray("subtitles") ?: stream.optJSONArray("subtitles")
                    if (subs != null) {
                        for (i in 0 until subs.length()) {
                            val item = subs.optJSONObject(i) ?: continue
                            val subUrl = item.optString("url").ifBlank { item.optString("file") }.trim()
                            if (!subUrl.startsWith("http")) continue
                            val rawLang = item.optString("lang").ifBlank { item.optString("label") }.ifBlank { "Subtitle" }
                            syncSub(newSubtitleFile(languageName(rawLang), subUrl))
                        }
                    }
                }
            }

            // 3) Fallback paralel: embed berbasis TMDB ID dari Reelix bila Punkflix belum punya judul ini
            if (!foundAny) {
                val watchUrl = if (isTv) {
                    "$reelixFallback/watch/tv/$tmdbId?season=$season&episode=$episode"
                } else {
                    "$reelixFallback/watch/movie/$tmdbId"
                }
                val embeds = runCatching {
                    val doc = app.get(
                        watchUrl,
                        headers = mapOf("User-Agent" to userAgent, "Referer" to "$reelixFallback/"),
                        timeout = 12L
                    ).document
                    doc.select("[data-embed-url]")
                        .mapNotNull { it.attr("data-embed-url").trim().takeIf { u -> u.startsWith("http") } }
                        .distinct()
                }.getOrDefault(emptyList())
                embeds.map { src ->
                    async {
                        runCatching { loadExtractor(src, watchUrl, syncSub, counting) }
                    }
                }.awaitAll()
            }

            subJob.join()
        }

        if (!foundAny) {
            throw ErrorLoadingException("Tautan putar $name belum tersedia untuk judul ini (biasanya film bioskop/belum rilis digital).")
        }
        return true
    }

    private suspend fun fetchImdbId(tmdbId: Int, isTv: Boolean): String? {
        val type = if (isTv) "tv" else "movie"
        return runCatching {
            val raw = app.get(
                "$tmdbBase/$type/$tmdbId/external_ids?api_key=$tmdbApiKey",
                headers = jsonHeaders,
                timeout = 10L
            ).text
            JSONObject(raw).optString("imdb_id").takeIf { it.startsWith("tt") }
        }.getOrNull()
    }

    private suspend fun fetchOpenSubtitles(
        imdbId: String,
        season: Int?,
        episode: Int?,
        emitSub: (SubtitleFile) -> Unit
    ) {
        val path = if (season != null && episode != null) {
            "series/$imdbId:$season:$episode"
        } else {
            "movie/$imdbId"
        }
        runCatching {
            val raw = app.get("$opensubtitlesAddon/subtitles/$path.json", headers = jsonHeaders, timeout = 12L).text
            val arr = JSONObject(raw).optJSONArray("subtitles") ?: return
            val picked = (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                val lang = obj.optString("lang").trim().ifBlank { return@mapNotNull null }
                val subUrl = obj.optString("url").trim().ifBlank { return@mapNotNull null }
                if (!subUrl.startsWith("https://")) return@mapNotNull null
                val label = languageName(lang)
                label to subUrl
            }
                .distinctBy { it.second }
                .sortedWith(compareBy({ priority(it.first) }, { it.first }))
                .take(40)
            picked.forEach { (label, url) ->
                emitSub(newSubtitleFile(label, url))
            }
        }
    }

    private fun priority(label: String): Int = when {
        label.equals("Indonesian", ignoreCase = true) -> 0
        label.equals("Malay", ignoreCase = true) -> 1
        label.equals("English", ignoreCase = true) -> 2
        else -> 3
    }

    private fun languageName(code: String): String {
        val low = code.lowercase()
        if (low == "pob") return "Portuguese (Brazil)"
        if (low == "ind" || low == "id" || low == "indonesian" || low == "indonesia") return "Indonesian"
        if (low == "eng" || low == "en" || low == "english") return "English"
        val tag = bibliographicToTerminology[low] ?: low
        return SubtitleHelper.fromTagToEnglishLanguageName(tag) ?: code
    }

    private fun parseQuality(resStr: String): Int {
        val m = Regex("""(\d+)\s*[xX]\s*(\d+)""").find(resStr)
        val w = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val h = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: resStr.filter { it.isDigit() }.toIntOrNull() ?: 0
        return when {
            w >= 3800 || h >= 2160 -> Qualities.P2160.value
            w >= 2500 || h >= 1440 -> Qualities.P1440.value
            w >= 1900 || h >= 1080 -> Qualities.P1080.value
            w >= 1260 || h >= 720 -> Qualities.P720.value
            w >= 840 || h >= 480 -> Qualities.P480.value
            w >= 600 || h >= 360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }
}
