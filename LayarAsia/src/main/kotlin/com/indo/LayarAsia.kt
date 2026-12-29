package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.Jsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LayarAsia : MainAPI() {
    override var mainUrl = "https://server-2.layar.asia"
    override var name = "LayarAsia"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    private val cfKiller = CloudflareKiller()

    private val defaultUa =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    // Tanpa User-Agent kustom untuk host utama: cookie cf_clearance
    // dari WebView terikat pada UA WebView perangkat.
    private val headers
        get() = mapOf(
            "Referer" to "$mainUrl/",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8"
        )

    private fun isChallenge(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("just a moment") ||
            lower.contains("challenges.cloudflare.com") ||
            lower.contains("cf-chl") ||
            lower.contains("attention required")
    }

    private fun hostOf(url: String): String =
        Regex("""https?://([^/]+)""").find(url)?.groupValues?.getOrNull(1)
            ?.lowercase().orEmpty()

    // Pola yang terbukti di plugin lain repo ini (Ngefilm stabil):
    // langsung lewat CloudflareKiller, tanpa jalur biasa dulu dan
    // tanpa serialisasi mutex. Jalur biasa dulu + mutex membuat enam
    // seksi beranda antre satu-satu, masing-masing menunggu timeout,
    // sehingga beranda gelap/skeleton tidak pernah terisi di perangkat.
    // Timeout 60 detik memberi WebView waktu menyelesaikan challenge.
    private var resolvedMainUrl: String? = null
    private val resolveMutex = Mutex()
    private val killerMutex = Mutex()

    // Portal resmi layarasia.site tidak kena challenge dan menunjuk
    // host utama yang sedang aktif (server-2 saat ini). Ikuti petunjuk
    // itu agar rotasi domain berikutnya tidak langsung mematikan
    // plugin; kegagalan apa pun memakai host cadangan.
    private suspend fun ensureMainUrl(): String {
        resolvedMainUrl?.let { return it }
        // Enam seksi beranda jalan paralel: tanpa kunci, semuanya
        // mengambil portal bersamaan dan ikut menggantung di sana.
        return resolveMutex.withLock {
            resolvedMainUrl?.let { return@withLock it }
            resolveMainUrlLocked()
        }
    }

    private suspend fun resolveMainUrlLocked(): String {
        val found = runCatching {
            val html = app.get("https://layarasia.site/", timeout = 8L).text
            val hostPattern = Regex("""server-\d+\.layar\.asia""")
            fun hostIn(value: String?): String? =
                value?.let { hostPattern.find(it)?.value }
            // Petunjuk eksplisit portal didahulukan: hitungan
            // kemunculan bisa seri (mis. 10:10 host lama vs baru)
            // dan maxBy memilih yang pertama, bukan yang aktif.
            val doc = Jsoup.parse(html)
            val refresh = doc.selectFirst("meta[http-equiv=refresh]")
                ?.attr("content")
                ?.let {
                    Regex("""(?i)url\s*=\s*['"]?([^'";\s]+)""")
                        .find(it)?.groupValues?.getOrNull(1)
                }
            val explicit = hostIn(doc.selectFirst("link[rel=canonical]")?.attr("href"))
                ?: hostIn(doc.selectFirst("meta[property='og:url']")?.attr("content"))
                ?: hostIn(refresh)
                ?: hostIn(
                    Regex("""(?i)newDomain\s*[:=]\s*['"]([^'"]+)['"]""")
                        .find(html)?.groupValues?.getOrNull(1)
                )
            explicit ?: Regex("""https://(server-\d+\.layar\.asia)""").findAll(html)
                .map { it.groupValues[1] }
                .groupingBy { it }.eachCount()
                .let { counts ->
                    val savedH = hostOf(LayarAsiaVerify.savedHost(com.lagradost.cloudstream3.CommonActivity.activity).orEmpty())
                    val top = counts.maxByOrNull { it.value }
                    // Bila hitungan host di portal seri/hampir seri (mis. 11 vs 10),
                    // pertahankan host tempat cookie verifikasi tersimpan agar tidak rusak.
                    if (top != null && savedH.isNotBlank() && counts[savedH] != null &&
                        (top.value - (counts[savedH] ?: 0)) <= 2
                    ) {
                        savedH
                    } else {
                        top?.key
                    }
                }
        }.getOrNull()
        val savedFallback = LayarAsiaVerify.savedHost(com.lagradost.cloudstream3.CommonActivity.activity)
        val url = when {
            !found.isNullOrBlank() -> "https://$found"
            !savedFallback.isNullOrBlank() -> savedFallback
            else -> mainUrl
        }
        resolvedMainUrl = url
        mainUrl = url
        return url
    }

    // Tautan lama bisa menunjuk server-1; samakan ke host aktif.
    private suspend fun onMainHost(url: String): String {
        val base = ensureMainUrl()
        return url.replace(Regex("""https?://server-\d+\.layar\.asia"""), base)
    }

    // Anggaran waktu total dijaga jauh di bawah batas 120 detik
    // CloudStream: cookie manual 12 dtk, polos 8 dtk, killer sekali
    // 30 dtk. Rantai lama (30+15+60+60) membuat beranda timeout
    // 120000 ms persis seperti laporan perangkat, apalagi enam
    // seksi beranda berjalan paralel.
    private suspend fun fetchResponse(
        url: String,
        reqHeaders: Map<String, String> = headers
    ): Pair<Int, String> {
        val base = ensureMainUrl()
        val target = onMainHost(url)
        if (hostOf(target) != hostOf(base)) {
            val extHeaders = if (reqHeaders.keys.any { it.equals("User-Agent", true) }) {
                reqHeaders
            } else {
                reqHeaders + ("User-Agent" to defaultUa)
            }
            val res = app.get(target, headers = extHeaders, timeout = 12L)
            return res.code to res.text
        }
        val activity = com.lagradost.cloudstream3.CommonActivity.activity

        var manualChallenged = false
        var attemptedCookie: String? = null
        suspend fun tryManual(): Pair<Int, String>? {
            // cf_clearance terikat host penerbitnya: cookie host lama
            // (sebelum rotasi) jangan dipakai ke host aktif.
            val manual = LayarAsiaVerify.saved(activity)?.takeIf {
                hostOf(LayarAsiaVerify.savedHost(activity).orEmpty()) == hostOf(base)
            } ?: return null
            attemptedCookie = manual.first
            val res = runCatching {
                app.get(
                    target,
                    headers = reqHeaders + mapOf(
                        "Cookie" to manual.first,
                        "User-Agent" to manual.second
                    ),
                    timeout = 10L
                )
            }.getOrNull() ?: return null
            if (isChallenge(res.text)) {
                manualChallenged = true
                return null
            }
            // Rolling refresh aman: tidak pernah menghapus cf_clearance.
            if (res.code in 200..399) {
                LayarAsiaVerify.refreshFromCookies(activity, res.cookies, base)
            }
            return res.code to res.text
        }

        // 1) Cookie verifikasi manual (jalur terbukti v11), UA persis.
        tryManual()?.let { return it }
        val hadManual = LayarAsiaVerify.saved(activity) != null

        // 2) Jalur polos singkat tanpa killer.
        val plain = runCatching {
            app.get(target, headers = reqHeaders, timeout = 8L)
        }.getOrNull()
        if (plain != null && !isChallenge(plain.text)) {
            return plain.code to plain.text
        }

        // 3) Pulihkan diam-diam lewat killer, sekali saja dan diserialkan.
        //    Hanya coba ulang cookie manual bila sudah berubah sejak percobaan awal
        //    (mencegah antrean 6 seksi beranda menggantung puluhan detik).
        val recovered = killerMutex.withLock {
            val latestCookie = LayarAsiaVerify.saved(activity)?.takeIf {
                hostOf(LayarAsiaVerify.savedHost(activity).orEmpty()) == hostOf(base)
            }?.first
            if (latestCookie != null && latestCookie != attemptedCookie) {
                tryManual()?.let { return@withLock it }
            }
            val res = runCatching {
                app.get(
                    target, headers = reqHeaders, interceptor = cfKiller, timeout = 20L
                )
            }.getOrNull()
            if (res != null && res.code in 200..399 && !isChallenge(res.text)) {
                LayarAsiaVerify.harvestWebViewCookies(
                    activity,
                    base,
                    overwriteExisting = manualChallenged || !hadManual
                )
                LayarAsiaVerify.refreshFromCookies(activity, res.cookies, base)
                res.code to res.text
            } else {
                null
            }
        }
        if (recovered != null) return recovered

        throw ErrorLoadingException(
            if (hadManual) {
                "Verifikasi Cloudflare LayarAsia tidak diterima lagi " +
                    "(cookie baru pun bisa ditolak bila jaringan/IP berubah). " +
                    "Centang ulang sekali di Extensions > LayarAsia > tombol " +
                    "pengaturan (\u2699) > Centang verifikasi Cloudflare, " +
                    "simpan, lalu buka lagi."
            } else {
                "LayarAsia masih tertahan verifikasi Cloudflare. " +
                    "Buka Extensions > LayarAsia > tombol pengaturan (\u2699), " +
                    "centang verifikasinya sekali, lalu coba lagi."
            }
        )
    }

    private suspend fun fetchText(url: String, reqHeaders: Map<String, String> = headers): String =
        fetchResponse(url, reqHeaders).second

    private suspend fun fetchDoc(url: String): Document {
        val (code, html) = fetchResponse(url)
        // 404 dibiarkan ke pemanggil (judul fallback di load akan
        // throw); kode galat lain jangan diparse seolah detail.
        if (code >= 400 && code != 404) {
            throw ErrorLoadingException(
                "LayarAsia menjawab HTTP $code. Coba lagi sebentar lagi."
            )
        }
        return Jsoup.parse(html, url)
    }

    // Bentuk query /series/?... adalah jalur arsip tema ini yang
    // terbukti; jalur /genres/<slug>/ tebakan lama bisa 404.
    override val mainPage = mainPageOf(
        "series/?order=update" to "Rilisan Terbaru",
        "series/?type=movie&order=latest" to "Movie",
        "series/?genre%5B%5D=drama-korea&order=update" to "Drakor",
        "series/?country%5B%5D=china&order=update" to "Drachin",
        "series/?genre%5B%5D=varshow&order=update" to "Variety Show",
        "series/" to "Semua Series"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = ensureMainUrl()
        val data = request.data
        val sep = if (data.contains("?")) "&" else "?"
        val url = if (page <= 1) "$base/$data" else "$base/$data${sep}page=$page"
        val (code, html) = fetchResponse(url)
        if (code == 404) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
        val doc = Jsoup.parse(html, url)
        val items = doc.select("article.bs, .listupd article, .film-item")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        // Poster situs ada di host yang sama dengan challenge;
        // ganti dengan poster TMDB bila cocok ketat, sisanya tetap
        // memakai poster situs + header verifikasi.
        if (items.isEmpty() && page <= 1) {
            throw ErrorLoadingException(
                "Katalog LayarAsia kosong dari server. Bila beranda gelap, " +
                    "centang ulang verifikasi di Extensions > LayarAsia > " +
                    "tombol pengaturan (\u2699)."
            )
        }
        // Cadangan poster TMDB ber-timeout ketat di helper; home
        // tetap tampil walau cadangan poster gagal/lambat.
        TmdbHelper.enrichCards(items, replaceHostContains = "layar.asia")
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val url = "${ensureMainUrl()}/?s=$encoded"
        val (code, html) = fetchResponse(url)
        if (code == 404) return emptyList()
        if (code >= 400) {
            throw ErrorLoadingException(
                "Pencarian LayarAsia menjawab HTTP $code. Coba lagi sebentar lagi."
            )
        }
        val doc = Jsoup.parse(html, url)
        val items = doc.select("article.bs, .listupd article, .film-item")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        TmdbHelper.enrichCards(items, replaceHostContains = "layar.asia")
        return items
    }

    private fun cleanTitle(raw: String): String {
        return raw.replace(Regex("""\s+(?:Episode|Ep)\s*\d+.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^Ep\s*\d+\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:Korea|China|JAP|Thailand|Taiwan)\s+\d{4}\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Subtitle\s+Indonesia.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Sub\s+Indo.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    // Poster lazy: data-src/srcset adalah gambar asli, src sering
    // placeholder. URL relatif diabsolutkan terhadap halaman.
    private fun Element.posterAttr(): String? {
        fun fromSrcset(value: String): String? = value.split(",")
            .map { it.trim().substringBefore(" ") }
            .filter { it.isNotBlank() }
            .lastOrNull()
        val candidates = listOfNotNull(
            attr("data-src"), attr("data-lazy-src"), attr("data-original"),
            fromSrcset(attr("data-srcset")), fromSrcset(attr("srcset")),
            attr("src")
        ).map { it.trim() }.filter { it.isNotBlank() }
        val picked = candidates.firstOrNull {
            !it.startsWith("data:") && !it.contains("placeholder", ignoreCase = true)
        } ?: return null
        return fixUrlNull(picked)
    }

    // Gambar poster ada di host yang sama dengan challenge
    // Cloudflare; pemuat gambar harus membawa cookie verifikasi
    // manual + UA WebView yang sama, kalau tidak gambar ditolak
    // dan kartu tampil placeholder abu-abu.
    private fun posterHeaders(): Map<String, String> {
        val activity = com.lagradost.cloudstream3.CommonActivity.activity
        val manual = LayarAsiaVerify.saved(activity)?.takeIf {
            hostOf(LayarAsiaVerify.savedHost(activity).orEmpty()) == hostOf(mainUrl)
        }
        return if (manual != null) {
            mapOf(
                "Referer" to "$mainUrl/",
                "Cookie" to manual.first,
                "User-Agent" to manual.second
            )
        } else {
            mapOf("Referer" to "$mainUrl/")
        }
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val a = element.selectFirst("a[href]") ?: return null
        val rawHref = a.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null
        val href = fixUrlNull(rawHref) ?: return null

        val img = element.selectFirst("img")
        val poster = img?.posterAttr()

        val rawTitle = a.attr("title").ifBlank { null }
            ?: element.selectFirst(".tt, .title, h2, h3, h4")?.text()?.ifBlank { null }
            ?: img?.attr("alt")?.ifBlank { null }
            ?: a.text().trim()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val typeText = element.selectFirst(".typez, .type, .status")?.text()?.trim().orEmpty()
        val isMovie = typeText.contains("movie", ignoreCase = true) || href.contains("type=movie")
        val tvType = if (isMovie) TvType.Movie else TvType.AsianDrama

        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.posterHeaders = posterHeaders()
            }
        } else {
            newAnimeSearchResponse(title, href, tvType) {
                this.posterUrl = poster
                this.posterHeaders = posterHeaders()
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var doc = fetchDoc(url)

        // Dokumen hanya diganti ke halaman series bila URL ini memang
        // pola episode dan tautan series-nya berasal dari blok episode
        // atau breadcrumb judul ini. Tautan series sembarang (mis. dari
        // rekomendasi) bisa menukar detail ke judul lain.
        val isEpisodeUrl = Regex("""(?i)-episode-\d+|/episode[-/]\d+""")
            .containsMatchIn(url)
        if (isEpisodeUrl && !url.contains("/series/")) {
            val seriesUrl = doc.select(
                ".ts-breadcrumb a[href*='/series/'], .breadcrumb a[href*='/series/'], " +
                    "nav[aria-label='breadcrumb'] a[href*='/series/'], " +
                    ".eplister a[href*='/series/'], .episodelst a[href*='/series/'], " +
                    ".singlepisode a[href*='/series/'], .epx a[href*='/series/']"
            ).firstOrNull { a ->
                val h = a.attr("href")
                !h.contains("?type=") && !h.contains("?genre") && !h.contains("?country") && !h.contains("?status")
            }?.attr("href")

            if (!seriesUrl.isNullOrBlank()) {
                val fullSeriesUrl = fixUrl(seriesUrl)
                try {
                    val sDoc = fetchDoc(fullSeriesUrl)
                    if (sDoc.select(".eplister li a, .episodelst li a").isNotEmpty()) {
                        doc = sDoc
                    }
                } catch (_: Exception) {
                }
            }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.ifBlank { null }
            ?: name
        val title = cleanTitle(rawTitle)
        if (title.isBlank() || title.equals(name, ignoreCase = true)) {
            throw ErrorLoadingException(
                "Detail LayarAsia tidak terbaca dari server. Coba lagi sebentar lagi."
            )
        }

        val poster = doc.selectFirst(".thumb img, .poster img")?.posterAttr()
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.ifBlank { null }

        val plot = doc.selectFirst(".entry-content, .desc, [itemprop='description'], .sinopsis")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()

        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""\b(19\d{2}|20\d{2})\b""").find(doc.select(".spe, .info-content").text())?.groupValues?.getOrNull(1)?.toIntOrNull()

        // Hanya tautan genre yang jadi tag. Blok .genxed situs juga
        // memuat network/negara/nama pemain (kadang milik judul
        // lain) yang tampil sebagai tag ngaco tanpa foto.
        val tags = doc.select(".genxed a, a[rel='tag'], .genre a")
            .filter { a ->
                val href = a.attr("href").lowercase()
                href.contains("/genre") || href.contains("genre=") ||
                    href.contains("/genres/")
            }
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val epElements = doc.select(".eplister li a, .episodelst li a, ul.clstyle li a")

        val isMovie = epElements.size <= 1 && (
            doc.select(".spe, .info-content").text().contains("Movie", ignoreCase = true) ||
            tags.any { it.contains("movie", ignoreCase = true) } ||
            url.contains("type=movie")
        )

        val duration = parseDuration(doc.select(".spe, .info-content").text())

        val response = if (isMovie) {
            val streamUrl = epElements.firstOrNull()?.attr("href")?.let { fixUrlNull(it) } ?: url
            newMovieLoadResponse(title, url, TvType.Movie, streamUrl) {
                this.posterUrl = poster
                this.posterHeaders = posterHeaders()
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
            }
        } else {
            val episodes = epElements.mapNotNull { a ->
                val epHref = a.attr("href").ifBlank { return@mapNotNull null }
                val epUrl = fixUrlNull(epHref) ?: return@mapNotNull null
                val epTitle = a.text().trim()

                val epNumMatch = Regex("""(?:Episode|Ep)\s*(\d+)""", RegexOption.IGNORE_CASE).find(epTitle)
                    ?: Regex("""-episode-(\d+)""", RegexOption.IGNORE_CASE).find(epHref)
                    ?: Regex("""/(\d+)/?$""").find(epHref)
                val epNum = epNumMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                // Musim dari judul episode atau URL-nya, bukan selalu 1.
                val seasonNum = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
                    .find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""\bS(\d{1,2})\s*E\d{1,3}\b""", RegexOption.IGNORE_CASE)
                        .find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""-season-(\d+)-episode""", RegexOption.IGNORE_CASE)
                        .find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""season-(\d+)""", RegexOption.IGNORE_CASE)
                        .find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 1

                val nameText = if (epNum != null) "Episode $epNum" else epTitle.ifBlank { "Episode" }

                newEpisode(epUrl) {
                    this.name = nameText
                    this.season = seasonNum
                    this.episode = epNum
                }
            }.distinctBy {
                // Nomor null: kunci URL, bukan -1 yang menelan semua
                // episode tanpa nomor dalam satu musim jadi satu.
                if (it.episode != null) "s${it.season ?: 1}e${it.episode}"
                else "url:${it.data}"
            }
                .sortedWith(
                    compareBy(
                        { it.season ?: 1 },
                        { it.episode ?: Int.MAX_VALUE }
                    )
                )

            val finalEpisodes = if (episodes.isEmpty()) {
                listOf(
                    newEpisode(url) {
                        this.name = "Episode 1"
                        this.episode = 1
                    }
                )
            } else {
                episodes
            }

            newTvSeriesLoadResponse(title, url, TvType.AsianDrama, finalEpisodes) {
                this.posterUrl = poster
                this.posterHeaders = posterHeaders()
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
            }
        }
        // Petunjuk negara/network dari blok situs diteruskan agar
        // judul sama beda negara tidak tertukar (Family Matters
        // Korea vs Kuwait).
        val hints = doc.select(".genxed a, .spe a[href*='country'], .spe a[href*='negara'], .spe a[href*='network'], .info-content a[href*='country'], .info-content a[href*='negara'], .info-content a[href*='network']")
            .map { it.text().trim() }.filter { it.isNotBlank() }
        TmdbHelper.enrich(response, isMovie, hints)
        return response
    }

    // "Durasi: 45 min", "Durasi: 1 hr. 10 min", "Durasi: 1 jam 30 menit" -> menit.
    private fun parseDuration(infoText: String): Int? {
        val seg = Regex("""Durasi\s*:?\s*([^|]+)""", RegexOption.IGNORE_CASE)
            .find(infoText)?.groupValues?.getOrNull(1) ?: return null
        val hours = Regex("""(\d+)\s*(?:hr|jam|h)\b""", RegexOption.IGNORE_CASE)
            .find(seg)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*(?:mins?|menit|m)\b""", RegexOption.IGNORE_CASE)
            .find(seg)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchDoc(data)

        val iframes = mutableListOf<String>()

        // 1. Direct iframe di berbagai kontainer (termasuk data-src / lazy-load)
        doc.select(
            "#embed_holder iframe, #pembed iframe, .player-embed iframe, " +
                ".video-content iframe, .entry-content iframe, .player iframe, iframe[src], iframe[data-src]"
        ).forEach { el ->
            val src = el.attr("src")
                .ifBlank { el.attr("data-src") }
                .ifBlank { el.attr("data-lazy-src") }
                .trim()
            if (src.isNotBlank() &&
                !src.startsWith("about:") &&
                !src.startsWith("javascript:") &&
                !src.contains("youtube.com", true) &&
                !src.contains("youtu.be", true) &&
                !src.contains("histats", true)
            ) {
                fixUrlNull(src)?.let { iframes.add(it) }
            }
        }

        // 2. Mirror select options / tombol server alternatif
        doc.select(
            "select.mirror option, select[name='mirror'] option, " +
                "[data-embed], [data-video], [data-player], [data-link], " +
                ".player-options [data-src], .mirror-item[data-src], ul.server-list [data-url]"
        ).forEach { opt ->
            val valStr = opt.attr("value")
                .ifBlank { opt.attr("data-embed") }
                .ifBlank { opt.attr("data-video") }
                .ifBlank { opt.attr("data-player") }
                .ifBlank { opt.attr("data-link") }
                .ifBlank { opt.attr("data-url") }
                .ifBlank { opt.attr("data-src") }
                .trim()
            extractSrcFromOption(valStr)?.let { fixUrlNull(it) }?.let { iframes.add(it) }
        }

        val uniqueIframes = iframes.distinct()
        if (uniqueIframes.isEmpty()) {
            throw ErrorLoadingException(
                "Tautan LayarAsia tidak ditemukan (0 pemutar di halaman ini). " +
                    "Coba cek ulang verifikasi di pengaturan plugin (⚙) atau buka lewat plugin lain."
            )
        }

        var foundAny = false
        val seenUrls = mutableSetOf<String>()
        val subLock = Any()
        val counting: (ExtractorLink) -> Unit = { link ->
            val emit = synchronized(seenUrls) {
                if (seenUrls.add(link.url)) {
                    foundAny = true
                    true
                } else false
            }
            if (emit) callback(link)
        }
        val hostsTried = java.util.Collections.synchronizedList(mutableListOf<String>())
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val safeSubCallback: (SubtitleFile) -> Unit = { sub ->
            synchronized(subLock) { subtitleCallback(sub) }
        }
        coroutineScope {
            uniqueIframes.map { src ->
                async {
                    val h = hostOf(src).ifBlank { src.take(32) }
                    hostsTried.add(h)
                    val attempt = runCatching {
                        val ok = when {
                            src.contains("byse") || src.contains("bysesukior") -> {
                                extractByse(src, safeSubCallback, counting)
                            }
                            src.contains("upns") || src.contains("strp2p") || src.contains("p2pstream") -> {
                                extractUpns(src, safeSubCallback, counting)
                            }
                            src.contains("abyssplayer") || src.contains("hydrax") || src.contains("abyss.to") || src.contains("playhydrax") -> {
                                val normSrc = src.replace("playhydrax.com", "abyssplayer.com")
                                val vid = Regex("""[?&]v=([A-Za-z0-9_-]+)""").find(normSrc)?.groupValues?.getOrNull(1)
                                val altUrl = vid?.let { "https://player.abyssplayer.com/$it" }
                                extractAbyss(normSrc, data, safeSubCallback, counting) ||
                                    (altUrl != null && altUrl != normSrc && extractAbyss(altUrl, data, safeSubCallback, counting))
                            }
                            src.contains("hgcloud", true) || src.contains("streamhg", true) ||
                                src.contains("vibuxer", true) || src.contains("ghbrisk", true) ||
                                src.contains("dhcplay", true) -> {
                                extractStreamHg(src, data, counting)
                            }
                            src.contains("morencius", true) -> {
                                extractPackedMedia(src, data, counting, sourceLabel = "EarnVid")
                            }
                            src.contains("voe.", true) -> {
                                extractVoe(src, data, counting)
                            }
                            else -> false
                        }
                        if (!ok) {
                            val before = synchronized(seenUrls) { seenUrls.size }
                            loadExtractor(src, data, safeSubCallback, counting)
                            val after = synchronized(seenUrls) { seenUrls.size }
                            if (after == before) {
                                extractPackedMedia(src, data, counting)
                            }
                        }
                    }
                    attempt.exceptionOrNull()?.let { e ->
                        errors.add("$h: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }.awaitAll()
        }

        if (!foundAny) {
            val errSuffix = errors.takeIf { it.isNotEmpty() }?.joinToString("; ")
            throw ErrorLoadingException(
                "Tautan LayarAsia gagal diambil dari server (${hostsTried.distinct().joinToString(", ")})" +
                    (errSuffix?.let { " [$it]" } ?: ".")
            )
        }
        return true
    }

    private fun extractSrcFromOption(valStr: String): String? {
        if (valStr.isBlank()) return null
        val cleaned = valStr
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .trim()
        val directMatch = Regex("""src\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE).find(cleaned)?.groupValues?.getOrNull(1)
            ?: if (cleaned.startsWith("http") || cleaned.startsWith("//")) cleaned else null
        if (!directMatch.isNullOrBlank()) return directMatch.trim()

        return try {
            val b64 = cleaned.replace('-', '+').replace('_', '/')
            val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
            val decoded = String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .trim()
            Regex("""src\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE).find(decoded)?.groupValues?.getOrNull(1)?.trim()
                ?: if (decoded.startsWith("http") || decoded.startsWith("//")) decoded else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun extractVoe(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            var html = fetchText(embedUrl, mapOf("Referer" to refererUrl))
            var finalUrl = embedUrl
            val redir = Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""")
                .find(html)?.groupValues?.getOrNull(1)
            if (redir != null) {
                finalUrl = redir
                html = fetchText(redir, mapOf("Referer" to embedUrl))
            }
            val jsonTag = Regex(
                """<script\s+type="application/json"[^>]*>([\s\S]*?)</script>""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)?.trim() ?: return false
            val encoded = org.json.JSONArray(jsonTag).optString(0)
            if (encoded.isBlank()) return false
            val rot13 = buildString(encoded.length) {
                for (c in encoded) {
                    append(
                        when (c) {
                            in 'A'..'Z' -> ('A'.code + (c.code - 'A'.code + 13) % 26).toChar()
                            in 'a'..'z' -> ('a'.code + (c.code - 'a'.code + 13) % 26).toChar()
                            else -> c
                        }
                    )
                }
            }
            val stripped = rot13.replace(Regex("""(@\$|\^\^|~@|%\?|\*~|!!|#&)"""), "")
            val step1 = String(android.util.Base64.decode(stripped, android.util.Base64.DEFAULT), Charsets.UTF_8)
            val shifted = buildString(step1.length) {
                for (c in step1) append((c.code - 3).toChar())
            }.reversed()
            val decoded = String(android.util.Base64.decode(shifted, android.util.Base64.DEFAULT), Charsets.UTF_8)
            val json = JSONObject(decoded)
            val origin = runCatching {
                java.net.URI(finalUrl).let { "${it.scheme}://${it.host}" }
            }.getOrDefault("https://voe.sx")
            val linkHeaders = mapOf(
                "Referer" to "$origin/",
                "Origin" to origin,
                "Accept" to "*/*"
            )
            var emitted = false
            val hls = json.optString("source").takeIf { it.startsWith("http") }
            if (hls != null) {
                val hasSplit = runCatching {
                    app.get(hls, headers = linkHeaders, timeout = 6L).text
                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                }.getOrDefault(false)
                if (hasSplit) {
                    callback(newExtractorLink("VOE", "VOE", hls, type = ExtractorLinkType.M3U8) {
                        this.referer = "$origin/"
                        this.headers = linkHeaders
                    })
                } else {
                    M3u8Helper.generateM3u8("VOE", hls, referer = "$origin/", headers = linkHeaders)
                        .filterNot { it.url.contains("iframes-", ignoreCase = true) }
                        .forEach(callback)
                }
                emitted = true
            }
            val mp4 = json.optString("direct_access_url").takeIf { it.startsWith("http") }
            if (mp4 != null) {
                callback(newExtractorLink("VOE MP4", "VOE MP4", mp4, type = ExtractorLinkType.VIDEO) {
                    this.quality = Qualities.P720.value
                    this.referer = "$origin/"
                    this.headers = linkHeaders
                })
                emitted = true
            }
            emitted
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun extractStreamHg(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val code = Regex("""/(?:e|embed|d|v)/([A-Za-z0-9_-]+)""")
            .find(embedUrl)?.groupValues?.getOrNull(1)
        val candidates = if (code != null) {
            listOf(
                "https://vibuxer.com/e/$code",
                "https://ghbrisk.com/e/$code",
                embedUrl
            ).distinct()
        } else {
            listOf(embedUrl)
        }
        for (candidate in candidates) {
            if (extractPackedMedia(candidate, refererUrl, callback, sourceLabel = "StreamHG")) {
                return true
            }
        }
        return false
    }

    private suspend fun extractPackedMedia(
        embedUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit,
        sourceLabel: String = name
    ): Boolean {
        val html = runCatching { fetchText(embedUrl, mapOf("Referer" to refererUrl)) }.getOrNull() ?: return false
        val combined = buildString {
            append(html)
            Regex("""eval\(function\(p,a,c,k,e,[dr]\)\{[\s\S]*?\.split\('\|'\)(?:,0,\{\})?\)\)""")
                .findAll(html).forEach { m ->
                    unpackPacker(m.value)?.let { append('\n').append(it) }
                }
        }.replace("\\/", "/")
        val origin = runCatching {
            java.net.URI(embedUrl).let { "${it.scheme}://${it.host}" }
        }.getOrDefault(embedUrl)
        val urls = Regex("""https?://[^"'\\\s<>]+?(?:\.m3u8|\.mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
            .findAll(combined).map { it.value }
            .filterNot {
                val lower = it.lowercase()
                lower.contains("test-videos.co.uk") ||
                    lower.contains("bigbuckbunny") ||
                    lower.contains("iframes-")
            }
            .distinct().take(4).toList()
        if (urls.isEmpty()) return false
        val reqHeaders = if (sourceLabel.equals("EarnVid", ignoreCase = true)) {
            // dramyios-cdn lebih cepat tanpa header Origin (terukur 3.8x lebih ngebut).
            mapOf(
                "Referer" to "$origin/",
                "User-Agent" to defaultUa,
                "Accept" to "*/*"
            )
        } else {
            mapOf(
                "Referer" to "$origin/",
                "Origin" to origin,
                "User-Agent" to defaultUa,
                "Accept" to "*/*"
            )
        }
        var emitted = false
        for (url in urls) {
            if (url.contains(".m3u8", true)) {
                val hasSplit = runCatching {
                    app.get(url, headers = reqHeaders, timeout = 6L).text
                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                }.getOrDefault(false)
                if (hasSplit) {
                    callback(newExtractorLink(sourceLabel, sourceLabel, url, type = ExtractorLinkType.M3U8) {
                        this.referer = "$origin/"
                        this.headers = reqHeaders
                    })
                    emitted = true
                } else {
                    val links = runCatching {
                        M3u8Helper.generateM3u8(sourceLabel, url, referer = "$origin/", headers = reqHeaders)
                            .filterNot { it.url.contains("iframes-", ignoreCase = true) }
                    }.getOrDefault(emptyList())
                    if (links.isNotEmpty()) {
                        links.forEach(callback)
                        emitted = true
                    }
                }
            } else {
                callback(newExtractorLink(sourceLabel, sourceLabel, url, type = ExtractorLinkType.VIDEO) {
                    this.quality = Qualities.Unknown.value
                    this.referer = "$origin/"
                    this.headers = reqHeaders
                })
                emitted = true
            }
        }
        return emitted
    }

    private fun unpackPacker(packed: String): String? {
        val match = Regex(
            """\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(packed) ?: return null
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

    private fun base64UrlDecode(str: String): ByteArray {
        var s = str.trim().replace('-', '+').replace('_', '/')
        val pad = s.length % 4
        if (pad > 0) {
            s += "=".repeat(4 - pad)
        }
        return android.util.Base64.decode(s, android.util.Base64.DEFAULT)
    }

    private suspend fun extractByse(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val domain = Regex("""https?://([^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
            val code = Regex("""/e/([a-zA-Z0-9_-]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
            val candidates = listOf(
                "https://$domain/api/videos/$code/",
                "https://$domain/api/videos/$code",
                "https://$domain/api/videos/$code/playback"
            )
            var json: JSONObject? = null
            for (apiUrl in candidates) {
                val resp = runCatching {
                    fetchText(
                        apiUrl,
                        mapOf(
                            "Referer" to embedUrl,
                            "Origin" to "https://$domain",
                            "User-Agent" to defaultUa,
                            "Accept" to "application/json, text/plain, */*"
                        )
                    ).trim()
                }.getOrNull().orEmpty()
                val parsed = runCatching { JSONObject(resp) }.getOrNull()
                if (parsed?.optJSONObject("playback") != null) {
                    json = parsed
                    break
                }
            }
            if (json == null) return false
            val playback = json.optJSONObject("playback") ?: return false
            val ivStr = playback.optString("iv").ifBlank { return false }
            val payloadStr = playback.optString("payload").ifBlank { return false }
            val version = playback.optString("version").toIntOrNull() ?: 1
            val keyParts = playback.optJSONArray("key_parts") ?: return false
            if (keyParts.length() < 30) return false

            val idx1 = version
            val idx2 = 31 - version
            if (idx1 < 1 || idx1 > keyParts.length() || idx2 < 1 || idx2 > keyParts.length()) return false

            val part1 = keyParts.getString(idx1 - 1)
            val part2 = keyParts.getString(idx2 - 1)

            val keyBytes = base64UrlDecode(part1) + base64UrlDecode(part2)
            val ivBytes = base64UrlDecode(ivStr)
            val payloadBytes = base64UrlDecode(payloadStr)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val keySpec = SecretKeySpec(keyBytes, "AES")
            val gcmSpec = GCMParameterSpec(128, ivBytes)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            val decryptedBytes = cipher.doFinal(payloadBytes)
            val decryptedJson = JSONObject(String(decryptedBytes, Charsets.UTF_8))

            val sources = decryptedJson.optJSONArray("sources") ?: return false
            for (i in 0 until sources.length()) {
                val source = sources.getJSONObject(i)
                val m3u8Url = source.optString("url").ifBlank { null } ?: continue
                val label = source.optString("label", "1080p")
                val quality = when {
                    label.contains("1080") -> Qualities.P1080.value
                    label.contains("720") -> Qualities.P720.value
                    label.contains("480") -> Qualities.P480.value
                    label.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }

                val streamHeaders = mapOf(
                    "Referer" to "https://$domain/",
                    "Origin" to "https://$domain",
                    "User-Agent" to defaultUa,
                    "Accept" to "*/*"
                )
                val hasSplitAudio = runCatching {
                    app.get(m3u8Url, headers = streamHeaders, timeout = 6L).text
                        .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                }.getOrDefault(false)
                val links = if (hasSplitAudio) emptyList() else try {
                    M3u8Helper.generateM3u8(
                        "Byse",
                        m3u8Url,
                        "https://$domain/",
                        headers = streamHeaders
                    ).filterNot { it.url.contains("iframes-", ignoreCase = true) }
                } catch (_: Exception) {
                    emptyList()
                }

                if (links.isNotEmpty()) {
                    links.forEach(callback)
                } else {
                    callback(
                        newExtractorLink(
                            "Byse",
                            "Byse $label",
                            m3u8Url,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.quality = quality
                            this.referer = "https://$domain/"
                            this.headers = streamHeaders
                        }
                    )
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun extractUpns(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val hashId = if (embedUrl.contains("#")) {
                embedUrl.substringAfter("#", "").substringBefore("&").trim()
            } else {
                embedUrl.substringAfterLast("/").substringBefore("?").trim()
            }
            if (hashId.isBlank()) return false

            val domain = Regex("""https?://([^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
            val apiUrl = "https://$domain/api/v1/video?id=$hashId"

            val hexResp = fetchText(
                apiUrl,
                mapOf(
                    "Referer" to "https://$domain/",
                    "Accept" to "application/json, text/plain, */*"
                )
            ).trim()

            if (hexResp.isBlank() || hexResp.length % 32 != 0) return false

            val decryptedJson = decryptAes128Cbc(hexResp, "kiemtienmua911ca", "1234567890oiuytr") ?: return false
            val json = JSONObject(decryptedJson)
            val masterM3u8 = json.optString("cfNative").ifBlank { null } ?: json.optString("source").ifBlank { null } ?: return false

            val streamHeaders = mapOf(
                "Referer" to "https://$domain/",
                "Origin" to "https://$domain",
                "User-Agent" to defaultUa,
                "Accept" to "*/*"
            )
            val hasSplitAudio = runCatching {
                app.get(masterM3u8, headers = streamHeaders, timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val links = if (hasSplitAudio) emptyList() else try {
                M3u8Helper.generateM3u8(
                    "UPNShare",
                    masterM3u8,
                    "https://$domain/",
                    headers = streamHeaders
                ).filterNot { it.url.contains("iframes-", ignoreCase = true) }
            } catch (_: Exception) {
                emptyList()
            }

            if (links.isNotEmpty()) {
                links.forEach(callback)
            } else {
                callback(
                    newExtractorLink(
                        "UPNShare",
                        "UPNShare HLS",
                        masterM3u8,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "https://$domain/"
                        this.headers = streamHeaders
                    }
                )
            }

            true
        } catch (_: Exception) {
            false
        }
    }

    private fun decryptAes128Cbc(hex: String, keyStr: String, ivStr: String): String? {
        return try {
            val key = keyStr.toByteArray(Charsets.UTF_8)
            val iv = ivStr.toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))

            val cipherBytes = ByteArray(hex.length / 2)
            for (i in 0 until hex.length step 2) {
                cipherBytes[i / 2] = hex.substring(i, i + 2).toInt(16).toByte()
            }
            val decryptedBytes = cipher.doFinal(cipherBytes)
            String(decryptedBytes, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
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
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = SecretKeySpec(keyBytes, "AES")
            val ivSpec = IvParameterSpec(ivBytes)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val decryptedBytes = cipher.doFinal(mediaBytes)
            val decryptedJsonStr = String(decryptedBytes, Charsets.UTF_8)

            val mediaObj = JSONObject(decryptedJsonStr)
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
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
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

    private suspend fun callDecAbyss(payload: String): JSONObject? {
        val decRes = runCatching {
            app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(JSONObject().put("text", payload).toString()),
                timeout = 10L
            ).text
        }.getOrNull().orEmpty()
        if (decRes.isBlank()) return null
        return runCatching { JSONObject(decRes) }.getOrNull()
    }

    private suspend fun extractAbyss(
        embedUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val areq = fetchText(
                embedUrl.replace("playhydrax.com", "abyssplayer.com"),
                mapOf("Referer" to refererUrl)
            )

            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            // Fail fast bila timeout (enc-dec.app sedang fluktuatif); hanya coba payload
            // tersanitasi bila server menjawab HTTP tapi status != 200 (kasus source tanpa sub).
            var decJson = callDecAbyss(enc) ?: return false
            var result = decJson.optJSONObject("result")
            if (result == null || decJson.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc) ?: return false
                decJson = callDecAbyss(sanitizedEnc) ?: return false
                result = decJson.optJSONObject("result")
            }
            if (result == null) return false
            val sources = result.optJSONArray("sources") ?: return false

            val parsed = mutableListOf<Triple<String, Int, String>>() // url, quality, codec
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type")
                val codec = srcObj.optString("codec").lowercase()
                val q = when {
                    type.contains("2160") -> Qualities.P2160.value
                    type.contains("1440") -> Qualities.P1440.value
                    type.contains("1080") -> Qualities.P1080.value
                    type.contains("720") -> Qualities.P720.value
                    type.contains("480") -> Qualities.P480.value
                    type.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                parsed.add(Triple(srcUrl, q, codec))
            }
            if (parsed.isEmpty()) return false
            // Utamakan H264 di atas AV1 pada resolusi yang sama agar tidak patah-patah di HP Android.
            parsed.sortedWith(
                compareByDescending<Triple<String, Int, String>> { it.third != "av1" }
                    .thenByDescending { it.second }
            ).forEach { (srcUrl, q, codec) ->
                val qLabel = when (q) {
                    Qualities.P2160.value -> "2160p"
                    Qualities.P1440.value -> "1440p"
                    Qualities.P1080.value -> "1080p"
                    Qualities.P720.value -> "720p"
                    Qualities.P480.value -> "480p"
                    Qualities.P360.value -> "360p"
                    else -> "Auto"
                }
                val codecSuffix = codec.uppercase().takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
                callback(
                    newExtractorLink(
                        "HydraX",
                        "HydraX $qLabel$codecSuffix",
                        srcUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = q
                        this.referer = "https://abyssplayer.com/"
                        // JANGAN kirim header Origin ke sssrr.org/sora/...: server menjawab HTTP 404!
                        this.headers = mapOf(
                            "Referer" to "https://abyssplayer.com/",
                            "Accept" to "*/*",
                            "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
                        )
                    }
                )
            }
            true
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
