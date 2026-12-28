package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

// Plugin Rebahin menunjuk REBAHIN21 (rebahin21.media, tema Muvipro WordPress).
// Katalog situs ditampilkan apa adanya, tanpa penyaringan kategori.
class Rebahin : MainAPI() {
    override var mainUrl = "https://rebahin21.media"
    override var name = "Rebahin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Anime)

    private val headers
        get() = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    private val cfKiller = CloudflareKiller()

    // CloudflareKiller tidak aman untuk permintaan paralel ke host yang
    // sama (13 baris beranda dimuat bersamaan), jadi jalur killer
    // selalu diserialkan. Jalur biasa dicoba dulu: bila tidak ada
    // challenge, WebView tidak perlu dibuka sama sekali.
    private val cfMutex = Mutex()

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

    // Cookie clearance hanya relevan untuk host yang sama; host lain
    // (domain embed) selalu jalur biasa langsung.
    private fun hasClearanceFor(url: String): Boolean {
        val host = hostOf(url)
        if (host.isBlank()) return false
        return cfKiller.savedCookies[host]?.isNotEmpty() == true
    }

    private suspend fun fetchText(
        url: String,
        reqHeaders: Map<String, String> = headers,
        postData: Map<String, String>? = null
    ): String {
        suspend fun plain(): String = if (postData == null) {
            app.get(url, headers = reqHeaders, timeout = 20L).text
        } else {
            app.post(url, headers = reqHeaders, data = postData, timeout = 20L).text
        }
        suspend fun killer(): String = cfMutex.withLock {
            // Cek ulang clearance di dalam mutex: coroutine lain mungkin
            // baru saja menyelesaikan challenge selagi menunggu giliran,
            // dan permintaan ini tetap lewat killer agar cookie ikut.
            hasClearanceFor(url)
            // Cookie clearance terikat UA WebView; UA desktop kustom
            // di jalur killer membuat clearance tidak diakui.
            val killerHeaders = reqHeaders.filterKeys {
                !it.equals("User-Agent", ignoreCase = true)
            }
            if (postData == null) {
                app.get(url, headers = killerHeaders, interceptor = cfKiller, timeout = 20L).text
            } else {
                app.post(
                    url, headers = killerHeaders, data = postData,
                    interceptor = cfKiller, timeout = 20L
                ).text
            }
        }
        if (hostOf(url) != hostOf(mainUrl)) return plain()
        if (hasClearanceFor(url)) {
            val solved = killer()
            if (!isChallenge(solved)) return solved
            // Sudah challenge walau lewat killer: jangan ulangi killer
            // lagi (timeout menumpuk), laporkan apa adanya.
            throw ErrorLoadingException("Rebahin masih tertahan verifikasi Cloudflare. Coba lagi sebentar lagi.")
        }
        val plainText = try {
            plain()
        } catch (_: Exception) {
            null
        }
        if (!plainText.isNullOrBlank() && !isChallenge(plainText)) return plainText
        val solved = killer()
        if (isChallenge(solved)) {
            throw ErrorLoadingException("Rebahin masih tertahan verifikasi Cloudflare. Coba lagi sebentar lagi.")
        }
        return solved
    }

    private suspend fun fetchDoc(url: String): Document =
        Jsoup.parse(fetchText(url), url)

    override val mainPage = mainPageOf(
        "" to "Upload Terbaru",
        "category/movie/" to "Film",
        "category/serial-tv/" to "Serial TV",
        "category/box-office/" to "Box Office",
        "country/indonesia/" to "Film Indonesia",
        "country/korea/" to "Drama Korea",
        "category/anime/" to "Anime",
        "category/donghua/" to "Donghua",
        "category/semi/" to "Semi",
        "category/vivamax/" to "Vivamax",
        "category/bokep-indo/" to "Bokep Indo",
        "category/jav-sub-indo/" to "JAV Sub Indo",
        "category/hentai/" to "Hentai"
    )

    private fun pageUrl(data: String, page: Int): String {
        val pagePart = if (page <= 1) "" else "page/$page/"
        return "$mainUrl/$data$pagePart"
    }

    private val cardSelector = "article.item-infinite, article.item"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetchDoc(pageUrl(request.data, page))
        val items = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$q")
        val results = doc.select(cardSelector).mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }
        // Kartu episode (/eps/) dari series yang sama tampil berulang;
        // dedupe berdasarkan judul bersih tanpa penanda episode/musim.
        // Kartu series (/tv/) lebih diutamakan daripada kartu episode.
        fun dedupeKey(item: SearchResponse): String {
            val base = item.name
                .replace(
                    Regex("""\b(?:episode|eps?|season)\s*\d+.*$""", RegexOption.IGNORE_CASE),
                    ""
                )
                .lowercase()
                .replace(Regex("""[^a-z0-9]+"""), " ")
                .trim()
            return if (item.url.contains("/eps/") || item.url.contains("/tv/")) {
                "series|$base"
            } else {
                "url|${item.url}"
            }
        }
        val bestByKey = mutableMapOf<String, Int>()
        results.forEachIndexed { index, item ->
            val key = dedupeKey(item)
            val current = bestByKey[key]
            if (current == null) {
                bestByKey[key] = index
            } else if (results[current].url.contains("/eps/") &&
                !item.url.contains("/eps/")
            ) {
                bestByKey[key] = index
            }
        }
        val kept = bestByKey.values.toSet()
        val deduped = results.filterIndexed { index, _ -> index in kept }
        // Urutan situs kadang menaruh hasil yang judulnya tidak
        // mengandung kata pencarian di atas. Dahulukan judul persis,
        // lalu judul berawalan kueri, lalu judul mengandung semua
        // kata kueri; urutan asli dipertahankan di dalam kelompok.
        fun norm(text: String): String = text.lowercase()
            .replace(Regex("""[^a-z0-9]+"""), " ").trim()
        val wanted = norm(query.trim())
        val wantedWords = wanted.split(" ").filter { it.isNotBlank() }
        fun rank(item: SearchResponse): Int {
            val title = norm(item.name)
            return when {
                wanted.isBlank() -> 0
                title == wanted -> 0
                title.startsWith("$wanted ") -> 1
                wantedWords.all { word -> title.split(" ").contains(word) } -> 2
                wanted in title -> 3
                else -> 4
            }
        }
        return deduped.withIndex()
            .sortedWith(compareBy({ rank(it.value) }, { it.index }))
            .map { it.value }
    }

    private fun cleanPoster(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.replace(Regex("""-\d+x\d+(?=\.(?:jpg|jpeg|png|webp))""", RegexOption.IGNORE_CASE), "")
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^(?:Permalink (?:ke|to):|Nonton(?: Film)?)\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Sub(?:title)?\s*Indo(?:nesia)?.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*[-–]?\s*Season\s*\d+\b.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '–')
    }

    private fun Element.imageUrl(): String? {
        val src = attr("data-src").ifBlank { attr("data-lazy-src") }.ifBlank { attr("src") }
        return cleanPoster(fixUrlNull(src))
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val linkEl = element.selectFirst("h2.entry-title a, .entry-title a, .content-thumbnail a") ?: return null
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        if (!href.contains("rebahin21", ignoreCase = true)) return null

        val rawTitle = element.selectFirst(".entry-title a")?.text()?.trim()?.ifBlank { null }
            ?: linkEl.attr("title").trim().ifBlank { null }
            ?: return null
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.selectFirst(".content-thumbnail img, img")?.imageUrl()
        val score = element.selectFirst(".gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        // Tahun dari judul mentah: judul bersih sudah membuang (yyyy).
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val quality = element.selectFirst(".gmr-quality-item a, .gmr-quality-item")?.text()?.trim()
        val isSeries = href.contains("/tv/") || href.contains("/eps/") ||
            element.selectFirst(".gmr-numbeps") != null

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
                if (!quality.isNullOrBlank()) addQuality(quality)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var doc = fetchDoc(url)

        // Halaman episode menaut balik ke halaman series-nya; muat series agar semua episode tampil.
        if (url.contains("/eps/")) {
            doc.selectFirst(".gmr-listseries a[href*='/tv/']")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?.let { seriesUrl ->
                    runCatching { fetchDoc(seriesUrl) }.getOrNull()
                }
                ?.let { doc = it }
        }

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim() ?: name
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("figure.pull-left img, .gmr-movie-data img")?.imageUrl()
            ?: cleanPoster(doc.selectFirst("meta[property='og:image']")?.attr("content"))
        // Sinopsis hanya dari blok sinopsis artikel judul ini, bukan
        // dari blok rekomendasi/terkait yang memuat judul lain.
        val synopsisBlock = doc.selectFirst(
            "article .entry-content[itemprop=description], " +
                ".gmr-single-content .entry-content, main .entry-content, " +
                ".entry-content[itemprop=description]"
        ) ?: doc.select(".entry-content").firstOrNull { block ->
            block.parents().none {
                it.className().contains("related", true) ||
                    it.className().contains("recommend", true)
            }
        }
        val plot = synopsisBlock?.select("p")
            ?.filter { p ->
                p.parents().none {
                    it.className().contains("related", true) ||
                        it.className().contains("recommend", true)
                }
            }
            ?.map { it.text().trim() }
            ?.firstOrNull {
                it.length >= 30 &&
                    !it.startsWith("Download", ignoreCase = true) &&
                    !it.contains("Rekomendasi", ignoreCase = true)
            }
            ?.replace(Regex("""\s*Oleh:\s*\S+\s*$"""), "")?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
        val score = doc.selectFirst("[itemprop='ratingValue']")?.text()?.trim()?.toDoubleOrNull()

        // Baris metadata Muvipro: "Genre: ...", "Tahun: ...", "Durasi: ...", "Direksi: ...", "Pemain: ..."
        fun metaLine(label: String): String? = doc.select(".gmr-moviedata")
            .map { it.text().trim() }
            .firstOrNull { it.startsWith(label, ignoreCase = true) }
            ?.substringAfter(":")?.trim()?.ifBlank { null }

        val year = metaLine("Tahun")?.let { Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        // "Serial TV" adalah kategori, bukan genre.
        fun cleanTags(raw: List<String>): List<String> = raw
            .filter { it.isNotBlank() }
            .filterNot { Regex("""(?i)^serial\s*tv$""").matches(it) }
            .distinct()
        val tags = metaLine("Genre")?.split(",")?.map { it.trim() }
            ?.let { cleanTags(it) }?.takeIf { it.isNotEmpty() }
            ?: cleanTags(
                doc.select(".gmr-moviedata a[href*='/category/']")
                    .map { it.text().trim() }
            )
        val castNames = metaLine("Pemain")?.split(",")?.map { it.trim() }
            ?.filter { it.isNotBlank() }?.distinct() ?: emptyList()
        // Muvipro menulis sutradara sebagai "Direksi:".
        val directorNames = (metaLine("Direksi") ?: metaLine("Sutradara")
            ?: metaLine("Director"))
            ?.split(",")?.map { it.trim() }
            ?.filter { it.isNotBlank() }?.distinct() ?: emptyList()
        val actorsData = (
            directorNames.map {
                ActorData(actor = Actor(it, null), roleString = "Sutradara")
            } + castNames.filterNot { it in directorNames }
                .map { ActorData(actor = Actor(it, null)) }
            ).distinctBy { it.actor.name }.take(25)
        val duration = parseDuration(metaLine("Durasi"))
        val trailer = doc.select("a.gmr-trailer-popup[href], a[href*='youtube.com/watch'], a[href*='youtu.be/']")
            .firstNotNullOfOrNull { el ->
                Regex("""(?:youtube\.com/(?:watch\?v=|embed/|shorts/)|youtu\.be/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])""")
                    .find(el.attr("href"))?.groupValues?.getOrNull(1)
            }?.let { "https://www.youtube.com/watch?v=$it" }
        val recommendations = doc.select(".gmr-related-title")
            .firstOrNull()?.let { relatedTitle ->
                var container: Element? = relatedTitle.parent()
                var found: List<Element> = emptyList()
                while (container != null && found.isEmpty()) {
                    found = container.select(cardSelector)
                    container = container.parent()
                }
                found
            }?.mapNotNull { toSearchResponse(it) }
            ?.distinctBy { it.url }
            ?.filterNot { it.url.trimEnd('/') == url.trimEnd('/') }
            ?: emptyList()

        val episodeLinks = doc.select(".gmr-listseries a[href*='/eps/']")
        val isSeries = url.contains("/tv/") || url.contains("/eps/") || episodeLinks.isNotEmpty()

        val response = if (isSeries) {
            val episodes = episodeLinks.mapIndexedNotNull { index, a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapIndexedNotNull null
                val label = a.text().trim()
                val sMatch = Regex("""S(\d+)\s*Eps?\s*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                val urlMatch = Regex("""season-(\d+)-episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)
                newEpisode(epUrl) {
                    this.name = label.ifBlank { "Episode ${index + 1}" }
                    this.season = sMatch?.groupValues?.get(1)?.toIntOrNull()
                        ?: urlMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    this.episode = sMatch?.groupValues?.get(2)?.toIntOrNull()
                        ?: urlMatch?.groupValues?.get(2)?.toIntOrNull() ?: (index + 1)
                }
            }.ifEmpty { listOf(newEpisode(url) { this.name = "Episode 1"; this.season = 1; this.episode = 1 }) }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                if (actorsData.isNotEmpty()) this.actors = actorsData
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
                if (actorsData.isNotEmpty()) this.actors = actorsData
                addTrailer(trailer)
                score?.let { this.score = Score.from10(it) }
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries)
        return response
    }

    // "152 Min", "1 hr. 10 min" -> menit.
    private fun parseDuration(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val hours = Regex("""(\d+)\s*(?:hr|jam|h)\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*(?:mins?|menit|m)\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
    }

    // Server putar dimuat via AJAX Muvipro: POST admin-ajax.php
    // action=muvipro_player_content&tab=pN&post_id=<id> -> HTML iframe embed.
    private suspend fun fetchEmbeds(data: String): List<String> {
        val doc = fetchDoc(data)
        val embeds = linkedSetOf<String>()
        doc.select("#muvipro_player_content_id iframe, .gmr-embed-responsive iframe")
            .mapNotNull { fixUrlNull(it.attr("src").ifBlank { it.attr("data-src") }) }
            .filter { it.startsWith("http") && !it.contains("youtube.com") }
            .forEach { embeds.add(it) }

        val postId = doc.selectFirst(".muvipro_player_content")?.attr("data-id")?.ifBlank { null }
            ?: Regex("""post-(\d+)""").find(doc.body()?.attr("class").orEmpty())?.groupValues?.getOrNull(1)
        val tabs = doc.select(".muvipro-player-tabs a[href^='#p']")
            .map { it.attr("href").removePrefix("#") }
            .filter { it.matches(Regex("""p\d+""")) }
            .distinct()
            .ifEmpty { listOf("p1", "p2", "p3") }

        if (postId != null) {
            for (tab in tabs) {
                try {
                    val html = fetchText(
                        "$mainUrl/wp-admin/admin-ajax.php",
                        reqHeaders = headers + mapOf(
                            "Content-Type" to "application/x-www-form-urlencoded",
                            "X-Requested-With" to "XMLHttpRequest",
                            "Referer" to data
                        ),
                        postData = mapOf(
                            "action" to "muvipro_player_content",
                            "tab" to tab,
                            "post_id" to postId
                        )
                    )
                    // src iframe kadang tanpa kutip; kutip tidak boleh
                    // wajib atau server abyss/dropload hilang.
                    Regex("""<iframe[^>]+src=["']?([^"'\s>]+)""", RegexOption.IGNORE_CASE)
                        .findAll(html)
                        .map { it.groupValues[1].replace("&amp;", "&") }
                        .filter { it.startsWith("http") && !it.contains("youtube.com") }
                        .forEach { embeds.add(it) }
                } catch (e: ErrorLoadingException) {
                    // Error Cloudflare diteruskan apa adanya, tidak
                    // ditelan jadi daftar embed kosong/false.
                    if (e.message?.contains("Cloudflare", true) == true) throw e
                } catch (_: Exception) {
                }
            }
        }
        return embeds.toList()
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

            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            val jsonPayload = JSONObject().put("text", enc).toString()
            var decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(jsonPayload),
                timeout = 10L
            ).text

            var decJson = JSONObject(decRes)
            var result = decJson.optJSONObject("result")
            if (result == null || decJson.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) {
                    val sanitizedPayload = JSONObject().put("text", sanitizedEnc).toString()
                    decRes = app.post(
                        "https://enc-dec.app/api/dec-abyss",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/json",
                            "Origin" to "https://playhydrax.com",
                            "Referer" to "https://playhydrax.com/"
                        ),
                        json = JsonAsString(sanitizedPayload),
                timeout = 10L
                    ).text
                    decJson = JSONObject(decRes)
                    result = decJson.optJSONObject("result")
                }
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

    private suspend fun extractVidhide(url: String, callback: (ExtractorLink) -> Unit) {
        try {
            val html = app.get(url, referer = "$mainUrl/").text
            val packed = Regex(
                """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)\s*\{[\s\S]*?\}\s*\(\s*'((?:[^'\\]|\\.)*+)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'([^']+)'\s*\.split\s*\(\s*'\|\s*'\s*\)\s*\)""",
                RegexOption.IGNORE_CASE
            ).find(html) ?: return

            val encoded = packed.groupValues[1]
            val radix = packed.groupValues[2].toIntOrNull() ?: return
            val count = packed.groupValues[3].toIntOrNull() ?: return
            val dictStr = packed.groupValues[4]
            val dictionary = dictStr.split("|")

            var result = encoded
            for (i in (count - 1) downTo 0) {
                val replacement = dictionary.getOrNull(i)
                if (!replacement.isNullOrEmpty()) {
                    val word = i.toString(radix)
                    result = result.replace(Regex("\\b" + Regex.escape(word) + "\\b"), replacement)
                }
            }

            val m3u8Url = Regex("""['"]file['"]\s*:\s*['"]((?:[^'"]|\\.)*+)['"]""").find(result)?.groupValues?.getOrNull(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(result)?.value ?: return

            val hasSplitAudio = runCatching {
                app.get(m3u8Url, headers = mapOf("Referer" to url), timeout = 6L).text
                    .contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }.getOrDefault(false)
            val links = if (hasSplitAudio) emptyList() else M3u8Helper.generateM3u8(
                source = "VidHide",
                streamUrl = m3u8Url,
                referer = url,
                headers = mapOf("Referer" to url)
            ).filterNot { it.url.contains("iframes-", ignoreCase = true) }
            if (links.isNotEmpty()) {
                links.forEach { callback(it) }
            } else {
                callback.invoke(
                    newExtractorLink("VidHide", "VidHide", m3u8Url) {
                        this.referer = url
                        this.type = ExtractorLinkType.M3U8
                    }
                )
            }
        } catch (_: Exception) { }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Gagal mengambil embed dilaporkan jujur sebagai false,
        // kecuali tertahan Cloudflare: error itu diteruskan apa
        // adanya, tidak ditelan jadi false generik.
        val embeds = try {
            fetchEmbeds(data)
        } catch (e: ErrorLoadingException) {
            if (e.message?.contains("Cloudflare", true) == true) throw e
            return false
        } catch (_: Exception) {
            return false
        }
        if (embeds.isEmpty()) return false
        // Server abyss/hydrax paling bisa diandalkan: coba duluan.
        fun isAbyss(embed: String): Boolean =
            embed.contains("abyssplayer") || embed.contains("hydrax") ||
                embed.contains("abysscdn") || embed.contains("playhydrax")
        val ordered = embeds.sortedByDescending { isAbyss(it) }
        // Link/subtitle yang sama dari server berbeda hanya dikirim
        // sekali.
        var foundCount = 0
        val seenLinks = mutableSetOf<String>()
        val counting: (ExtractorLink) -> Unit = { link ->
            if (seenLinks.add(link.url)) {
                foundCount++
                callback(link)
            }
        }
        val seenSubtitles = mutableSetOf<String>()
        val dedupSubtitles: (SubtitleFile) -> Unit = { subtitle ->
            if (seenSubtitles.add(subtitle.url)) subtitleCallback(subtitle)
        }
        // Berhenti sesudah abyss sukses; server lain maks 2 yang
        // sukses. Server yang gagal tidak dihitung, server
        // berikutnya tetap dicoba.
        var successfulServers = 0
        for (embed in ordered) {
            if (successfulServers >= 2) break
            val before = foundCount
            try {
                when {
                    embed.contains("abyssplayer") || embed.contains("hydrax") || embed.contains("abysscdn") ->
                        extractAbyss(embed, data, dedupSubtitles, counting)
                    embed.contains("morencius") || embed.contains("minochinos") ||
                        embed.contains("vidhide") || embed.contains("luplaylu") ->
                        extractVidhide(embed, counting)
                    else -> loadExtractor(embed, data, dedupSubtitles, counting)
                }
            } catch (e: ErrorLoadingException) {
                if (e.message?.contains("Cloudflare", true) == true) {
                    if (foundCount == 0) throw e
                    break
                }
            } catch (_: Exception) {
            }
            if (foundCount > before) {
                successfulServers++
                if (isAbyss(embed)) break
            }
        }
        return foundCount > 0
    }
}
