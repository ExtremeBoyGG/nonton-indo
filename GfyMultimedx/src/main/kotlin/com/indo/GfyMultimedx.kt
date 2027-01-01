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

class GfyMultimedx : MainAPI() {
    override var mainUrl = "https://gfymultimedx.online"
    override var name = "GfyMultimedx"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    private fun getAuthHeaders(): Map<String, String> {
        val ctx = com.lagradost.cloudstream3.CommonActivity.activity
        val cookie = GfyAuth.sessionCookie(ctx)
        if (cookie.isNullOrBlank()) return headers
        // Cookie sesi hasil login halaman situs terikat UA WebView
        // saat login; pakai UA yang sama agar sesi diterima.
        val ua = GfyAuth.sessionUserAgent(ctx)
        val base = if (ua.isNullOrBlank()) headers else headers + mapOf("User-Agent" to ua)
        return base + mapOf("Cookie" to cookie)
    }

    private fun loginRequiredMessage(hadSession: Boolean): String {
        return if (hadSession) {
            // Jangan hapus sesi dari jalur detail: form verifikasi
            // anti-bot bukan bukti sesi kedaluwarsa.
            "Sesi login GfyMultimedx kedaluwarsa atau tertahan verifikasi situs. " +
                "Login ulang lewat Extensions > GfyMultimedx > tombol pengaturan (⚙) " +
                "> Login lewat halaman situs."
        } else {
            "GfyMultimedx mewajibkan login untuk membuka film/episode. " +
                "Login lewat Extensions > GfyMultimedx > tombol pengaturan (⚙) " +
                "> Login lewat halaman situs, selesaikan login di sana, " +
                "lalu tekan \"Sudah login, simpan sesi\"."
        }
    }

    // /film, /serial, dan /anime redirect ke home, jadi tidak dipakai
    // sebagai seksi. Home sendiri adalah daftar film terbaru.
    override val mainPage = mainPageOf(
        "$mainUrl/" to "Film Terbaru",
        "$mainUrl/genre/action" to "Action",
        "$mainUrl/genre/horror" to "Horor",
        "$mainUrl/genre/drama" to "Drama",
        "$mainUrl/genre/comedy" to "Komedi",
        "$mainUrl/genre/thriller" to "Thriller"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = fetchSectionItems(request.data, page)
        // Home ignores ?page= and repeats itself (~85% duplicates on
        // page 2), so home is a single page.
        val isHome = request.data.trimEnd('/') == mainUrl
        if (isHome) {
            if (items.isEmpty() && page <= 1) {
                throw ErrorLoadingException(
                    "Beranda GfyMultimedx kosong dari situs. Coba lagi sebentar lagi."
                )
            }
            return newHomePageResponse(request.name, items, hasNext = false)
        }
        if (items.isEmpty() && page <= 1) {
            // Baris judul-saja tanpa isi membingungkan; gagal jujur
            // agar barisnya tidak ditampilkan setengah kosong.
            throw ErrorLoadingException(
                "Katalog ${request.name} GfyMultimedx kosong dari situs. Coba lagi sebentar lagi."
            )
        }
        if (page > 1 && items.isNotEmpty()) {
            // Situs bisa mengabaikan ?page= dan mengembalikan halaman
            // pertama lagi; mayoritas duplikat = sudah habis.
            val firstPageUrls = fetchSectionItems(request.data, 1).map { it.url }.toSet()
            val duplicates = items.count { it.url in firstPageUrls }
            if (duplicates * 2 > items.size) {
                return newHomePageResponse(request.name, emptyList(), hasNext = false)
            }
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    private suspend fun fetchSectionItems(sectionUrl: String, page: Int): List<SearchResponse> {
        val url = if (page <= 1) sectionUrl else "$sectionUrl?page=$page"
        // Bawa sesi login bila ada: halaman genre di sebagian
        // jaringan/sesi menjawab markup lain tanpa kartu bila
        // request-nya anonim. Bila kartu tetap kosong, ulangi lewat
        // CloudflareKiller (verifikasi anti-bot bisa menyajikan
        // halaman tanpa kartu dengan status 200).
        var doc = app.get(url, headers = getAuthHeaders(), timeout = 20L).document
        if (doc.select("a.web-media-link, article.movie-card > a[href]").isEmpty()) {
            val retry = runCatching {
                app.get(
                    url, headers = getAuthHeaders(),
                    interceptor = com.lagradost.cloudstream3.network.CloudflareKiller(),
                    timeout = 25L
                ).document
            }.getOrNull()
            if (retry != null &&
                retry.select("a.web-media-link, article.movie-card > a[href]").isNotEmpty()
            ) {
                doc = retry
            }
        }
        // Only real media cards: a bare a[href*='/film/'] also matches
        // the hero "Tonton Sekarang" button.
        val items = doc.select("a.web-media-link, article.movie-card > a[href]")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        TmdbHelper.enrichCards(items)
        return items
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$mainUrl/cari?q=$encoded"
        val doc = app.get(url, headers = getAuthHeaders(), timeout = 20L).document
        val items = doc.select(
            "a.result-card, a.web-media-link, article.movie-card > a[href]"
        )
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        TmdbHelper.enrichCards(items)
        return items
    }

    private fun cleanTitle(raw: String): String {
        // Strip a leading play mark / star rating only. Leading digits
        // are part of real titles ("1917", "365 Days") and stay.
        var title = raw.trim()
            .replace(Regex("""^Poster\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^[▶►]\s*"""), "")
            .replace(Regex("""^★\s*[0-9]+(?:\.[0-9]+)?\s*[·|\-]?\s*"""), "")
            .trim()
        val withoutKind = title
            .replace(Regex("""\s+(?:Film|Serial|Anime)$""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (withoutKind.isNotBlank()) title = withoutKind
        return title
    }

    private fun isPlaceholderPoster(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val low = url.lowercase()
        return low.startsWith("data:") || low.contains("placeholder") ||
            low.contains("lazy") || low.contains("spinner") ||
            low.contains("loading") || low.contains("1x1") ||
            low.contains("blank.") || low.contains("no-image")
    }

    /** Real poster URL: lazy-load attributes win over a placeholder src. */
    private fun posterOf(img: Element?): String? {
        if (img == null) return null
        val candidates = listOf(
            img.attr("data-src"), img.attr("data-lazy-src"),
            img.attr("data-original"),
            img.attr("srcset").substringBefore(',').trim().substringBefore(' '),
            img.attr("data-srcset").substringBefore(',').trim().substringBefore(' '),
            img.attr("src")
        )
        val picked = candidates.firstOrNull { it.isNotBlank() && !isPlaceholderPoster(it) }
            ?: return null
        return fixUrlNull(picked)
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val rawHref = element.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null
        if (!rawHref.contains("/film/")) return null

        val href = fixUrlNull(rawHref) ?: return null

        val rawTitle = element.attr("data-web-title").ifBlank { null }
            ?: element.selectFirst("img")?.attr("alt")?.ifBlank { null }
            ?: element.text().trim()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null
        // Hero/CTA links are not cards.
        if (title.equals("Tonton Sekarang", ignoreCase = true) ||
            title.equals("Watch Now", ignoreCase = true) ||
            title.equals("Putar Sekarang", ignoreCase = true)
        ) return null
        val hasCardImage = element.selectFirst("img") != null ||
            element.attr("data-web-title").isNotBlank() ||
            element.attr("data-web-backdrop").isNotBlank()
        if (!hasCardImage) return null

        // Poster potret dari <img> dulu; backdrop hanya cadangan bila
        // tidak ada img (SearchResponse tidak punya backgroundPosterUrl).
        val poster = posterOf(element.selectFirst("img"))
            ?: element.attr("data-web-backdrop").ifBlank { null }
                ?.takeIf { !isPlaceholderPoster(it) }?.let { fixUrlNull(it) }

        // Rating/tahun dari meta kartu, mis. "★ 4.9 · 2026 · 109m";
        // teks kartu jadi cadangan bila atribut meta kosong.
        val meta = element.attr("data-web-meta")
        val cardText = element.text()
        val score = Regex("""★\s*([0-9.]+)""").find(meta)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?: Regex("""★\s*([0-9.]+)""").find(cardText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        // Genre/search cards may carry the year only as bare card text.
        val year = element.attr("data-year").toIntOrNull()?.takeIf { it in 1900..2035 }
            ?: Regex("""\b(19\d{2}|20\d{2})\b""").find(meta)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""\b(19\d{2}|20\d{2})\b""").find(cardText)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""-(19\d{2}|20\d{2})(?:-|/|$)""").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val kind = element.attr("data-kind").lowercase()
        val tvType = when {
            kind.contains("anime") -> TvType.Anime
            kind.contains("serial") || kind.contains("series") || kind == "tv" -> TvType.TvSeries
            kind.contains("movie") || kind.contains("film") -> TvType.Movie
            meta.contains("Serial", ignoreCase = true) -> TvType.TvSeries
            meta.contains("Anime", ignoreCase = true) -> TvType.Anime
            else -> TvType.Movie
        }

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
            TvType.Anime -> newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
        }
    }

    /**
     * Detail/episode tanpa sesi login di-redirect ke home. Kenali dari
     * URL akhir yang jadi home, atau halaman home (h1 nama situs tanpa
     * penanda detail apa pun), supaya home tidak di-parse sebagai detail.
     */
    private fun isRedirectedHome(requestedUrl: String, finalUrl: String, doc: Document): Boolean {
        fun pathOf(u: String) = u.substringBefore('?').substringBefore('#')
            .removePrefix(mainUrl).trimEnd('/')
        val requestedPath = pathOf(requestedUrl)
        if (requestedPath.isEmpty()) return false
        if (pathOf(finalUrl).isEmpty()) return true
        val h1 = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val hasDetailMarkers = doc.selectFirst(
            "[data-web-trailer], video, .web-media-poster, a[href*='/season-'][href*='/episode-']"
        ) != null
        return !hasDetailMarkers && h1.contains("GfyMultimedx", ignoreCase = true)
    }

    override suspend fun load(url: String): LoadResponse {
        val reqHeaders = getAuthHeaders()
        val resp = app.get(url, headers = reqHeaders, timeout = 20L)
        val doc = resp.document

        if (isRedirectedHome(url, resp.url, doc) ||
            resp.url.contains("/_security/verify", ignoreCase = true) ||
            doc.select("form[data-traffic-verification]").isNotEmpty() ||
            doc.title().contains("Akun", ignoreCase = true) ||
            doc.location().contains("/akun/masuk")
        ) {
            throw ErrorLoadingException(
                loginRequiredMessage(reqHeaders.containsKey("Cookie"))
            )
        }
        if (resp.code in 200..399) {
            GfyAuth.mergeSessionCookies(
                com.lagradost.cloudstream3.CommonActivity.activity, resp.cookies
            )
        }

        // The h1 can be the site tagline ("Satu ruang. Banyak
        // cerita.") instead of the film title; reject tagline/site
        // candidates and fall through to og:title / slug.
        fun titleCandidate(raw: String?): String? {
            val cleaned = raw?.trim()
                ?.replace(Regex("""\s*[|\-]\s*GfyMultimedx.*$""", RegexOption.IGNORE_CASE), "")
                ?.trim()?.ifBlank { null } ?: return null
            val low = cleaned.lowercase()
            if (low.contains("satu ruang") || low == "gfymultimedx" ||
                low.startsWith("gfymultimedx")
            ) return null
            return cleanTitle(cleaned).ifBlank { null }
        }
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
            ?: "GfyMultimedx"
        val title = titleCandidate(doc.selectFirst("h1")?.text())
            ?: titleCandidate(doc.selectFirst("meta[property='og:title']")?.attr("content"))
            ?: titleCandidate(doc.title())
            ?: url.substringAfterLast('/').substringBefore('?')
                .replace(Regex("""[-_]+"""), " ").trim()
                .replaceFirstChar { it.uppercase() }
                .ifBlank { "GfyMultimedx" }

        // Portrait poster from the media block; og:image is the
        // landscape backdrop, not the poster.
        val poster = posterOf(doc.selectFirst(".web-media-poster img"))
            ?: doc.selectFirst("video[poster]")?.attr("poster")
                ?.takeIf { !isPlaceholderPoster(it) }?.let { fixUrlNull(it) }
            ?: posterOf(doc.selectFirst("img"))
        val ogImage = doc.selectFirst("meta[property='og:image']")?.attr("content")
            ?.takeIf { !isPlaceholderPoster(it) }?.let { fixUrlNull(it) }
        val backdrop = ogImage?.takeIf { it != poster }

        val plot = doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
            ?: doc.selectFirst(".synopsis, p")?.text()?.trim()

        // Tahun hanya dari area metadata/judul (meta kartu "★ .. · 2026 · .."
        // atau "(2026)" di judul); regex tahun pertama seluruh halaman
        // gampang menangkap tahun dari rekomendasi/footer.
        // Kartu rekomendasi juga membawa data-web-meta (tahun film lain),
        // jadi hanya elemen meta non-link pertama yang dipakai.
        val metaArea = doc.select("[data-web-meta]:not(a)").firstOrNull()
            ?.let { it.attr("data-web-meta") + " " + it.text() }
            ?: doc.selectFirst(".web-media-meta, .detail-meta, .movie-meta")?.text()
            ?: ""
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(metaArea)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""\((19\d{2}|20\d{2})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        // Genres only from the metadata area; a global /genre/ sweep
        // picks up the whole site menu.
        val scopedTags = doc.select(
            ".web-media-meta a[href*='/genre/'], .detail-meta a[href*='/genre/'], " +
                ".movie-meta a[href*='/genre/'], [data-web-meta] a[href*='/genre/']"
        ).map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val tags = scopedTags.ifEmpty {
            val fallback = doc.select("a[href*='/genre/']")
                .filter { a ->
                    a.parents().none { parent ->
                        parent.tagName() in setOf("nav", "header", "footer", "aside")
                    }
                }
                .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
            // A long list is the menu, not this title's genres.
            if (fallback.size > 8) emptyList() else fallback
        }

        val trailerUrl = doc.selectFirst("[data-web-trailer]")?.attr("data-web-trailer")?.ifBlank { null }?.let {
            if (it.startsWith("http")) it else "https://www.youtube.com/watch?v=$it"
        }

        val epLinks = doc.select("a[href*='/season-'][href*='/episode-']")
        val isSeries = epLinks.isNotEmpty() || url.contains("/serial")

        val response = if (isSeries) {
            val episodes = epLinks.mapIndexedNotNull { index, a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapIndexedNotNull null
                val epText = a.text().trim().replace(Regex("""\s+"""), " ")

                val sMatch = Regex("""season-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)
                    ?: Regex("""S(\d+)""", RegexOption.IGNORE_CASE).find(epText)
                val eMatch = Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)
                    ?: Regex("""E(\d+)""", RegexOption.IGNORE_CASE).find(epText)

                val sNum = sMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val eNum = eMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: (index + 1)
                val epName = epText.ifBlank { "S${sNum}E$eNum" }

                newEpisode(epUrl) {
                    this.name = epName
                    this.season = sNum
                    this.episode = eNum
                }
            }.ifEmpty {
                listOf(
                    newEpisode(url) {
                        this.name = "Episode 1"
                        this.season = 1
                        this.episode = 1
                    }
                )
            }

            val isAnime = tags.any { it.contains("anime", ignoreCase = true) } || url.contains("/anime")
            val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

            newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                trailerUrl?.let { trailers.add(TrailerData(it, null, false)) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                trailerUrl?.let { trailers.add(TrailerData(it, null, false)) }
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries)
        return response
    }

    // Stream same-origin terikat sesi login + UA saat login; player
    // membawa Cookie segar hanya untuk domain gfymultimedx.online
    // agar CDN eksternal tidak menolak 403/CORS & cookie tidak bocor.
    private fun streamHeaders(
        reqHeaders: Map<String, String>,
        streamUrl: String? = null,
        cookieOverride: Map<String, String>? = null
    ): Map<String, String> {
        val host = streamUrl?.let {
            runCatching { java.net.URI(it).host?.lowercase().orEmpty() }.getOrDefault("")
        }.orEmpty()
        val isSameSite = host.isBlank() ||
            host == "gfymultimedx.online" ||
            host.endsWith(".gfymultimedx.online")
        val hdrs = mutableMapOf(
            "Referer" to "$mainUrl/",
            "User-Agent" to (reqHeaders["User-Agent"] ?: headers.getValue("User-Agent"))
        )
        if (isSameSite) {
            hdrs["Origin"] = mainUrl
            val freshCookie = cookieOverride
                ?.filterValues { it.isNotBlank() && !it.equals("deleted", true) }
                ?.takeIf { it.isNotEmpty() }
                ?.entries?.joinToString("; ") { "${it.key}=${it.value}" }
                ?: reqHeaders["Cookie"]
            freshCookie?.let { hdrs["Cookie"] = it }
        }
        return hdrs
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val reqHeaders = getAuthHeaders()
        val pageResp = app.get(data, headers = reqHeaders, timeout = 20L)
        val doc = pageResp.document

        if (isRedirectedHome(data, pageResp.url, doc) ||
            pageResp.url.contains("/_security/verify", ignoreCase = true) ||
            doc.select("form[data-traffic-verification]").isNotEmpty() ||
            doc.title().contains("Akun", ignoreCase = true) ||
            pageResp.url.contains("/akun/masuk")
        ) {
            throw ErrorLoadingException(
                loginRequiredMessage(reqHeaders.containsKey("Cookie"))
            )
        }
        if (pageResp.code in 200..399) {
            GfyAuth.mergeSessionCookies(
                com.lagradost.cloudstream3.CommonActivity.activity, pageResp.cookies
            )
        }
        val latestCookies = GfyAuth.sessionCookieMap(
            com.lagradost.cloudstream3.CommonActivity.activity
        ).toMutableMap()
        pageResp.cookies.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() && !v.equals("deleted", true)) {
                latestCookies[k] = v
            }
        }

        // 1. Extract subtitles from <track>
        doc.select("track[kind='subtitles'], track[src]").forEach { track ->
            val subUrl = fixUrlNull(track.attr("src")) ?: return@forEach
            val rawLang = track.attr("label").ifBlank { track.attr("srclang") }.ifBlank { "Indonesia" }
            val label = when (rawLang.lowercase()) {
                "id", "ind", "indonesia", "indonesian" -> "Indonesian"
                "en", "eng", "english" -> "English"
                else -> rawLang
            }
            subtitleCallback(newSubtitleFile(label, subUrl))
        }

        // foundStream only turns true when the callback really fires.
        var foundStream = false
        var lastPlayError: String? = null
        val counting: (ExtractorLink) -> Unit = { link ->
            foundStream = true
            callback(link)
        }

        // 2. Extract video from data-gfy-deferred-source. The POST is a
        // Laravel endpoint: without X-XSRF-TOKEN (the URL-decoded
        // XSRF-TOKEN cookie) / X-CSRF-TOKEN it answers 419.
        val video = doc.selectFirst("video[data-gfy-deferred-source]")
        val deferredSource = video?.attr("data-gfy-deferred-source")
        val deferredCsrf = video?.attr("data-gfy-deferred-csrf")?.trim()?.ifBlank { null }
        if (doc.getElementById("gfy-playback-challenge-config") != null) {
            throw ErrorLoadingException(
                "GfyMultimedx mewajibkan verifikasi keamanan (Turnstile) setiap kali memutar video, " +
                    "sehingga tidak bisa diputar otomatis di CloudStream. " +
                    "Silakan tonton langsung di browser (gfymultimedx.online) atau gunakan sumber lain."
            )
        }

        if (!deferredSource.isNullOrBlank()) {
            val endpoint = fixUrl(deferredSource)
            var cookies = GfyAuth.sessionCookieMap(
                com.lagradost.cloudstream3.CommonActivity.activity
            ) + pageResp.cookies
            var attempt = 0
            while (attempt < 2 && !foundStream) {
                attempt++
                try {
                    val xsrf = cookies.entries
                        .firstOrNull { it.key.equals("XSRF-TOKEN", ignoreCase = true) }
                        ?.value?.let { raw ->
                            runCatching {
                                java.net.URLDecoder.decode(
                                    raw.replace("+", "%2B"), "UTF-8"
                                )
                            }.getOrDefault(raw)
                        }
                    val postHeaders = mutableMapOf(
                        "Accept" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to data,
                        "Origin" to mainUrl,
                        "User-Agent" to (reqHeaders["User-Agent"] ?: headers.getValue("User-Agent"))
                    )
                    if (!xsrf.isNullOrBlank()) postHeaders["X-XSRF-TOKEN"] = xsrf
                    if (!deferredCsrf.isNullOrBlank()) postHeaders["X-CSRF-TOKEN"] = deferredCsrf
                    val postResp = app.post(
                        endpoint,
                        headers = postHeaders,
                        cookies = cookies,
                        timeout = 20L
                    )
                    if (postResp.code == 419 && attempt == 1) {
                        // Stale token: refresh the page cookies once only when valid.
                        val refresh = app.get(data, headers = reqHeaders, timeout = 20L)
                        if (refresh.code in 200..399 &&
                            !refresh.url.contains("/akun/masuk") &&
                            !refresh.url.contains("/_security/verify", ignoreCase = true)
                        ) {
                            GfyAuth.mergeSessionCookies(
                                com.lagradost.cloudstream3.CommonActivity.activity,
                                refresh.cookies
                            )
                            val validRefresh = refresh.cookies.filterValues {
                                it.isNotBlank() && !it.equals("deleted", true)
                            }
                            cookies = GfyAuth.sessionCookieMap(
                                com.lagradost.cloudstream3.CommonActivity.activity
                            ) + validRefresh
                            latestCookies.putAll(cookies)
                        }
                        continue
                    }
                    if (postResp.code !in 200..299) {
                        lastPlayError = "server putar menjawab HTTP ${postResp.code}"
                        continue
                    }
                    GfyAuth.mergeSessionCookies(
                        com.lagradost.cloudstream3.CommonActivity.activity,
                        postResp.cookies
                    )
                    postResp.cookies.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank() && !v.equals("deleted", true)) {
                            latestCookies[k] = v
                        }
                    }
                    val json = JSONObject(postResp.text)
                    val streamUrl = json.optString("url")
                    val streamType = json.optString("type").lowercase()
                    val isHls = streamType == "hls" || streamUrl.contains(".m3u8")
                    val qualityLabel = json.optString("quality")
                        .ifBlank { json.optString("resolution") }
                        .ifBlank { json.optString("label") }
                    val quality = when {
                        qualityLabel.contains("2160") -> Qualities.P2160.value
                        qualityLabel.contains("1440") -> Qualities.P1440.value
                        qualityLabel.contains("1080") -> Qualities.P1080.value
                        qualityLabel.contains("720") -> Qualities.P720.value
                        qualityLabel.contains("480") -> Qualities.P480.value
                        qualityLabel.contains("360") -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }
                    val qualityName = if (quality == Qualities.Unknown.value) {
                        this.name
                    } else {
                        "${this.name} ${quality}p"
                    }

                    if (streamUrl.isNotBlank() && streamUrl.startsWith("http")) {
                        val path = streamUrl.substringBefore('?').lowercase()
                        val isDirectVideo = path.endsWith(".mp4") ||
                            path.endsWith(".mkv") || path.endsWith(".webm") ||
                            path.endsWith(".mov") || streamType == "video" ||
                            streamType.startsWith("video/")
                        when {
                            isHls -> {
                                val hlsHeaders = streamHeaders(reqHeaders, streamUrl, latestCookies)
                                val hasSplitAudio = runCatching {
                                    app.get(streamUrl, headers = hlsHeaders, timeout = 6L).text
                                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                                }.getOrDefault(false)
                                val m3u8Links = if (hasSplitAudio) emptyList() else runCatching {
                                    M3u8Helper.generateM3u8(
                                        source = this.name,
                                        streamUrl = streamUrl,
                                        referer = data,
                                        headers = hlsHeaders
                                    ).filterNot { it.url.contains("iframes-", ignoreCase = true) }
                                }.getOrDefault(emptyList())
                                if (m3u8Links.isNotEmpty()) {
                                    m3u8Links.forEach { counting(it) }
                                } else {
                                    counting(
                                        newExtractorLink(
                                            this.name, qualityName, streamUrl,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = data
                                            this.quality = quality
                                            this.headers = hlsHeaders
                                        }
                                    )
                                }
                            }
                            isDirectVideo -> counting(
                                newExtractorLink(
                                    this.name, qualityName, streamUrl,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = data
                                    this.quality = quality
                                    this.headers = streamHeaders(reqHeaders, streamUrl, latestCookies)
                                }
                            )
                            else -> {
                                // Viewer/embed/premium page (e.g. a
                                // pixeldrain viewer HTML): hand it to
                                // the extractors instead of labelling
                                // HTML as a 1080p video. If no
                                // extractor claims it, this fails
                                // honestly via foundStream staying false.
                                loadExtractor(streamUrl, data, subtitleCallback, counting)
                            }
                        }
                    }
                } catch (e: Exception) {
                    lastPlayError = e.message
                }
            }
        }

        // 2b. Sumber langsung di markup (data-*/video/source) bila
        // endpoint deferred tidak ada/berubah bentuk.
        if (!foundStream) {
            val directUrls = doc.select(
                "video[src], video source[src], [data-source], [data-stream], " +
                    "[data-video-src], [data-file]"
            ).mapNotNull { el ->
                listOf("src", "data-source", "data-stream", "data-video-src", "data-file")
                    .firstNotNullOfOrNull { attr -> el.attr(attr).ifBlank { null } }
                    ?.let { fixUrlNull(it) }
            }.distinct()
            for (directUrl in directUrls) {
                val path = directUrl.substringBefore('?').lowercase()
                when {
                    path.endsWith(".m3u8") -> counting(
                        newExtractorLink(
                            this.name, this.name, directUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = data
                            this.headers = streamHeaders(reqHeaders, directUrl, latestCookies)
                        }
                    )
                    path.endsWith(".mp4") || path.endsWith(".mkv") ||
                        path.endsWith(".webm") -> counting(
                        newExtractorLink(
                            this.name, this.name, directUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = data
                            this.headers = streamHeaders(reqHeaders, directUrl, latestCookies)
                        }
                    )
                    else -> loadExtractor(directUrl, data, subtitleCallback, counting)
                }
                if (foundStream) break
            }
        }

        // 3. Fallback: check for iframes (never the trailer), hanya
        // bila stream belum ketemu agar tidak dobel/asing.
        if (!foundStream) doc.select("iframe.external-embed, .player iframe, iframe[src]")
            .mapNotNull { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }) }
            .distinct()
            .forEach { src ->
                if (!src.contains("quge5") && !src.contains("adsterra") &&
                    !src.contains("highrevenueformat") &&
                    !src.contains("youtube.com") && !src.contains("youtu.be") &&
                    !src.contains("youtube-nocookie.com")
                ) {
                    loadExtractor(src, data, subtitleCallback, counting)
                }
            }

        if (!foundStream) {
            throw ErrorLoadingException(
                "Tautan putar GfyMultimedx tidak ditemukan dari situs" +
                    (lastPlayError?.let { " ($it)" } ?: "") + ". " +
                    "Bila baru login, coba buka ulang judulnya; bila sesi kedaluwarsa, " +
                    "login ulang lewat Extensions > GfyMultimedx > tombol pengaturan (⚙)."
            )
        }
        return true
    }
}
