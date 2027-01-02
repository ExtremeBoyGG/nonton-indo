package com.indo

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

// DrakorID To (drakorid.to) — drama Korea, China, Jepang, Thailand, dan film Asia.
// Katalog SSR memakai /list/<page>, /kategori/<slug>/<page>, dan /cari.html?q=<query>
// dengan kartu article.movie-list-card. Pemutaran menggunakan sesi akun pengguna sendiri
// yang login lewat Pengaturan Plugin (⚙ -> DrakorIDToAuth) melalui halaman resmi situs;
// plugin mencoba watch-max, watch-fast, lalu watch-lite dan men-decode player/bunny*.php?v=.
class DrakorIDTo : MainAPI() {
    override var mainUrl = "https://drakorid.to"
    override var name = "DrakorID"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val defaultUserAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private val cfKiller = CloudflareKiller()

    private fun activeUserAgent(): String {
        val ctx = CommonActivity.activity
        return DrakorIDToAuth.sessionUserAgent(ctx) ?: defaultUserAgent
    }

    private fun requestHeaders(referer: String = "$mainUrl/", withCookie: Boolean = true): Map<String, String> {
        val base = mutableMapOf(
            "User-Agent" to activeUserAgent(),
            "Accept" to "*/*",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to referer
        )
        if (withCookie) {
            DrakorIDToAuth.sessionCookie(CommonActivity.activity)?.let { base["Cookie"] = it }
        }
        return base
    }

    private fun sessionCookies(): Map<String, String> =
        DrakorIDToAuth.sessionCookieMap(CommonActivity.activity)

    private fun isChallengeHtml(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("just a moment") ||
            lower.contains("challenges.cloudflare.com") ||
            lower.contains("cf-chl") ||
            lower.contains("attention required")
    }

    private suspend fun fetchText(url: String, referer: String = "$mainUrl/"): Pair<Int, String> {
        val hdrs = requestHeaders(referer, withCookie = true)
        var lastError: Exception? = null
        repeat(2) {
            try {
                val res = app.get(url, headers = hdrs, timeout = 20L)
                if (!isChallengeHtml(res.text)) {
                    if (res.code in 200..399) {
                        DrakorIDToAuth.mergeSessionCookies(CommonActivity.activity, res.cookies)
                    }
                    return res.code to res.text
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        val solved = runCatching {
            app.get(url, headers = hdrs, interceptor = cfKiller, timeout = 30L)
        }.getOrNull()
        if (solved != null && !isChallengeHtml(solved.text)) {
            if (solved.code in 200..399) {
                DrakorIDToAuth.mergeSessionCookies(CommonActivity.activity, solved.cookies)
            }
            return solved.code to solved.text
        }
        throw ErrorLoadingException(
            "$name tidak menjawab stabil" + (lastError?.message?.let { ": $it" } ?: "")
        )
    }

    private suspend fun fetchDoc(url: String, referer: String = "$mainUrl/"): Document =
        Jsoup.parse(fetchText(url, referer).second, url)

    override val mainPage = mainPageOf(
        "list/" to "Update Terbaru",
        "kategori/drama-korea/" to "Drama Korea",
        "kategori/film-korea/" to "Film Korea",
        "kategori/drama-china/" to "Drama China",
        "kategori/drama-jepang/" to "Drama Jepang",
        "kategori/drama-thailand/" to "Drama Thailand",
        "kategori/variety-show/" to "Variety Show",
        "kategori/romance/" to "Romance",
        "kategori/action/" to "Action",
        "kategori/comedy/" to "Comedy",
        "kategori/thriller/" to "Thriller",
        "kategori/fantasy/" to "Fantasy",
        "kategori/horror/" to "Horror",
        "kategori/adventure/" to "Adventure"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}$page"
        val doc = fetchDoc(url)
        val items = doc.select("article.movie-list-card")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException("Katalog $name kosong dari server. Coba lagi sebentar lagi.")
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/cari.html?q=$q")
        return doc.select("article.movie-list-card")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""^(?:Nonton\s+)?(?:Drama|Film)\s+(?:Korea|China|Jepang|Thailand)?\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*-\s*Drakor\.id.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    private fun yearOf(raw: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").findAll(raw).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun toSearchResponse(card: Element): SearchResponse? {
        val linkEl = card.selectFirst("a.movie-list-card__media, a[href*='/nonton/']") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val img = card.selectFirst("img")
        val titleEl = card.selectFirst(".movie-list-card__title")
        val rawTitle = titleEl?.attr("data-original-title")?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: titleEl?.text()?.trim()?.ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        val poster = img?.attr("data-src")?.ifBlank { null }
            ?: img?.attr("src")?.ifBlank { null }
        val year = yearOf(rawTitle)
        return newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
            this.posterUrl = poster?.let { fixUrlNull(it) }
            this.year = year
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url)
        val html = doc.outerHtml()
        val slug = Regex("""var\s+link\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
            ?: url.trimEnd('/').substringAfterLast("/")
        val mTipe = Regex("""var\s+mTipe\s*=\s*(\d+)""").find(html)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 2

        val rawTitle = doc.selectFirst(".komentar-sheet-subtitle")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("title")?.text()?.trim()?.ifBlank { null }
            ?: slug
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("img.poster-img")?.attr("src")?.let { fixUrlNull(it) }
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
            ?.replace(Regex("""^Link Nonton .*? Subtitle Indonesia,\s*""", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("""\s*Download .*?$""", RegexOption.IGNORE_CASE), "")
            ?.ifBlank { null }
        val year = yearOf(rawTitle)
        val season = Regex("""(?:\bseason\s*|\bs)(\d{1,2})\b""", RegexOption.IGNORE_CASE)
            .find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

        val epNumbers = doc.select("button[data-episode]")
            .mapNotNull { it.attr("data-episode").trim().toIntOrNull() }
            .filter { it > 0 }
            .distinct()
            .sorted()

        val recommendations = doc.select("article.movie-list-card, a.right-rail-popular-card[href*='/nonton/']")
            .mapNotNull { el ->
                if (el.tagName() == "article") {
                    toSearchResponse(el)
                } else {
                    val href = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                    val rTitle = el.attr("title").trim().ifBlank { null } ?: return@mapNotNull null
                    val img = el.selectFirst("img")?.attr("src")?.let { fixUrlNull(it) }
                    newTvSeriesSearchResponse(cleanTitle(rTitle), href, TvType.AsianDrama) {
                        this.posterUrl = img
                        this.year = yearOf(rTitle)
                    }
                }
            }
            .distinctBy { it.url }
            .filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            .take(12)

        val isSeries = mTipe == 2 || epNumbers.size > 1
        val metaText = listOfNotNull(
            rawTitle,
            doc.selectFirst("meta[name='description']")?.attr("content"),
            doc.selectFirst("meta[property='og:description']")?.attr("content"),
            doc.selectFirst("meta[name='keywords']")?.attr("content")
        ).joinToString(" ")
        val explicitHints = listOfNotNull(
            if (metaText.contains("Korea", true) || metaText.contains("Drakor", true)) "South Korea" else null,
            if (metaText.contains("China", true) || metaText.contains("Tiongkok", true) || metaText.contains("Mandarin", true)) "China" else null,
            if (metaText.contains("Jepang", true) || metaText.contains("Japan", true)) "Japan" else null,
            if (metaText.contains("Thailand", true) || metaText.contains("Thai", true)) "Thailand" else null,
            if (metaText.contains("Taiwan", true)) "Taiwan" else null,
            if (metaText.contains("Hong Kong", true)) "Hong Kong" else null,
            if (metaText.contains("Filipina", true) || metaText.contains("Philippines", true)) "Philippines" else null
        )
        // Situs drakorid.to adalah situs drama Korea utama: bila tidak
        // ada negara lain yang disebutkan, beri default "South Korea"
        // supaya judul kembar (mis. Tunnel KR 2017 vs Tunnel ID 2019) tepat.
        val hints = explicitHints.ifEmpty { listOf("South Korea") }

        val response = if (isSeries) {
            val numbers = epNumbers.ifEmpty { listOf(1) }
            val episodes = numbers.map { ep ->
                newEpisode("$mainUrl/nonton/$slug/?ep=$ep") {
                    this.name = "Episode $ep"
                    this.season = season
                    this.episode = ep
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, "$mainUrl/nonton/$slug/?ep=1") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries, hints = hints)
        return response
    }

    private fun qualityFromUrl(url: String): Int = when {
        url.contains("/2160p/", true) || url.contains("2160p", true) -> Qualities.P2160.value
        url.contains("/1440p/", true) || url.contains("1440p", true) -> Qualities.P1440.value
        url.contains("/1080p/", true) || url.contains("1080p", true) -> Qualities.P1080.value
        url.contains("/720p/", true) || url.contains("720p", true) -> Qualities.P720.value
        url.contains("/480p/", true) || url.contains("480p", true) -> Qualities.P480.value
        url.contains("/360p/", true) || url.contains("360p", true) -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun qualityValueOf(num: Int): Int = when {
        num >= 2160 -> Qualities.P2160.value
        num >= 1440 -> Qualities.P1440.value
        num >= 1080 -> Qualities.P1080.value
        num >= 720 -> Qualities.P720.value
        num >= 480 -> Qualities.P480.value
        num >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun decodeBase64Safe(raw: String): String? {
        val unesc = raw.replace("&amp;", "&").trim()
        val maybeDecoded = if (unesc.contains("%")) {
            runCatching { URLDecoder.decode(unesc.replace("+", "%2B"), "UTF-8") }.getOrDefault(unesc)
        } else {
            unesc
        }
        val clean = maybeDecoded.replace(" ", "+").trim()
        return runCatching {
            String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8).trim()
        }.getOrNull() ?: runCatching {
            String(Base64.decode(clean, Base64.URL_SAFE or Base64.NO_PADDING), Charsets.UTF_8).trim()
        }.getOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // CloudStream memanggil fixUrl() pada data episode/movie, jadi format
        // lama "$slug|$ep" bisa berubah menjadi "https://drakorid.to/$slug|$ep".
        // Tangani format URL baru (?ep=N) maupun format lama (|N).
        val epFromQuery = Regex("""[?&]ep=(\d+)""").find(data)?.groupValues?.getOrNull(1)
        val slug: String
        val ep: String
        if (data.contains("|")) {
            slug = data.substringBefore("|").trim().trimEnd('/').substringAfterLast("/")
            ep = data.substringAfter("|").trim().ifBlank { "1" }
        } else {
            slug = data.substringBefore("?").substringBefore("#").trimEnd('/').substringAfterLast("/")
            ep = epFromQuery?.ifBlank { "1" } ?: "1"
        }
        val referer = "$mainUrl/nonton/$slug/"
        val linkHeaders = requestHeaders("$mainUrl/", withCookie = false) + ("Origin" to mainUrl)

        var foundAny = false
        var lastAlert = ""
        var lastDiag = ""
        val seenUrls = mutableSetOf<String>()
        val collected = mutableListOf<ExtractorLink>()
        val addLink: (ExtractorLink) -> Unit = { link ->
            if (seenUrls.add(link.url)) {
                foundAny = true
                collected.add(link)
            }
        }
        val hasCookie = sessionCookies().isNotEmpty()

        // Coba mode kualitas tertinggi dulu sesuai hak akun pengguna:
        // watch-max (HD/FHD), watch-fast (MP4 BunnyCDN), watch-lite (HLS).
        for (mode in listOf("max", "fast", "lite")) {
            val watchUrl = "$mainUrl/watch-$mode/$slug/$ep"
            val (code, html) = runCatching { fetchText(watchUrl, referer) }.getOrNull() ?: continue
            val doc = Jsoup.parse(html, watchUrl)
            val modeLabel = mode.uppercase()

            val alertText = doc.selectFirst(".alert-danger, .alert-warning")?.text()?.trim().orEmpty()
            if (alertText.isNotBlank()) lastAlert = alertText

            // 1) Parsing per tab-pane (#s1080p, #s720p, #s480p, #s360p) agar
            //    kualitas akurat meski URL memakai /files/ tanpa angka resolusi.
            val panes = doc.select("div.tab-pane[id^='s']")
            for (pane in panes) {
                val qNum = Regex("""^s(\d+)p$""", RegexOption.IGNORE_CASE)
                    .find(pane.id())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""Kualitas\s+(\d+)p""", RegexOption.IGNORE_CASE)
                        .find(pane.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 0
                val paneHtml = pane.outerHtml()
                val vParams = Regex("""player/bunny[^"'<>]*?(?:\?|&amp;|&)v=([A-Za-z0-9+/=_\-%]+)""")
                    .findAll(paneHtml).map { it.groupValues[1] }.distinct().toList()
                for (rawV in vParams) {
                    val decoded = decodeBase64Safe(rawV) ?: continue
                    if (!decoded.startsWith("http")) continue
                    val q = if (qNum > 0) qualityValueOf(qNum) else qualityFromUrl(decoded)
                    val qTag = if (q != Qualities.Unknown.value) " ${q}p" else ""
                    if (decoded.contains(".m3u8", true)) {
                        emitM3u8Safely("$name $modeLabel$qTag", decoded, "$mainUrl/", linkHeaders, q, addLink)
                    } else {
                        addLink(
                            newExtractorLink("$name $modeLabel", "$name $modeLabel$qTag", decoded, type = ExtractorLinkType.VIDEO) {
                                this.quality = q
                                this.referer = "$mainUrl/"
                                this.headers = linkHeaders
                            }
                        )
                    }
                }
            }

            // 2) Parsing langsung seluruh raw HTML untuk player/bunny*.php?v=
            //    (jaga-jaga bila struktur tab-pane berubah).
            val allV = Regex("""player/bunny[^"'<>]*?(?:\?|&amp;|&)v=([A-Za-z0-9+/=_\-%]+)""")
                .findAll(html).map { it.groupValues[1] }.distinct().toList()
            for (rawV in allV) {
                val decoded = decodeBase64Safe(rawV) ?: continue
                if (!decoded.startsWith("http") || decoded in seenUrls) continue
                val q = qualityFromUrl(decoded)
                val qTag = if (q != Qualities.Unknown.value) " ${q}p" else ""
                if (decoded.contains(".m3u8", true)) {
                    emitM3u8Safely("$name $modeLabel$qTag", decoded, "$mainUrl/", linkHeaders, q, addLink)
                } else {
                    addLink(
                        newExtractorLink("$name $modeLabel", "$name $modeLabel$qTag", decoded, type = ExtractorLinkType.VIDEO) {
                            this.quality = q
                            this.referer = "$mainUrl/"
                            this.headers = linkHeaders
                        }
                    )
                }
            }

            // 3) Cadangan: iframe / video / direct media URLs di halaman watch-*.
            doc.select("iframe[src], video source[src]").forEach { el ->
                val src = el.attr("src").trim()
                if (src.isBlank() || src.contains("youtube.com") || src.contains("youtu.be")) return@forEach
                val full = fixUrlNull(src) ?: return@forEach
                runCatching {
                    when {
                        full.contains("/player/") -> {
                            val pHtml = app.get(full, headers = requestHeaders(watchUrl, withCookie = true), timeout = 20L).text
                            Regex("""https?://[^"'\\\s<>]+?(?:\.m3u8|\.mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
                                .findAll(pHtml.replace("\\/", "/")).map { it.value }.distinct().take(6).forEach { mediaUrl ->
                                    val q = qualityFromUrl(mediaUrl)
                                    val qTag = if (q != Qualities.Unknown.value) " ${q}p" else ""
                                    if (mediaUrl.contains(".m3u8", true)) {
                                        emitM3u8Safely("$name $modeLabel$qTag", mediaUrl, "$mainUrl/", linkHeaders, q, addLink)
                                    } else {
                                        addLink(
                                            newExtractorLink("$name $modeLabel", "$name $modeLabel$qTag", mediaUrl, type = ExtractorLinkType.VIDEO) {
                                                this.quality = q
                                                this.referer = "$mainUrl/"
                                                this.headers = linkHeaders
                                            }
                                        )
                                    }
                                }
                        }
                        full.contains(".m3u8", true) -> emitM3u8Safely("$name $modeLabel", full, "$mainUrl/", linkHeaders, qualityFromUrl(full), addLink)
                        full.contains(".mp4", true) -> addLink(
                            newExtractorLink("$name $modeLabel", "$name $modeLabel", full, type = ExtractorLinkType.VIDEO) {
                                this.quality = qualityFromUrl(full)
                                this.referer = "$mainUrl/"
                                this.headers = linkHeaders
                            }
                        )
                        else -> loadExtractor(full, watchUrl, subtitleCallback, addLink)
                    }
                }
            }

            lastDiag = "mode=$mode http=$code len=${html.length} cookie=$hasCookie v=${allV.size} ifr=${doc.select("iframe").size}"
        }

        if (!foundAny) {
            val detail = buildString {
                if (lastAlert.isNotBlank()) append(lastAlert)
                else append("Tautan putar DrakorID belum ditemukan.")
                if (lastDiag.isNotBlank()) append(" [$lastDiag]")
            }
            throw ErrorLoadingException(detail)
        }
        // Urutkan resolusi tertinggi lebih dulu (1080p -> 720p -> 480p -> 360p).
        collected.sortedByDescending { it.quality }.forEach(callback)
        return true
    }

    private suspend fun emitM3u8Safely(
        sourceName: String,
        url: String,
        referer: String,
        reqHeaders: Map<String, String>,
        fallbackQuality: Int,
        callback: (ExtractorLink) -> Unit
    ) {
        val text = runCatching {
            app.get(url, headers = reqHeaders, timeout = 6L).text
        }.getOrNull().orEmpty()
        if (text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true) ||
            !text.contains("#EXT-X-STREAM-INF", ignoreCase = true)
        ) {
            val maxRes = Regex("""RESOLUTION=\d+x(\d+)""").findAll(text)
                .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            val quality = if (maxRes > 0) qualityValueOf(maxRes) else fallbackQuality
            callback(
                newExtractorLink(sourceName, sourceName, url, type = ExtractorLinkType.M3U8) {
                    this.quality = quality
                    this.referer = referer
                    this.headers = reqHeaders
                }
            )
        } else {
            val links = runCatching {
                M3u8Helper.generateM3u8(sourceName, url, referer = referer, headers = reqHeaders)
                    .filterNot { it.url.contains("iframes-", ignoreCase = true) }
            }.getOrDefault(emptyList())
            if (links.isNotEmpty()) {
                links.forEach(callback)
            } else {
                callback(
                    newExtractorLink(sourceName, sourceName, url, type = ExtractorLinkType.M3U8) {
                        this.quality = fallbackQuality
                        this.referer = referer
                        this.headers = reqHeaders
                    }
                )
            }
        }
    }
}
