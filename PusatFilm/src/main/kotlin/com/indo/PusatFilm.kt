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
import org.jsoup.nodes.Element
import java.net.URLEncoder

class PusatFilm : MainAPI() {
    override var mainUrl = "https://new3.pusatfilm21info.com"
    override var name = "PusatFilm"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    // Baris sort lama dibuang: parameter sort diabaikan server
    // sehingga isinya duplikat. Genre memakai pola /genre/<slug>
    // yang sama dengan tautan genre di halaman detail.
    override val mainPage = mainPageOf(
        "$mainUrl/movie" to "Film Terbaru",
        "$mainUrl/series" to "Serial TV Terbaru",
        "$mainUrl/genre/action" to "Genre Action",
        "$mainUrl/genre/drama" to "Genre Drama",
        "$mainUrl/genre/comedy" to "Genre Comedy",
        "$mainUrl/genre/horror" to "Genre Horror",
        "$mainUrl/genre/thriller" to "Genre Thriller",
        "$mainUrl/genre/romance" to "Genre Romance",
        "$mainUrl/genre/animation" to "Genre Animation"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val url = if (page <= 1) base else "$base/page/$page"

        val doc = app.get(url, headers = headers, timeout = 20L).document
        val seenUrls = mutableSetOf<String>()
        val items = doc.select(".card-grid a[href*='/movie/'], .card-grid a[href*='/series/'], a[href*='/movie/'], a[href*='/series/']").mapNotNull {
            if (it.parents().any { p -> p.attr("aria-roledescription") == "slide" }) return@mapNotNull null
            val href = it.attr("href").trim()
            if (href.isBlank() || seenUrls.contains(href)) return@mapNotNull null
            val img = it.selectFirst("img") ?: return@mapNotNull null
            seenUrls.add(href)
            toSearchResponse(it)
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$mainUrl/search?q=$encoded"
        val doc = app.get(url, headers = headers, timeout = 20L).document
        val seenUrls = mutableSetOf<String>()
        return doc.select("a[href*='/movie/'], a[href*='/series/']").mapNotNull {
            val href = it.attr("href").trim()
            if (href.isBlank() || seenUrls.contains(href)) return@mapNotNull null
            if (it.selectFirst("img") == null) return@mapNotNull null
            seenUrls.add(href)
            toSearchResponse(it)
        }
    }

    private fun cleanTitle(raw: String): String {
        return raw.replace(Regex("""^Nonton\s+(?:Film|Serial)?\s*(?:sub\s*indo(?:nesia)?)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\b(?:sub\s*indo(?:nesia)?|subtitle\s*indonesia)\b""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*[|/]\s*PUSATFILM21.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '|', '/')
            .trim()
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val rawHref = element.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null
        val href = fixUrlNull(rawHref) ?: return null

        val img = element.selectFirst("img")
        val poster = img?.attr("src")?.ifBlank { null }
            ?: img?.attr("data-src")?.ifBlank { null }
            ?: img?.attr("data-lazy-src")?.ifBlank { null }

        val titleEl = element.selectFirst("h2, h3, h4, p.truncate, p[class*='text-text-primary']")
        val rawTitle = titleEl?.text()?.ifBlank { null }
            ?: img?.attr("alt")?.ifBlank { null }
            ?: element.text().trim()
        var title = cleanTitle(rawTitle)
        if (title.isBlank() || title.equals("Film", ignoreCase = true) || title.equals("Serial", ignoreCase = true)) {
            val alt = img?.attr("alt")?.ifBlank { null }
            if (!alt.isNullOrBlank() && !alt.equals("Film", ignoreCase = true) && !alt.equals("Serial", ignoreCase = true)) {
                title = cleanTitle(alt)
            }
        }
        if (title.isBlank()) return null

        // Teks kartu memuat lencana kualitas, rating bintang, dan
        // judul beserta (YYYY); tahun diambil dari judul itu.
        val cardText = element.text()
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""\((\d{4})\)""").find(cardText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val rating = Regex("""★\s*([0-9]+(?:\.[0-9]+)?)""").find(cardText)
            ?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0.0 }
        val quality = when {
            Regex("""(?i)\bbluray\b""").containsMatchIn(cardText) -> "Bluray"
            Regex("""(?i)\bweb-?dl\b""").containsMatchIn(cardText) -> "WEB-DL"
            else -> null
        }
        // Poster TMDB ukuran original terlalu besar untuk kartu.
        val posterUrl = poster?.let { fixUrlNull(it) }
            ?.replace(Regex("""(image\.tmdb\.org/t/p/)(?:original|w1280|w780)/"""), "$1w500/")

        val isSeries = href.contains("/series/")

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year = year
                rating?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year = year
                rating?.let { this.score = Score.from10(it) }
                if (quality != null) addQuality(quality)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers, timeout = 20L).document

        val rawTitle = doc.selectFirst("h1 img[alt]")?.attr("alt")?.ifBlank { null }
            ?: doc.selectFirst("h1 span[class*='text-4xl'], h1 span[class*='font-black']")?.text()?.ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.ifBlank { null }
            ?: name
        val title = cleanTitle(rawTitle)

        val pageHtml = doc.html()

        // Poster dari JSON halaman (posterUrl/posterPath TMDB);
        // og:image adalah backdrop, bukan poster. JSON di halaman
        // bentuknya ter-escape (\"posterPath\":\"\/abc.jpg\"), jadi
        // unescape dulu sebelum regex, dan regexnya dibuat longgar.
        val unescapedHtml = pageHtml
            .replace("\\\"", "\"")
            .replace("\\/", "/")
        val posterUrlJson = Regex(""""posterUrl"\s*:\s*"(https?://[^"]+)"""")
            .find(unescapedHtml)?.groupValues?.getOrNull(1)
            ?.replace(
                Regex("""(image\.tmdb\.org/t/p/)(?:original|w\d+)/"""),
                "$1w780/"
            )
        val posterPath = Regex(""""posterPath"\s*:\s*"/?([^"\\]+)"""")
            .find(unescapedHtml)?.groupValues?.getOrNull(1)
        val poster = posterUrlJson
            ?: posterPath?.let { "https://image.tmdb.org/t/p/w780/$it" }
            ?: doc.selectFirst("img[src*='tmdb.org']")?.attr("src")?.ifBlank { null }
                ?.replace(Regex("""(image\.tmdb\.org/t/p/)(?:original|w1280|w780)/"""), "$1w500/")
            ?: doc.selectFirst("img.poster")?.attr("src")?.ifBlank { null }

        val backdrop = doc.selectFirst("meta[property='og:image']")?.attr("content")?.ifBlank { null }

        // Sinopsis utuh di paragraf pertama; og:description terpotong.
        val plot = doc.select("p.leading-relaxed").map { it.text().trim() }
            .firstOrNull { it.length >= 40 }
            ?: doc.selectFirst(".synopsis, [itemprop='description']")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()

        // Tahun HANYA dari og:title / slug / judul. Tahun pertama di
        // halaman bisa milik film lain (Dune Part Two terbaca 2005),
        // dan tahun salah membuat pencocokan TMDB menempel film lain.
        val ogTitle = doc.selectFirst("meta[property='og:title']")?.attr("content").orEmpty()
        val slug = url.substringBefore("?").trimEnd('/').substringAfterLast('/')
        val year = Regex("""\((19\d{2}|20\d{2})\)""").find(ogTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""(?:^|-)(19\d{2}|20\d{2})$""").find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""\((19\d{2}|20\d{2})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""(?:^|-)(19\d{2}|20\d{2})(?:-|$)""").findAll(slug).lastOrNull()
                ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val tags = doc.select("a[href*='/genre/']").map { it.text().trim() }
            .filter { it.isNotBlank() }.distinct()

        // Rating dari teks bintang di header dekat judul.
        val headerText = generateSequence(doc.selectFirst("h1")) { it.parent() }
            .take(4).map { it.text() }.firstOrNull { it.contains("★") }
        val headerRating = headerText?.let {
            Regex("""★\s*([0-9]+(?:\.[0-9]+)?)""").find(it)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
        val voteAvg = headerRating?.takeIf { it > 0.0 }
            ?: Regex(""""voteAverage"\s*:\s*"?([0-9.]+)""").find(pageHtml)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val score = Score.from10(voteAvg)

        val duration = parseDuration(headerText)
            ?: Regex(""""(?:duration|runtime)"\s*:\s*"?(\d+)""").find(pageHtml)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..1000 }
            ?: parseDuration(doc.select(".text-sm, .meta").text())

        // Pemeran dan sutradara dari tautan /person/, dibatasi blok
        // pemeran/sutradara saja. Seluruh halaman memuat tautan orang
        // dari rekomendasi dan seksi lain (bisa 99 orang), dan teks
        // tautannya menempelkan nama dengan peran tanpa pemisah.
        val scopedPersonLinks = doc.select(
            "[class*='cast'] a[href*='/person/'], [id*='cast'] a[href*='/person/'], " +
                "[class*='director'] a[href*='/person/'], [class*='crew'] a[href*='/person/']"
        )
        val personLinks = if (scopedPersonLinks.isNotEmpty()) {
            scopedPersonLinks
        } else {
            doc.select("a[href*='/person/']")
        }
        fun cleanPersonName(a: Element): String? {
            // Alt foto dan elemen judul di dalam kartu biasanya nama
            // bersih; teks tautan utuh menempelkan nama + peran.
            val raw = a.selectFirst("img[alt]")?.attr("alt")?.trim()?.ifBlank { null }
                ?: a.selectFirst("h3, h4, p, span")?.text()?.trim()?.ifBlank { null }
                ?: a.text().trim()
            val name = raw
                .split(Regex("""\s+(?:sebagai|as)\s+""", RegexOption.IGNORE_CASE))
                .firstOrNull().orEmpty()
                .substringBefore("•").substringBefore("|")
                .replace(Regex("""(?i)\b(sutradara|director|pemeran|cast|aktor)\b"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim(' ', '-', ':', ',')
            return name.takeIf {
                it.length in 2..50 && it.any { ch -> ch.isLetter() }
            }
        }
        val people = personLinks.mapNotNull { a ->
            val personName = cleanPersonName(a) ?: return@mapNotNull null
            // Konteks label hanya dari induk dekat yang pendek; teks
            // seksi utuh selalu memuat kata pemeran dan sutradara.
            val context = a.parent()?.text().orEmpty()
                .takeIf { it.length <= 120 }.orEmpty()
            val isDirector = Regex("""(?i)sutradara|director""").containsMatchIn(context) &&
                !Regex("""(?i)pemeran|cast|aktor""").containsMatchIn(context)
            ActorData(
                actor = Actor(personName, null),
                roleString = if (isDirector) "Sutradara" else null
            )
        }.distinctBy { it.actor.name.lowercase() }
        val actors = (people.filter { it.roleString == "Sutradara" } +
            people.filter { it.roleString != "Sutradara" }).take(25)

        val trailer = doc.selectFirst("a[href*='youtube.com/watch']")?.attr("href")?.ifBlank { null }
            ?: doc.selectFirst("iframe[src*='youtube.com/embed/'], iframe[src*='youtube-nocookie.com/embed/']")
                ?.attr("src")?.let { src ->
                    Regex("""embed/([A-Za-z0-9_-]{6,})""").find(src)?.groupValues?.getOrNull(1)
                        ?.let { "https://www.youtube.com/watch?v=$it" }
                }
            ?: Regex("""https?://(?:www\.)?youtube\.com/watch\?v=[A-Za-z0-9_-]+""")
                .find(unescapedHtml)?.value
            ?: Regex("""youtube(?:-nocookie)?\.com/embed/([A-Za-z0-9_-]{6,})""")
                .find(unescapedHtml)?.groupValues?.getOrNull(1)
                ?.let { "https://www.youtube.com/watch?v=$it" }

        val isSeries = url.contains("/series/")

        val response = if (isSeries) {
            val seriesSlug = url.substringAfter("/series/").substringBefore("/").substringBefore("?")
            val nextFEpisodes = extractSeasonsFromHtml(pageHtml, seriesSlug)

            val episodes = if (nextFEpisodes.isNotEmpty()) {
                nextFEpisodes
            } else {
                doc.select("a[href*='/season/'][href*='/episode/']").mapNotNull { a ->
                    val epHref = a.attr("href").ifBlank { return@mapNotNull null }
                    val epUrl = fixUrlNull(epHref) ?: return@mapNotNull null
                    val epText = a.text().trim()

                    val sMatch = Regex("""/season/(\d+)""", RegexOption.IGNORE_CASE).find(epHref)
                        ?: Regex("""S(\d+)""", RegexOption.IGNORE_CASE).find(epText)
                    val eMatch = Regex("""/episode/(\d+)""", RegexOption.IGNORE_CASE).find(epHref)
                        ?: Regex("""E(\d+)""", RegexOption.IGNORE_CASE).find(epText)

                    val sNum = sMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                    val eNum = eMatch?.groupValues?.getOrNull(1)?.toIntOrNull()

                    val titleMatch = Regex("""\b\d+m\s*(.+)$""").find(epText)?.groupValues?.getOrNull(1)?.trim()
                    val rawEpName = titleMatch?.ifBlank { null }
                        ?: (if (eNum != null) "Episode $eNum" else epText.ifBlank { "Episode" })
                    val epName = cleanTitle(rawEpName)

                    newEpisode(epUrl) {
                        this.name = epName
                        this.season = sNum
                        this.episode = eNum
                    }
                }
            }

            val finalEpisodes = if (episodes.isEmpty()) {
                listOf(
                    newEpisode(url) {
                        this.name = "Episode 1"
                        this.season = 1
                        this.episode = 1
                    }
                )
            } else {
                episodes
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, finalEpisodes) {
                this.posterUrl = poster?.let { fixUrlNull(it) }
                this.backgroundPosterUrl = backdrop?.let { fixUrlNull(it) }
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = duration
                if (actors.isNotEmpty()) this.actors = actors
                if (!trailer.isNullOrBlank()) {
                    this.trailers.add(TrailerData(trailer, null, false))
                }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster?.let { fixUrlNull(it) }
                this.backgroundPosterUrl = backdrop?.let { fixUrlNull(it) }
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = duration
                if (actors.isNotEmpty()) this.actors = actors
                if (!trailer.isNullOrBlank()) {
                    this.trailers.add(TrailerData(trailer, null, false))
                }
            }
        }
        TmdbHelper.enrich(response, !isSeries)
        return response
    }

    private fun parseDuration(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        Regex("""(\d+)\s*(?:j|jam|h)\s*(\d+)\s*(?:m|menit|min)""", RegexOption.IGNORE_CASE)
            .find(text)?.let {
                val total = (it.groupValues[1].toIntOrNull() ?: 0) * 60 +
                    (it.groupValues[2].toIntOrNull() ?: 0)
                if (total > 0) return total
            }
        Regex("""(\d+)\s*(?:menit|min)\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 1..1000 }?.let { return it }
        return null
    }

    private fun isAbyssUrl(url: String): Boolean =
        url.contains("playhydrax.com") || url.contains("abyssplayer.com") ||
            url.contains("superplayer.my.id")

    private fun extractSeasonsFromHtml(html: String, seriesSlug: String): List<Episode> {
        val pushRegex = Regex("""self\.__next_f\.push\(\[1,"([\s\S]*?)"\]\)""")
        for (match in pushRegex.findAll(html)) {
            val rawChunk = match.groupValues[1]
            if (rawChunk.contains("seasons") && rawChunk.contains("seriesSlug")) {
                val unescaped = rawChunk.replace("\\\"", "\"").replace("\\\\", "\\")
                val seasonsIdx = unescaped.indexOf("\"seasons\":[")
                if (seasonsIdx == -1) continue

                val start = seasonsIdx + "\"seasons\":".length
                var depth = 0
                var inString = false
                var escape = false
                var end = -1

                for (i in start until unescaped.length) {
                    val c = unescaped[i]
                    if (escape) {
                        escape = false
                        continue
                    }
                    if (c == '\\') {
                        escape = true
                        continue
                    }
                    if (c == '"') {
                        inString = !inString
                        continue
                    }
                    if (!inString) {
                        if (c == '[') depth++
                        else if (c == ']') {
                            depth--
                            if (depth == 0) {
                                end = i + 1
                                break
                            }
                        }
                    }
                }

                if (end != -1) {
                    try {
                        val seasonsJson = unescaped.substring(start, end)
                        val seasonsArray = JSONArray(seasonsJson)
                        val episodeList = mutableListOf<Episode>()

                        for (sIdx in 0 until seasonsArray.length()) {
                            val seasonObj = seasonsArray.optJSONObject(sIdx) ?: continue
                            val sNum = seasonObj.optInt("number", sIdx + 1)
                            val episodesArray = seasonObj.optJSONArray("episodes") ?: continue

                            for (eIdx in 0 until episodesArray.length()) {
                                val epObj = episodesArray.optJSONObject(eIdx) ?: continue
                                val eNum = epObj.optInt("number", eIdx + 1)
                                val rawEpName = epObj.optString("name", "").ifBlank { "Episode $eNum" }
                                val epName = cleanTitle(rawEpName).ifBlank { "Episode $eNum" }
                                val epOverview = epObj.optString("overview", "").ifBlank { null }
                                val stillPath = epObj.optString("stillPath", "")
                                val stillUrl = if (stillPath.isNotBlank()) "https://image.tmdb.org/t/p/w500$stillPath" else null
                                val embedUrl = epObj.optString("embedUrl", "")

                                val baseEpUrl = fixUrl("/series/$seriesSlug/season/$sNum/episode/$eNum")
                                val data = if (embedUrl.isNotBlank()) "$baseEpUrl#embedUrl=$embedUrl" else baseEpUrl

                                episodeList.add(newEpisode(data) {
                                    this.name = epName
                                    this.season = sNum
                                    this.episode = eNum
                                    this.posterUrl = stillUrl
                                    this.description = epOverview
                                })
                            }
                        }
                        if (episodeList.isNotEmpty()) {
                            return episodeList
                        }
                    } catch (_: Exception) {}
                }
            }
        }
        return emptyList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedFromData = Regex("""#embedUrl=(https?://[^\s&]+)""").find(data)?.groupValues?.getOrNull(1)
        val directShare = embedFromData?.let { Regex("""kotakajaib\.me/(?:embed|file)/([a-zA-Z0-9_-]+)""").find(it)?.groupValues?.getOrNull(1) }
        val refererUrl = data.substringBefore("#")

        // foundAny hanya true bila callback benar-benar terpanggil.
        // servers menghitung server yang benar-benar menghasilkan link;
        // berhenti setelah provider pertama sukses, maks 2 server,
        // supaya tidak boros mengekstrak semua jalur.
        var foundAny = false
        var servers = 0
        // Server menolak sesi (signed-out): dilaporkan sebagai butuh
        // login bila pada akhirnya tidak ada link sama sekali.
        var signedOut = false
        val counting: (ExtractorLink) -> Unit = { link ->
            foundAny = true
            callback(link)
        }
        val triedShares = mutableSetOf<String>()
        val triedEmbeds = mutableSetOf<String>()
        if (!directShare.isNullOrBlank()) {
            triedShares.add(directShare)
            if (extractKotakAjaib(directShare, refererUrl, subtitleCallback, counting)) {
                servers++
            }
            if (foundAny) return true
        } else if (!embedFromData.isNullOrBlank() &&
            !embedFromData.contains("youtube.com") && !embedFromData.contains("youtu.be")
        ) {
            triedEmbeds.add(embedFromData)
            val before = foundAny
            if (isAbyssUrl(embedFromData)) {
                extractAbyss(embedFromData, refererUrl, subtitleCallback, counting)
            } else {
                loadExtractor(embedFromData, refererUrl, subtitleCallback, counting)
            }
            if (!before && foundAny) servers++
            if (foundAny) return true
        }

        val pageText = try {
            app.get(refererUrl, headers = headers).text
        } catch (_: Exception) { "" }
        if (pageText.isBlank()) return foundAny

        val unescaped = pageText.replace("\\\"", "\"").replace("\\/", "/")

        val activeShare = Regex("""["']embedUrl["']:\s*["']https?://kotakajaib\.me/(?:embed|file)/([a-zA-Z0-9_-]+)""").find(unescaped)?.groupValues?.getOrNull(1)

        val shares = (if (!activeShare.isNullOrBlank()) {
            listOf(activeShare)
        } else {
            Regex("""kotakajaib\.me/(?:embed|file)/([a-zA-Z0-9_-]+)""").findAll(unescaped)
                .map { it.groupValues[1] }
                .distinct()
                .take(2)
                .toList()
        }).filter { it !in triedShares }

        for (share in shares) {
            if (foundAny || servers >= 2) break
            triedShares.add(share)
            if (extractKotakAjaib(share, refererUrl, subtitleCallback, counting)) {
                servers++
                // Provider pertama sudah menghasilkan link: berhenti.
                break
            }
        }

        if (!foundAny && shares.isEmpty() && activeShare.isNullOrBlank()) {
            val gateMatch = Regex(""""gate"\s*:\s*\{"titleId"\s*:\s*(\d+)\s*,\s*"episodeId"\s*:\s*(\d+)\}""").find(unescaped)
                ?: Regex(""""titleId"\s*:\s*(\d+)\s*,\s*"episodeId"\s*:\s*(\d+)""").find(unescaped)
            if (gateMatch != null) {
                val titleId = gateMatch.groupValues[1].toIntOrNull()
                val episodeId = gateMatch.groupValues[2].toIntOrNull()
                if (titleId != null && episodeId != null) {
                    try {
                        val actionPayload = "[$titleId,$episodeId]"
                        val actionRes = app.post(
                            refererUrl,
                            headers = mapOf(
                                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                                // Hash Next-Action berotasi tiap deploy situs;
                                // bila jalur ini berhenti bekerja, perbarui hash ini.
                                "Next-Action" to "60b2a01e6536931e48e18f6d889ea3e4e5c17fef89",
                                "Content-Type" to "application/json",
                                "Accept" to "text/x-component"
                            ),
                            json = JsonAsString(actionPayload)
                        ).text
                        // reason signed-out berarti server menolak sesi:
                        // laporkan kegagalan apa adanya.
                        signedOut = actionRes.contains("signed-out") ||
                            Regex(""""reason"\s*:\s*"signed""").containsMatchIn(actionRes)
                        val actionEmbed = if (signedOut) null else
                            Regex(""""embedUrl"\s*:\s*"([^"]+)"""").find(actionRes)?.groupValues?.getOrNull(1)
                        if (!actionEmbed.isNullOrBlank()) {
                            val actionShare = Regex("""kotakajaib\.me/(?:embed|file)/([a-zA-Z0-9_-]+)""").find(actionEmbed)?.groupValues?.getOrNull(1)
                            if (!actionShare.isNullOrBlank() && actionShare !in triedShares) {
                                triedShares.add(actionShare)
                                if (extractKotakAjaib(actionShare, refererUrl, subtitleCallback, counting)) {
                                    servers++
                                }
                            } else if (isAbyssUrl(actionEmbed)) {
                                extractAbyss(actionEmbed, refererUrl, subtitleCallback, counting)
                            } else if (!actionEmbed.contains("youtube.com") &&
                                !actionEmbed.contains("youtu.be")
                            ) {
                                loadExtractor(actionEmbed, refererUrl, subtitleCallback, counting)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        // Embed lain hanya bila jalur utama belum menghasilkan apa pun.
        if (!foundAny && servers < 2) {
            val otherEmbeds = Regex("""["']embedUrl["']:\s*["'](https?://[^"']+)["']""").findAll(unescaped)
                .map { it.groupValues[1] }
                .filter {
                    !it.contains("kotakajaib.me") &&
                        !it.contains("youtube.com") && !it.contains("youtu.be") &&
                        it !in triedEmbeds
                }
                .distinct()
                .toList()

            for (otherEmbed in otherEmbeds) {
                if (foundAny || servers >= 2) break
                triedEmbeds.add(otherEmbed)
                val before = foundAny
                if (isAbyssUrl(otherEmbed)) {
                    extractAbyss(otherEmbed, refererUrl, subtitleCallback, counting)
                } else {
                    loadExtractor(otherEmbed, refererUrl, subtitleCallback, counting)
                }
                if (!before && foundAny) {
                    servers++
                    break
                }
            }
        }

        if (!foundAny && signedOut) {
            throw ErrorLoadingException(
                "Episode ini butuh login di situs PusatFilm."
            )
        }
        return foundAny
    }

    private suspend fun extractKotakAjaib(
        share: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var yielded = false
        val counting: (ExtractorLink) -> Unit = { link ->
            yielded = true
            callback(link)
        }
        try {
            val embedUrl = "https://kotakajaib.me/embed/$share"
            val embedDoc = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to refererUrl
                )
            ).document

            val kp = embedDoc.selectFirst("#kp") ?: return false
            val token = kp.attr("data-token").ifBlank { null } ?: return false
            val rawProviders = kp.select("button[data-p]").map { it.attr("data-p") }.filter { it.isNotBlank() }
                .distinct()
                .ifEmpty { listOf("hydrax", "gdriveplayer") }

            // Prioritize hydrax and gdriveplayer, filter out vikingfile (requires Turnstile captcha)
            val providers = rawProviders.filter { !it.contains("vikingfile", ignoreCase = true) }
                .sortedWith(
                    compareByDescending<String> { it.contains("hydrax", ignoreCase = true) || it.contains("abyss", ignoreCase = true) }
                        .thenByDescending { it.contains("gdriveplayer", ignoreCase = true) }
                )

            for (provider in providers) {
                try {
                    val encodedToken = URLEncoder.encode(token, "UTF-8")
                    val sourceUrl = "https://kotakajaib.me/embed/$share/source/$provider?t=$encodedToken"
                    val res = app.get(
                        sourceUrl,
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Referer" to embedUrl,
                            "X-Requested-With" to "XMLHttpRequest"
                        )
                    ).text

                    val resJson = JSONObject(res)
                    var targetUrl = resJson.optString("u").trim()
                    if (targetUrl.isBlank()) continue
                    if (targetUrl.startsWith("//")) {
                        targetUrl = "https:$targetUrl"
                    }

                    if (isAbyssUrl(targetUrl)) {
                        extractAbyss(targetUrl, embedUrl, subtitleCallback, counting)
                    } else {
                        loadExtractor(targetUrl, embedUrl, subtitleCallback, counting)
                    }
                    // Provider pertama yang menghasilkan link cukup;
                    // provider berikutnya tidak perlu diekstrak.
                    if (yielded) break
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return yielded
    }

    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = org.json.JSONObject(rawJsonStr)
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
            val decryptedJsonStr = String(cipher.doFinal(mediaBytes), Charsets.UTF_8)

            val mediaObj = org.json.JSONObject(decryptedJsonStr)
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = org.json.JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) {
                    newSources.put(src)
                }
            }
            if (newSources.length() == 0) return null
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

    private suspend fun extractAbyss(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val normEmbed = embedUrl.replace("playhydrax.com", "abyssplayer.com")
            val areq = app.get(normEmbed,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to refererUrl
                )
            ).text

            val enc = Regex("""(?:const|var|let)\s+datas\s*=\s*["']([^"']*)["']""").find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            val jsonPayload = JSONObject().put("text", enc).toString()
            val decRes = runCatching { app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(jsonPayload),
                timeout = 10L
            ).text }.getOrNull().orEmpty()
            val decJson0 = runCatching { org.json.JSONObject(decRes) }.getOrNull() ?: return false
            var resultObj = decJson0.optJSONObject("result")
            if (resultObj == null || decJson0.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc) ?: return false
                val decRes2 = runCatching { app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(org.json.JSONObject().put("text", sanitizedEnc).toString()),
                timeout = 10L
            ).text }.getOrNull().orEmpty()
                resultObj = runCatching { org.json.JSONObject(decRes2).optJSONObject("result") }.getOrNull()
            }
            val sources = resultObj?.optJSONArray("sources") ?: return false

            var found = false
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
                    type.equals("Origin", true) -> Qualities.P1080.value
                    else -> Qualities.Unknown.value
                }
                found = true
                callback(
                    newExtractorLink(
                        "HydraX",
                        "HydraX $type",
                        srcUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = q
                        this.referer = "https://abyssplayer.com/"
                        this.headers = mapOf("Referer" to "https://abyssplayer.com/")
                    }
                )
            }
            found
        } catch (_: Exception) {
            false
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
}
