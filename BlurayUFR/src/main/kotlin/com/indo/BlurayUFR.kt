package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlinx.coroutines.delay

class BlurayUFR : MainAPI() {
    override var mainUrl = "https://blurayufr.site"
    override var name = "BlurayUFR"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl" to "Film Terbaru",
        "$mainUrl/genre/box-office" to "Box Office",
        "$mainUrl/best-rating" to "Best Rating",
        "$mainUrl/tv" to "TV Series"
    )

    /**
     * Fetches a page, riding out the occasional "One moment, please..."
     * interstitial: wait, then retry once carrying any cookies it set.
     * Returns null on an explicit 404 (pagination past the end) so
     * callers can answer empty instead of throwing.
     */
    private suspend fun fetchDoc(url: String): Document? {
        var resp = app.get(url, headers = headers, timeout = 20L)
        if (resp.code == 404) return null
        if (isInterstitial(resp.text)) {
            delay(3500)
            resp = app.get(url, headers = headers, cookies = resp.cookies, timeout = 20L)
            if (resp.code == 404) return null
            if (isInterstitial(resp.text)) {
                throw com.lagradost.cloudstream3.ErrorLoadingException(
                    "Situs BlurayUFR sedang menampilkan halaman verifikasi. Coba lagi sebentar lagi."
                )
            }
        }
        return resp.document
    }

    private fun isInterstitial(html: String): Boolean =
        html.contains("One moment, please", ignoreCase = true) &&
            !html.contains("entry-title", ignoreCase = true)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val url = if (page <= 1) {
            "$base/"
        } else {
            "$base/page/$page/"
        }

        val doc = fetchDoc(url)
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val items = doc.select("article.item-infinite, article.item")
            .mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        val hasNextLink = doc.selectFirst(
            "a.next.page-numbers, a[rel='next'], .pagination a[href*='/page/${page + 1}'], " +
                ".nav-links a[href*='/page/${page + 1}']"
        ) != null
        val hasPagination = doc.selectFirst(".pagination, .nav-links, .page-numbers") != null
        val hasNext = items.isNotEmpty() && (hasNextLink || !hasPagination)
        TmdbHelper.enrichCards(items)
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$mainUrl/?s=$encoded"
        val doc = fetchDoc(url) ?: return emptyList()
        val items = doc.select("article.item-infinite, article.item")
            .mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        TmdbHelper.enrichCards(items)
        return items
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
    }

    private fun isPlaceholderPoster(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val low = url.lowercase()
        return low.startsWith("data:") || low.contains("placeholder") ||
            low.contains("lazy") || low.contains("spinner") ||
            low.contains("loading") || low.contains("1x1") ||
            low.contains("blank.") || low.contains("no-image") ||
            low.contains("noimage")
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
        return cleanPoster(fixUrlNull(picked))
    }

    private fun cleanTitle(rawTitle: String): String {
        // "Season N" is part of the identity of a series page; remember it
        // and put it back if a suffix strip below would swallow it.
        val seasonLabel = Regex("""(?i)\bseason\s*\d+\b""").find(rawTitle)?.value
        val cleaned = rawTitle
            .replace(Regex("""^Permalink to:\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\[Add Episode\s*\d+\]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\(\d{4}\)"""), "")
            .replace(
                Regex(
                    """\b(?:BluRay|WEB-?DL|WEBRip|HDRip|HDTV|DVDRip|CAM|HDTS)\b""",
                    RegexOption.IGNORE_CASE
                ), ""
            )
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', ':', '|')
            .trim()
        return if (seasonLabel != null &&
            !cleaned.contains(seasonLabel, ignoreCase = true) &&
            cleaned.isNotBlank()
        ) {
            "$cleaned $seasonLabel"
        } else {
            cleaned
        }
    }

    private fun looksLikeSeriesTitle(rawTitle: String): Boolean =
        Regex("""(?i)\bseason\s*\d+\b|\beps?(?:isode)?\s*\d+\b|\bS\d{1,2}\s*E\d{1,3}\b""")
            .containsMatchIn(rawTitle)

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("h2.entry-title a, .content-thumbnail a, a[href]") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null

        val rawTitle = element.selectFirst("h2.entry-title a, h2.entry-title")?.text()?.trim()
            ?.ifBlank { null }
            ?: linkEl.attr("title").trim()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = posterOf(element.selectFirst(".content-thumbnail img, img"))

        val score = element.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        // Tahun dari judul mentah; judul tampil sudah dibersihkan.
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val qualityText = element.selectFirst(".gmr-quality-item a, .gmr-quality-item")?.text()?.trim()

        val isSeries = href.contains("/tv/") || href.contains("/eps/") ||
            element.selectFirst(".gmr-numbeps") != null ||
            element.selectFirst("a[href*='/genre/tv-']") != null ||
            Regex("(?i)season-\\d+|episode-\\d+").containsMatchIn(href) ||
            looksLikeSeriesTitle(rawTitle)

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
                if (!qualityText.isNullOrBlank()) {
                    addQuality(qualityText)
                }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url.substringBefore('#'))
            ?: throw ErrorLoadingException("Halaman tidak ditemukan di BlurayUFR")

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: "BlurayUFR"
        val title = cleanTitle(rawTitle)

        val poster = posterOf(doc.selectFirst("figure.pull-left img, .gmr-movie-data img"))
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
                ?.takeIf { !isPlaceholderPoster(it) }?.let { cleanPoster(fixUrlNull(it)) }

        // Saring paragraf shortcode/JS yang bocor ke sinopsis.
        val plot = doc.select(".entry-content p")
            .map { it.text().trim() }
            .firstOrNull {
                it.isNotBlank() &&
                    !it.startsWith("Download ", ignoreCase = true) &&
                    !it.contains("[restab", ignoreCase = true) &&
                    !it.contains("[/", ignoreCase = false) &&
                    !Regex("""\[/?[a-zA-Z][^\]]*\]""").containsMatchIn(it) &&
                    !it.contains("function(") && !it.contains("jQuery") &&
                    !it.startsWith("var ")
            }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()

        val score = doc.selectFirst("[itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()

        // Tahun: (yyyy) di judul dulu, lalu teks "Year:" di blok
        // moviedata, lalu tautan /year/ DI DALAM moviedata saja.
        // Tautan /year/ global kena sidebar (tahun selalu 1994) dan
        // elemen time bisa berisi tanggal posting. Tahun salah membuat
        // pencocokan TMDB menempel film lain.
        fun validYear(y: Int?) = y?.takeIf { it in 1900..2035 }
        val year = validYear(
            Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ) ?: validYear(
            doc.select(".gmr-moviedata").map { it.text() }.firstNotNullOfOrNull { text ->
                Regex("""(?i)\b(?:year|tahun)\s*:\s*(\d{4})""").find(text)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        ) ?: validYear(
            doc.selectFirst(".gmr-moviedata a[href*='/year/']")?.let { a ->
                Regex("""(\d{4})""").find(a.attr("href"))?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""(\d{4})""").find(a.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        ) ?: validYear(
            doc.selectFirst(".gmr-moviedata time")?.text()?.let {
                Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        )

        val rawTags = doc.select(".gmr-moviedata a[href*='/genre/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
        // Buang label rak situs, bukan genre sungguhan.
        val tags = rawTags.filterNot {
            it.equals("Box Office", ignoreCase = true) ||
                it.startsWith("Film Tahun", ignoreCase = true) ||
                it.equals("TV", ignoreCase = true) ||
                it.startsWith("TV ", ignoreCase = true)
        }

        // Durasi, sutradara, pemeran dari blok .gmr-moviedata.
        val movieData = doc.select(".gmr-moviedata")
        val duration = movieData.map { it.text() }.firstNotNullOfOrNull { text ->
            if (!Regex("""(?i)durasi|duration|runtime""").containsMatchIn(text)) null
            else parseDuration(text)
        } ?: parseDuration(movieData.text())
        val directorNames = doc.select(
            ".gmr-moviedata a[href*='/director/'], .gmr-moviedata [itemprop='director'] a"
        ).map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val castNames = doc.select(
            ".gmr-moviedata a[href*='/cast/'], .gmr-moviedata a[href*='/actor/'], " +
                ".gmr-moviedata [itemprop='actors'] a, .gmr-moviedata [itemprop='actor'] a"
        ).map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val actors = (castNames.map { ActorData(actor = Actor(it, null), roleString = null) } +
            directorNames.filter { it !in castNames }
                .map { ActorData(actor = Actor(it, null), roleString = "Sutradara") })

        // Trailer: iframe YouTube di artikel dulu; popup trailer hanya
        // dari area artikel/moviedata, bukan sidebar (trailer film lain).
        fun inSidebar(el: Element): Boolean = el.parents().any { parent ->
            parent.tagName() == "aside" ||
                parent.className().contains("sidebar", ignoreCase = true) ||
                parent.className().contains("widget", ignoreCase = true) ||
                parent.id().contains("sidebar", ignoreCase = true)
        }
        val trailer = doc.select(
            "article iframe[src*='youtube.com/embed/'], article iframe[src*='youtube-nocookie.com/embed/'], " +
                ".entry-content iframe[src*='youtube.com/embed/'], .entry-content iframe[src*='youtube-nocookie.com/embed/']"
        ).firstOrNull { !inSidebar(it) }?.attr("src")?.let { src ->
            Regex("""embed/([A-Za-z0-9_-]{6,})""").find(src)?.groupValues?.getOrNull(1)
                ?.let { "https://www.youtube.com/watch?v=$it" }
        }
        // Popup trailer tidak dipakai: grid related di artikel memuat
        // popup trailer film lain. Cuplikan dari TMDB (utama).

        val recommendations = doc.select("article.item, .gmr-related-post article")
            .mapNotNull { toSearchResponse(it) }

        val episodeElements = doc.select(
            ".gmr-listseries a[href*='/eps/'], .gmr-listseries a[href]"
        ).distinctBy { it.attr("href") }
        // Tab restab gaya lama: label "Eps N" tanpa tautan episode.
        val restabTabs = doc.select(
            ".restab a, .restab li, [class*='restab'] a, [class*='restab'] li, " +
                ".muvipro-player-tabs a, .gmr-player-tabs a"
        ).map { it.text().trim() }
            .filter { Regex("""(?i)\beps?(?:isode)?\s*\d+""").containsMatchIn(it) }
            .distinct()
        // Shortcode gaya lama di HTML mentah:
        // [restab title="Eps 1"]...iframe...[/restab] per episode.
        val restabShortcode = parseRestabShortcode(doc.html())
        val titleSeason = Regex("""(?i)season\s*(\d+)""").find(rawTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val titleEpisode = Regex("""(?i)\beps?(?:isode)?\s*(\d+)""").find(rawTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        // Deteksi series dari penanda halaman ini sendiri saja:
        // post type TV (body single-tv), URL /tv/ atau /eps/, daftar
        // episode, tab restab, judul Season/Eps, genre tv-* di blok
        // moviedata. Tautan tv-series global tidak dipakai: sidebar
        // dan rekomendasi membuatnya muncul juga di halaman film.
        val bodyClass = doc.body()?.className().orEmpty()
        val isSeries = url.contains("/tv/") || url.contains("/eps/") ||
            bodyClass.contains("single-tv") ||
            episodeElements.isNotEmpty() || restabTabs.isNotEmpty() ||
            restabShortcode.isNotEmpty() ||
            looksLikeSeriesTitle(rawTitle) ||
            Regex("(?i)season-\\d+|episode-\\d+").containsMatchIn(url) ||
            rawTags.any {
                it.contains("tv series", ignoreCase = true) ||
                    it.startsWith("TV ", ignoreCase = true)
            } ||
            doc.selectFirst(".gmr-moviedata a[href*='/genre/tv-']") != null

        val response = if (isSeries) {
            val episodes = episodeElements.mapIndexedNotNull { index, epEl ->
                val epUrl = fixUrlNull(epEl.attr("href")) ?: return@mapIndexedNotNull null
                // Nama episode asli bila ada, bukan sekadar nomor.
                val epName = cleanTitle(
                    epEl.attr("title").trim().ifBlank { epEl.text().trim() }
                ).ifBlank { "Episode ${index + 1}" }

                val sMatch = Regex("""S(\d+)\s*Eps?\s*(\d+)""", RegexOption.IGNORE_CASE).find(epName)
                val eMatch = Regex("""Eps(?:isode)?\s*(\d+)""", RegexOption.IGNORE_CASE).find(epName)
                val urlMatch = Regex("""season-(\d+)-episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)

                val seasonNum = sMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: urlMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 1
                val epNum = sMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: eMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: urlMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: (index + 1)

                newEpisode(epUrl) {
                    this.name = epName
                    this.season = seasonNum
                    this.episode = epNum
                }
            }.ifEmpty {
                if (restabShortcode.isNotEmpty()) {
                    // Satu episode per tab shortcode; fragment #eps=N
                    // membuat loadLinks hanya mengambil iframe tab itu,
                    // bukan semua embed tercampur.
                    restabShortcode.map { (epNum, _) ->
                        newEpisode(url.substringBefore('#') + "#eps=$epNum") {
                            this.name = "Episode $epNum"
                            this.season = titleSeason
                            this.episode = epNum
                        }
                    }
                } else if (restabTabs.isNotEmpty()) {
                    restabTabs.mapIndexed { index, label ->
                        val epNum = Regex("""(?i)eps?(?:isode)?\s*(\d+)""").find(label)
                            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: (index + 1)
                        newEpisode(url.substringBefore('#') + "#eps=$epNum") {
                            this.name = cleanTitle(label).ifBlank { "Episode $epNum" }
                            this.season = titleSeason
                            this.episode = epNum
                        }
                    }
                } else if (sameHostEmbeds(doc).size >= 3) {
                    // Tanpa label apa pun: episode sebanyak embed se-host
                    // berurutan, masing-masing hanya memutar embed-nya.
                    sameHostEmbeds(doc).mapIndexed { index, _ ->
                        newEpisode(url.substringBefore('#') + "#embed=${index + 1}") {
                            this.name = "Episode ${index + 1}"
                            this.season = titleSeason
                            this.episode = index + 1
                        }
                    }
                } else {
                    listOf(
                        newEpisode(url) {
                            this.name = "Episode ${titleEpisode ?: 1}"
                            this.season = titleSeason
                            this.episode = titleEpisode ?: 1
                        }
                    )
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                this.duration = duration
                if (actors.isNotEmpty()) this.actors = actors
                if (!trailer.isNullOrBlank()) {
                    this.trailers.add(TrailerData(trailer, null, false))
                }
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                this.duration = duration
                if (actors.isNotEmpty()) this.actors = actors
                if (!trailer.isNullOrBlank()) {
                    this.trailers.add(TrailerData(trailer, null, false))
                }
                score?.let { this.score = Score.from10(it) }
            }
        }
        // Backdrop diisi TmdbHelper bila cocok ketat.
        TmdbHelper.enrich(response, !isSeries)
        return response
    }

    /**
     * [restab title="Eps N"]...[/restab] -> episode number to embed URLs.
     * Judul tab di situs sering berkutip keriting
     * (title=&#8221;Eps 1&#8243;), jadi label episode diambil
     * langsung sesudah title= tanpa menuntut jenis kutip tertentu.
     */
    private fun parseRestabShortcode(html: String): List<Pair<Int, List<String>>> {
        val pattern = Regex(
            """\[restab[^\]]*?title\s*=\s*[^A-Za-z0-9\]]{0,3}(Eps?(?:isode)?\s*\d+)[^\]]*\](.*?)\[/restab\]""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val byEpisode = linkedMapOf<Int, MutableList<String>>()
        for (match in pattern.findAll(html)) {
            val epNum = Regex("""(?i)eps?(?:isode)?\s*(\d+)""").find(match.groupValues[1])
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
            val embeds = Regex("""(?:src|data-src)\s*=\s*["']([^"']+)["']""")
                .findAll(match.groupValues[2])
                .mapNotNull { fixUrlNull(it.groupValues[1]) }
                .filter {
                    it.startsWith("http") &&
                        !it.contains("youtube.com") && !it.contains("youtu.be") &&
                        !it.contains("/e/#.html") && !it.endsWith("/v/#")
                }
                .toList()
            // Episode tetap dicatat walau embed tab-nya placeholder
            // mati dari situs, agar daftar episode lengkap; putar
            // episode itu gagal dengan pesan jelas, bukan hilang.
            byEpisode.getOrPut(epNum) { mutableListOf() }.addAll(embeds)
        }
        return byEpisode.entries.sortedBy { it.key }
            .map { it.key to it.value.distinct() }
    }

    /** Non-YouTube embeds of the most repeated host, in page order. */
    private fun sameHostEmbeds(doc: Document): List<String> {
        val embeds = doc.select("iframe[src], iframe[data-src]").mapNotNull { iframe ->
            val src = iframe.attr("src").ifBlank { iframe.attr("data-src") }
            fixUrlNull(src)?.takeIf {
                it.startsWith("http") &&
                    !it.contains("youtube.com") && !it.contains("youtu.be") &&
                    !it.contains("embedwish.com/e/#") && !it.contains("/e/#.html")
            }
        }.distinct()
        return embeds.groupBy { java.net.URI(it).host ?: "" }
            .maxByOrNull { it.value.size }?.value.orEmpty()
    }

    private fun parseDuration(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        Regex("""(\d+)\s*(?:h|jam)\s*(\d+)\s*(?:m|min|menit)""", RegexOption.IGNORE_CASE)
            .find(text)?.let {
                val total = (it.groupValues[1].toIntOrNull() ?: 0) * 60 +
                    (it.groupValues[2].toIntOrNull() ?: 0)
                if (total > 0) return total
            }
        Regex("""(\d+)\s*(?:min|menit)\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 1..1000 }?.let { return it }
        return null
    }

    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val userId = json.optString("user_id")
            val slug = json.optString("slug")
            val md5Id = json.optString("md5_id")
            val mediaStr = json.optString("media")
            if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaStr.isBlank()) return null

            val keyStr = "$userId:$slug:$md5Id"
            val md5 = java.security.MessageDigest.getInstance("MD5").digest(keyStr.toByteArray(Charsets.UTF_8))
            val md5Hex = md5.joinToString("") { "%02x".format(it) }
            val keyBytes = md5Hex.toByteArray(Charsets.UTF_8)
            val ivBytes = keyBytes.copyOfRange(0, 16)

            val mediaBytes = ByteArray(mediaStr.length) { mediaStr[it].code.toByte() }
            val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val ivSpec = javax.crypto.spec.IvParameterSpec(ivBytes)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val decryptedBytes = cipher.doFinal(mediaBytes)
            val decryptedJsonStr = String(decryptedBytes, Charsets.UTF_8)

            val mediaObj = JSONObject(decryptedJsonStr)
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) {
                    newSources.put(src)
                }
            }
            mp4.put("sources", newSources)

            val newMediaStr = mediaObj.toString()
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, ivSpec)
            val reEncryptedBytes = cipher.doFinal(newMediaStr.toByteArray(Charsets.UTF_8))
            val reEncryptedBin = StringBuilder(reEncryptedBytes.size)
            for (b in reEncryptedBytes) {
                reEncryptedBin.append((b.toInt() and 0xFF).toChar())
            }
            json.put("media", reEncryptedBin.toString())
            val finalJsonBytes = json.toString().toByteArray(Charsets.ISO_8859_1)
            android.util.Base64.encodeToString(finalJsonBytes, android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun extractAbyssSubtitles(enc: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val md5Id = json.optString("md5_id")
            if (md5Id.isBlank()) return

            val subs = json.optJSONObject("config")?.optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val subObj = subs.optJSONObject(i) ?: continue
                val subSlug = subObj.optString("slug")
                if (subSlug.isBlank()) continue
                val subType = subObj.optString("type", "srt").ifBlank { "srt" }
                val rawLang = subObj.optString("lang", "id").ifBlank { "id" }
                val langLabel = when (rawLang.lowercase()) {
                    "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                    "en", "eng", "english" -> "English"
                    "ms", "may", "malay" -> "Malay"
                    else -> rawLang
                }
                val subUrl = "https://cdn.iamcdn.net/subtitle/$md5Id/$subSlug.$subType"
                subtitleCallback(newSubtitleFile(langLabel, subUrl))
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun decAbyss(enc: String): JSONObject? {
        return try {
            val decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(JSONObject().put("text", enc).toString()),
                timeout = 10L
            ).text
            val decJson = JSONObject(decRes)
            if (decJson.optInt("status") != 200) null else decJson.optJSONObject("result")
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
        try {
            val normEmbed = embedUrl.replace("playhydrax.com", "abyssplayer.com")
            val areq = app.get(normEmbed,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to refererUrl
                )
            ).text

            val enc = Regex("""(?:const|var|let)\s+datas\s*=\s*["']([^"']*)["']""")
                .find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            // enc-dec kadang gagal sesaat: coba ulang 1x, lalu payload
            // yang dibersihkan sebagai jalan terakhir.
            var result = decAbyss(enc) ?: decAbyss(enc)
            if (result == null) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) result = decAbyss(sanitizedEnc)
            }

            if (result == null) return false
            val sources = result.optJSONArray("sources") ?: return false

            val parsedSources = mutableListOf<Pair<ExtractorLink, Int>>()
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type")
                val q = when {
                    type.contains("1080") -> Qualities.P1080.value
                    type.contains("720") -> Qualities.P720.value
                    type.contains("480") -> Qualities.P480.value
                    type.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                val link = newExtractorLink(
                    "Abyss",
                    "Abyss $type",
                    srcUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = q
                    this.referer = "https://abyssplayer.com/"
                    this.headers = mapOf(
                        "Referer" to "https://abyssplayer.com/"
                    )
                }
                parsedSources.add(Pair(link, q))
            }

            var found = false
            parsedSources.sortedByDescending { it.second }.forEach { (link, _) ->
                callback(link)
                found = true
            }
            return found
        } catch (_: Exception) {
            return false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = data.substringBefore('#')
        val wantedEpisode = Regex("""#eps=(\d+)""").find(data)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val wantedEmbed = Regex("""#embed=(\d+)""").find(data)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val doc = fetchDoc(pageUrl) ?: return false

        // Semua iframe kecuali YouTube (trailer) dan placeholder
        // embedwish kosong; dedupe lewat set.
        val iframeUrls = mutableSetOf<String>()

        fun collectIframes(document: org.jsoup.nodes.Document) {
            document.select("iframe[src], iframe[data-src]").forEach { iframe ->
                val src = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                val fixed = fixUrlNull(src) ?: return@forEach
                if (fixed.contains("youtube.com") || fixed.contains("youtu.be")) return@forEach
                if (fixed.contains("embedwish.com/e/#") || fixed.contains("/e/#.html")) return@forEach
                if (!fixed.startsWith("http")) return@forEach
                iframeUrls.add(fixed)
            }
        }

        // Episode gaya lama: hanya embed episode itu, bukan semua tab.
        val scopedEmbeds: List<String>? = when {
            wantedEpisode != null -> parseRestabShortcode(doc.html())
                .firstOrNull { it.first == wantedEpisode }?.second
                ?: sameHostEmbeds(doc).getOrNull(wantedEpisode - 1)?.let { listOf(it) }
            wantedEmbed != null -> sameHostEmbeds(doc)
                .getOrNull(wantedEmbed - 1)?.let { listOf(it) }
            else -> null
        }
        if ((wantedEpisode != null || wantedEmbed != null) && scopedEmbeds.isNullOrEmpty()) {
            // Embed episode yang diminta tidak ketemu; jangan putar
            // embed episode lain.
            throw com.lagradost.cloudstream3.ErrorLoadingException(
                "Pemutar episode ini tidak ditemukan di BlurayUFR."
            )
        }
        if (scopedEmbeds != null) {
            iframeUrls.addAll(scopedEmbeds)
        } else {
            collectIframes(doc)

            val tabLinks = doc.select(".muvipro-player-tabs a[href*='player=']")
                .mapNotNull { fixUrlNull(it.attr("href")) }
                .distinct()

            for (tabUrl in tabLinks) {
                if (tabUrl == pageUrl) continue
                try {
                    fetchDoc(tabUrl)?.let { collectIframes(it) }
                } catch (_: Exception) {
                }
            }
        }

        // foundAny hanya true bila callback benar-benar terpanggil.
        var foundAny = false
        val counting: (ExtractorLink) -> Unit = { link ->
            foundAny = true
            callback(link)
        }
        for (embedUrl in iframeUrls) {
            if (embedUrl.contains("abyssplayer") || embedUrl.contains("hydrax") ||
                embedUrl.contains("abysscdn") || embedUrl.contains("superplayer.my.id")
            ) {
                extractAbyss(embedUrl, pageUrl, subtitleCallback, counting)
            } else {
                // boosterx, embedwish, dan host lain lewat extractor bawaan.
                loadExtractor(embedUrl, pageUrl, subtitleCallback, counting)
            }
        }

        return foundAny
    }
}
