package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// GarasiFilm21 (tv10.gf21.fun, tema DooPlay child gf21).
// Embed AJAX doo_player_ajax: Vidrift/TMDB (punkflix), Abyss/HydraX, Byse (AES-GCM), Uqload, & lainnya.
class GarasiFilm21 : MainAPI() {
    override var mainUrl = "https://tv10.gf21.fun"
    override var name = "GarasiFilm21"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val headers
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    override val mainPage = mainPageOf(
        "movies/" to "Film Terbaru",
        "tvshows/" to "Series Terbaru",
        "genre/action/" to "Action",
        "genre/drama/" to "Drama",
        "genre/horror/" to "Horror",
        "genre/comedy/" to "Comedy",
        "genre/thriller/" to "Thriller",
        "genre/romance/" to "Romance",
        "genre/adventure/" to "Adventure",
        "genre/crime/" to "Crime",
        "genre/science-fiction/" to "Sci-Fi",
        "genre/fantasy/" to "Fantasy"
    )

    private fun pageUrl(data: String, page: Int): String =
        if (page <= 1) "$mainUrl/$data" else "$mainUrl/${data}page/$page/"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers, timeout = 20L).document
        val items = doc.select("article.item").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$q", headers = headers, timeout = 20L).document
        return doc.select("article.item, .result-item").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun Element.imageUrl(): String? {
        val candidates = listOf(attr("data-src"), attr("data-lazy-src"), attr("data-original"), attr("src"))
        val picked = candidates.firstOrNull {
            it.isNotBlank() && !it.lowercase().startsWith("data:") && !it.lowercase().contains("blank.gif")
        } ?: return null
        return fixUrlNull(picked)
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun toSearchResponse(el: Element): SearchResponse? {
        val linkEl = el.selectFirst("a[href*='/movies/'], a[href*='/tvshows/'], a[href*='/episodes/']") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        if (href.contains("/feed/", ignoreCase = true)) return null
        val host = mainUrl.substringAfter("://").substringBefore("/")
        if (!href.contains(host, ignoreCase = true) && !href.contains("gf21", ignoreCase = true)) return null

        val rawTitle = el.selectFirst(".gf21-title a, .title a, .data h3 a, h3 a, h2 a")?.text()?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = el.selectFirst(".poster img, .image img, img")?.imageUrl()
        val year = Regex("""\b((?:19|20)\d{2})\b""").find(
            el.selectFirst(".gf21-year, .year, .data span")?.text().orEmpty() + " " + rawTitle
        )?.groupValues?.getOrNull(1)?.toIntOrNull()
        val score = el.selectFirst(".rating, .gf21-rating")?.text()
            ?.let { Regex("""([0-9]+(?:\.[0-9]+)?)""").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull() }
        val isSeries = href.contains("/tvshows/") || href.contains("/episodes/") || el.hasClass("tvshows")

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
        val doc = app.get(url, headers = headers, timeout = 20L).document
        val rawTitle = doc.selectFirst(".hero-logo-img[alt]")?.attr("alt")?.trim()?.ifBlank { null }
            ?: doc.selectFirst(".data h1, h1.entry-title, h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.title().substringBefore(" – ").substringBefore(" - ").substringBefore(" | ").trim().ifBlank { null }
            ?: name
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst(".mini-poster-box img, .poster img")?.imageUrl()
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.trim()?.let { fixUrlNull(it) }
        val backdrop = doc.selectFirst("#hero-info-dynamic")?.attr("data-src")?.trim()?.let { fixUrlNull(it) }
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.trim()?.let { fixUrlNull(it) }
                ?.takeIf { it != poster }
        val plot = doc.selectFirst(".synopsis-content, .wp-content p, [itemprop='description'] p, meta[property='og:description']")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            ?.trim()?.ifBlank { null }
        val releaseLine = doc.select(".tag-meta-line").firstOrNull { it.text().contains("Release", ignoreCase = true) }?.text()
        val year = doc.select(".gfm-meta-item").firstNotNullOfOrNull {
            Regex("""^((?:19|20)\d{2})$""").find(it.text().trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
            ?: releaseLine?.let { Regex("""\b((?:19|20)\d{2})\b""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: doc.selectFirst(".data .date, span[itemprop='dateCreated']")?.text()
                ?.let { Regex("""\b((?:19|20)\d{2})\b""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: Regex("""\b((?:19|20)\d{2})\b""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val score = doc.selectFirst(".gfm-score-num, .dt_rating_vgs, [itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()
        val duration = doc.select(".gfm-meta-item").firstNotNullOfOrNull { el ->
            val t = el.text().trim()
            val hm = Regex("""(\d+)\s*[jh]\s*(\d+)\s*m""", RegexOption.IGNORE_CASE).find(t)
            if (hm != null) hm.groupValues[1].toInt() * 60 + hm.groupValues[2].toInt()
            else Regex("""^(\d+)\s*m(?:in)?$""", RegexOption.IGNORE_CASE).find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } ?: doc.selectFirst(".runtime, span[itemprop='duration']")?.text()
            ?.let { Regex("""(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        val tags = doc.selectFirst(".gfm-genre")?.text()?.split("/")
            ?.map { it.trim() }?.filter { it.isNotBlank() }?.distinct().orEmpty()
            .ifEmpty { doc.select(".sgeneros a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct() }
        val actors = doc.select(".persons .person .name a, .person [itemprop='name']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val trailer = doc.select("iframe[src*='youtube.com/embed/'], a[href*='youtube.com/watch']")
            .firstNotNullOfOrNull { el ->
                val src = el.attr("src").ifBlank { el.attr("href") }
                Regex("""(?:youtube\.com/(?:watch\?v=|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})""")
                    .find(src)?.groupValues?.getOrNull(1)
            }?.let { "https://www.youtube.com/watch?v=$it" }

        val recommendations = doc.select("#single_relacionados article, .owl-carousel article, article.item")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            .take(20)

        val gf21Episodes = doc.select(".gf21-season-content").flatMap { container ->
            val seasonNum = Regex("""season-grid-(\d+)""").find(container.id())
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            container.select("a.gf21-ep-item[href]").mapNotNull { a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                val epNum = a.selectFirst(".ep-num")?.text()?.trim()?.toIntOrNull()
                    ?: Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val epTitle = a.selectFirst(".ep-title")?.text()?.trim()?.ifBlank { null }
                    ?: a.attr("data-tip").trim().ifBlank { null }
                    ?: "Episode ${epNum ?: ""}".trim()
                newEpisode(epUrl) {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                }
            }
        }
        val dooEpisodes = if (gf21Episodes.isNotEmpty()) emptyList() else {
            doc.select("#seasons .se-c").flatMap { sec ->
                val seasonNum = sec.selectFirst(".se-t")?.text()?.trim()?.toIntOrNull() ?: 1
                sec.select("ul.episodios li").mapNotNull { li ->
                    val a = li.selectFirst(".episodiotitle a[href]") ?: return@mapNotNull null
                    val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                    val epNum = li.selectFirst(".numerando")?.text()?.substringAfter("-")?.trim()?.toIntOrNull()
                    newEpisode(epUrl) {
                        this.name = a.text().trim().ifBlank { "Episode ${epNum ?: ""}".trim() }
                        this.season = seasonNum
                        this.episode = epNum
                    }
                }
            }
        }
        val episodes = (gf21Episodes + dooEpisodes)
            .distinctBy { it.data }
            .sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
        val isSeries = url.contains("/tvshows/") || episodes.isNotEmpty()
        val tmdbHints = doc.select(".extra a[href*='/country/'], .custom_fields a[href*='/network/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }

        val response = if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.ifEmpty {
                listOf(newEpisode(url) { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
            }) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = tmdbHints)
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = headers, timeout = 20L).document
        val opts = doc.select("[data-post][data-nume][data-type]")
            .mapNotNull { el ->
                val post = el.attr("data-post").trim()
                val nume = el.attr("data-nume").trim()
                val type = el.attr("data-type").trim()
                if (post.isBlank() || nume.isBlank() || type.isBlank() || nume.equals("trailer", true)) null
                else Triple(post, nume, type)
            }.distinct()

        val embeds = mutableListOf<String>()
        doc.select("iframe[src], iframe[data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.isNotBlank() && !src.contains("youtube.com", true) && !src.contains("youtu.be", true)) {
                fixUrlNull(src)?.let { embeds.add(it) }
            }
        }

        val fetchedEmbeds = coroutineScope {
            opts.map { (post, nume, type) ->
                async {
                    runCatching {
                        val raw = app.post(
                            "$mainUrl/wp-admin/admin-ajax.php",
                            headers = headers + mapOf("Referer" to data, "X-Requested-With" to "XMLHttpRequest"),
                            data = mapOf("action" to "doo_player_ajax", "post" to post, "nume" to nume, "type" to type),
                            timeout = 12L
                        ).text
                        val obj = JSONObject(raw)
                        obj.optString("embed_url").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        embeds.addAll(fetchedEmbeds)

        val uniqueEmbeds = embeds.distinct()
        if (uniqueEmbeds.isEmpty()) {
            throw ErrorLoadingException("Tidak ada pemutar di halaman $name ini.")
        }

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

        coroutineScope {
            uniqueEmbeds.map { src ->
                async {
                    runCatching {
                        when {
                            src.contains("vidrift.net", true) -> {
                                val ok = extractVidriftPunkflix(src, safeSub, counting)
                                if (!ok) loadExtractor(src, data, safeSub, counting)
                            }
                            src.contains("abyssplayer", true) || src.contains("hydrax", true) ||
                                src.contains("abyss.to", true) || src.contains("playhydrax", true) ->
                                extractAbyss(src, data, safeSub, counting)
                            src.contains("byse", true) ->
                                extractByse(src, counting)
                            else -> {
                                val before = synchronized(seenUrls) { seenUrls.size }
                                loadExtractor(src, data, safeSub, counting)
                                val after = synchronized(seenUrls) { seenUrls.size }
                                if (after == before) extractPackedMedia(src, data, counting)
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        if (!foundAny) {
            throw ErrorLoadingException("Tautan putar $name gagal diambil dari pemutar.")
        }
        return true
    }

    private suspend fun extractVidriftPunkflix(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val mMovie = Regex("""/embed/movie/(\d+)""").find(embedUrl)
        val mTv = Regex("""/embed/tv/(\d+)/(\d+)/(\d+)""").find(embedUrl)
        val apiUrl = when {
            mTv != null -> "https://punkflix.net/tv/${mTv.groupValues[1]}/${mTv.groupValues[2]}/${mTv.groupValues[3]}.json"
            mMovie != null -> "https://punkflix.net/movie/${mMovie.groupValues[1]}.json"
            else -> return false
        }
        val resp = runCatching {
            app.get(
                apiUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "https://player.cinezo.live/",
                    "Origin" to "https://player.cinezo.live",
                    "Accept" to "application/json"
                ),
                timeout = 12L
            )
        }.getOrNull() ?: return false
        if (resp.code !in 200..299 || resp.text.isBlank()) return false
        val root = runCatching { JSONObject(resp.text) }.getOrNull() ?: return false
        val stream = root.optJSONObject("stream") ?: root
        val hls = stream.optString("hls").ifBlank { null }
            ?: stream.optString("url").takeIf { it.contains(".m3u8") }
            ?: return false
        if (!hls.startsWith("http")) return false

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
        callback(
            newExtractorLink("Vidrift", "Vidrift HLS", hls, type = ExtractorLinkType.M3U8) {
                this.referer = "https://player.cinezo.live/"
                this.headers = mapOf(
                    "User-Agent" to userAgent,
                    "Origin" to "https://player.cinezo.live",
                    "Referer" to "https://player.cinezo.live/"
                )
                this.quality = quality
            }
        )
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
                subtitleCallback(newSubtitleFile(label, subUrl))
            }
        }
        return true
    }

    private fun base64UrlDecode(input: String): ByteArray {
        val padded = input.replace('-', '+').replace('_', '/')
        val padLen = (4 - padded.length % 4) % 4
        return Base64.decode(padded + "=".repeat(padLen), Base64.DEFAULT)
    }

    private suspend fun extractByse(embedUrl: String, callback: (ExtractorLink) -> Unit): Boolean {
        return try {
            val domain = Regex("""https?://([^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
            val code = Regex("""/e/([a-zA-Z0-9_-]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
            val reqHdr = mapOf(
                "Referer" to embedUrl,
                "Origin" to "https://$domain",
                "User-Agent" to userAgent,
                "Accept" to "application/json, text/plain, */*"
            )
            var json: JSONObject? = null
            for (apiUrl in listOf(
                "https://$domain/api/videos/$code/",
                "https://$domain/api/videos/$code",
                "https://$domain/api/videos/$code/playback"
            )) {
                val resp = runCatching { app.get(apiUrl, headers = reqHdr, timeout = 12L).text.trim() }.getOrNull().orEmpty()
                val parsed = runCatching { JSONObject(resp) }.getOrNull()
                if (parsed?.optJSONObject("playback") != null) { json = parsed; break }
            }
            val playback = json?.optJSONObject("playback") ?: return false
            val ivStr = playback.optString("iv").ifBlank { return false }
            val payloadStr = playback.optString("payload").ifBlank { return false }
            val version = playback.optString("version").toIntOrNull() ?: 1
            val keyParts = playback.optJSONArray("key_parts") ?: return false
            if (keyParts.length() < 30) return false
            val idx1 = version
            val idx2 = 31 - version
            if (idx1 !in 1..keyParts.length() || idx2 !in 1..keyParts.length()) return false
            val keyBytes = base64UrlDecode(keyParts.getString(idx1 - 1)) + base64UrlDecode(keyParts.getString(idx2 - 1))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, base64UrlDecode(ivStr)))
            val sources = JSONObject(String(cipher.doFinal(base64UrlDecode(payloadStr)), Charsets.UTF_8))
                .optJSONArray("sources") ?: return false
            val streamHeaders = mapOf(
                "Referer" to "https://$domain/",
                "Origin" to "https://$domain",
                "User-Agent" to userAgent,
                "Accept" to "*/*"
            )
            var any = false
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val m3u8Url = src.optString("url").ifBlank { null } ?: continue
                val label = src.optString("label", "1080p")
                val quality = when {
                    label.contains("1080") -> Qualities.P1080.value
                    label.contains("720") -> Qualities.P720.value
                    label.contains("480") -> Qualities.P480.value
                    label.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                emitM3u8Safely("Byse", "Byse $label", m3u8Url, "https://$domain/", streamHeaders, quality, callback)
                any = true
            }
            any
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val json = org.json.JSONObject(String(rawBytes, Charsets.ISO_8859_1))
            val userId = json.optString("user_id")
            val slug = json.optString("slug")
            val md5Id = json.optString("md5_id")
            val mediaStr = json.optString("media")
            if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaStr.isBlank()) return null

            val md5 = java.security.MessageDigest.getInstance("MD5").digest("$userId:$slug:$md5Id".toByteArray(Charsets.UTF_8))
            val keyBytes = md5.joinToString("") { "%02x".format(it) }.toByteArray(Charsets.UTF_8)
            val ivBytes = keyBytes.copyOfRange(0, 16)
            val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val ivSpec = javax.crypto.spec.IvParameterSpec(ivBytes)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val mediaObj = org.json.JSONObject(String(cipher.doFinal(ByteArray(mediaStr.length) { mediaStr[it].code.toByte() }), Charsets.UTF_8))
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = org.json.JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) newSources.put(src)
            }
            if (newSources.length() == 0) return null
            mp4.put("sources", newSources)
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, ivSpec)
            val reEnc = cipher.doFinal(mediaObj.toString().toByteArray(Charsets.UTF_8))
            val bin = StringBuilder(reEnc.size)
            for (b in reEnc) bin.append((b.toInt() and 0xFF).toChar())
            json.put("media", bin.toString())
            android.util.Base64.encodeToString(json.toString().toByteArray(Charsets.ISO_8859_1), android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun extractAbyss(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val vSlug = Regex("""playhydrax\.com/\?v=([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(embedUrl)?.groupValues?.getOrNull(1)
            val normEmbed = if (!vSlug.isNullOrBlank()) "https://player.abyssplayer.com/$vSlug"
            else embedUrl.replace("playhydrax.com", "player.abyssplayer.com", ignoreCase = true)
            val page = app.get(normEmbed, headers = headers + mapOf("Referer" to refererUrl), timeout = 12L).text
            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(page)?.groupValues?.getOrNull(1) ?: return false
            runCatching {
                val json = JSONObject(String(Base64.decode(enc, Base64.DEFAULT), Charsets.ISO_8859_1))
                val md5Id = json.optString("md5_id")
                val subs = json.optJSONObject("config")?.optJSONArray("subtitles")
                if (md5Id.isNotBlank() && subs != null) {
                    for (i in 0 until subs.length()) {
                        val sub = subs.optJSONObject(i) ?: continue
                        val slug = sub.optString("slug")
                        if (slug.isBlank()) continue
                        val ext = sub.optString("type", "srt").ifBlank { "srt" }
                        val lang = when (sub.optString("lang", "id").lowercase()) {
                            "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                            "en", "eng", "english" -> "English"
                            else -> sub.optString("lang", "id")
                        }
                        subtitleCallback(newSubtitleFile(lang, "https://cdn.iamcdn.net/subtitle/$md5Id/$slug.$ext"))
                    }
                }
            }
            val decHdr = mapOf(
                "User-Agent" to userAgent, "Accept" to "*/*", "Content-Type" to "application/json",
                "Origin" to "https://playhydrax.com", "Referer" to "https://playhydrax.com/"
            )
            val decRes = runCatching {
                app.post("https://enc-dec.app/api/dec-abyss", headers = decHdr, json = JsonAsString(JSONObject().put("text", enc).toString()), timeout = 10L).text
            }.getOrNull().orEmpty()
            val decJson0 = runCatching { JSONObject(decRes) }.getOrNull() ?: return false
            var resultObj = decJson0.optJSONObject("result")
            if (resultObj == null || decJson0.optInt("status") != 200) {
                val san = sanitizeAbyssPayload(enc) ?: return false
                val decRes2 = runCatching {
                    app.post("https://enc-dec.app/api/dec-abyss", headers = decHdr, json = JsonAsString(JSONObject().put("text", san).toString()), timeout = 10L).text
                }.getOrNull().orEmpty()
                resultObj = runCatching { JSONObject(decRes2).optJSONObject("result") }.getOrNull()
            }
            val sources = resultObj?.optJSONArray("sources") ?: return false
            val embedOrigin = runCatching { URI(normEmbed).let { "${it.scheme}://${it.host}/" } }.getOrDefault("https://abyssplayer.com/")
            var any = false
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                if (!s.optBoolean("status", true)) continue
                val srcUrl = s.optString("url")
                if (!srcUrl.startsWith("http")) continue
                val type = s.optString("type")
                val q = when {
                    type.contains("2160") -> Qualities.P2160.value
                    type.contains("1440") -> Qualities.P1440.value
                    type.contains("1080") -> Qualities.P1080.value
                    type.contains("720") -> Qualities.P720.value
                    type.contains("480") -> Qualities.P480.value
                    type.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                any = true
                callback(
                    newExtractorLink("HydraX", "HydraX $type", srcUrl, type = ExtractorLinkType.VIDEO) {
                        this.quality = q
                        this.referer = embedOrigin
                        this.headers = mapOf("Referer" to embedOrigin, "User-Agent" to userAgent, "Accept" to "*/*")
                    }
                )
            }
            any
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun emitM3u8Safely(
        sourceName: String,
        label: String,
        url: String,
        referer: String,
        reqHeaders: Map<String, String>,
        fallbackQuality: Int,
        callback: (ExtractorLink) -> Unit
    ) {
        val text = runCatching { app.get(url, headers = reqHeaders, timeout = 6L).text }.getOrNull().orEmpty()
        if (text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)) {
            val maxRes = Regex("""RESOLUTION=\d+x(\d+)""").findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            val q = when {
                maxRes >= 2160 -> Qualities.P2160.value
                maxRes >= 1440 -> Qualities.P1440.value
                maxRes >= 1080 -> Qualities.P1080.value
                maxRes >= 720 -> Qualities.P720.value
                maxRes >= 480 -> Qualities.P480.value
                maxRes >= 360 -> Qualities.P360.value
                else -> fallbackQuality
            }
            callback(newExtractorLink(sourceName, label, url, type = ExtractorLinkType.M3U8) {
                this.quality = q; this.referer = referer; this.headers = reqHeaders
            })
        } else {
            val links = runCatching {
                M3u8Helper.generateM3u8(sourceName, url, referer = referer, headers = reqHeaders)
                    .filterNot { it.url.contains("iframes-", ignoreCase = true) }
            }.getOrDefault(emptyList())
            if (links.isNotEmpty()) links.forEach(callback)
            else callback(newExtractorLink(sourceName, label, url, type = ExtractorLinkType.M3U8) {
                this.quality = fallbackQuality; this.referer = referer; this.headers = reqHeaders
            })
        }
    }

    private suspend fun extractPackedMedia(embedUrl: String, refererUrl: String, callback: (ExtractorLink) -> Unit) {
        val html = runCatching { app.get(embedUrl, headers = headers + mapOf("Referer" to refererUrl), timeout = 12L).text }.getOrNull() ?: return
        val combined = buildString {
            append(html)
            Regex("""eval\(function\(p,a,c,k,e,[dr]\)\{[\s\S]*?\.split\('\|'\)(?:,0,\{\})?\)\)""")
                .findAll(html).forEach { m -> unpackPacker(m.value)?.let { append('\n').append(it) } }
        }.replace("\\/", "/")
        val origin = runCatching { URI(embedUrl).let { "${it.scheme}://${it.host}" } }.getOrDefault(embedUrl)
        val urls = Regex("""https?://[^"'\\\s<>]+?(?:\.m3u8|\.mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
            .findAll(combined).map { it.value }
            .filterNot { it.contains("test-videos.co.uk", true) || it.contains("bigbuckbunny", true) || it.contains("iframes-", true) }
            .distinct().take(4).toList()
        val reqHdr = buildMap {
            put("Referer", "$origin/")
            if (!origin.contains("morencius", true)) put("Origin", origin)
            put("User-Agent", userAgent); put("Accept", "*/*")
        }
        for (url in urls) {
            if (url.contains(".m3u8", true)) {
                emitM3u8Safely(name, name, url, "$origin/", reqHdr, Qualities.Unknown.value, callback)
            } else {
                callback(newExtractorLink(name, name, url, type = ExtractorLinkType.VIDEO) {
                    this.quality = Qualities.Unknown.value; this.referer = "$origin/"; this.headers = reqHdr
                })
            }
        }
    }

    private fun unpackPacker(packed: String): String? {
        val match = Regex("""\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL).find(packed) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val symtab = match.groupValues[4].split('|')
        if (radix < 2 || radix > 62) return null
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun parseToken(token: String): Int {
            var num = 0
            for (ch in token) {
                val idx = alphabet.indexOf(ch)
                if (idx < 0 || idx >= radix) return -1
                num = num * radix + idx
            }
            return num
        }
        return Regex("""\b\w+\b""").replace(payload) { mr ->
            val idx = parseToken(mr.value)
            if (idx in symtab.indices && symtab[idx].isNotEmpty()) symtab[idx] else mr.value
        }
    }
}
