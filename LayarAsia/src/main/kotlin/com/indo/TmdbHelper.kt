package com.indo

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TrailerData
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Suntikan metadata TMDB bersama untuk plugin Nonton Indo.
 *
 * Aturan pencocokan ketat (film A tidak boleh berisi film B):
 * kandidat TMDB hanya dipakai bila judul ternormalisasi sama persis
 * dengan judul situs (atau judul aslinya) DAN tahunnya cocok bila
 * tahun situs diketahui (selisih 1 tahun ditoleransi hanya untuk
 * series (!isMovie) dan hanya bila kandidat judul-persisnya tunggal,
 * karena tahun musim bisa beda dari tahun tayang pertama; untuk film
 * tahun harus sama persis). Ragu = tidak menempel apa pun.
 *
 * Hanya mengisi field yang kosong/miskin, tidak menimpa data situs
 * yang sudah bagus, dan tidak menyentuh jalur putar.
 *
 * Kunci API di bawah adalah kunci yang sama dengan yang sudah ada di
 * repo asal (LayarAsia) dan bawaan CloudStream, bukan kunci pribadi.
 * Ganti satu baris ini bila suatu saat memakai kunci khusus.
 */
data class TmdbMetadata(
    val tmdbId: Int,
    val title: String?,
    val plot: String?,
    val posterUrl: String?,
    val backgroundPosterUrl: String?,
    val voteAverage: Double,
    val actors: List<ActorData>,
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val duration: Int? = null,
    val director: String? = null,
    val trailerUrl: String? = null,
    val replaceArtwork: Boolean = false,
    val matchedSeason: Int? = null
)

object TmdbHelper {
    private const val API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    private const val BASE_URL = "https://api.themoviedb.org/3"
    private const val IMG_W500 = "https://image.tmdb.org/t/p/w500"
    private const val IMG_W780 = "https://image.tmdb.org/t/p/w780"
    private const val IMG_W1280 = "https://image.tmdb.org/t/p/w1280"

    private val cache = ConcurrentHashMap<String, TmdbMetadata>()
    private val missCache = ConcurrentHashMap.newKeySet<String>()

    /** Isi field kosong pada [response] dari TMDB bila cocok ketat. */
    suspend fun enrich(response: LoadResponse, isMovie: Boolean, hints: List<String> = emptyList()) {
        try {
            val meta = getMetadata(response.name, isMovie, response.year, originHint(hints + response.tags.orEmpty()))
            if (meta == null) {
                // Tidak cocok ketat = jangan tempel apa pun; sinopsis
                // situs yang boilerplate tetap dibuang agar tidak
                // menampilkan teks ngaco/SEO.
                if (isPoorPlot(response.plot)) response.plot = null
                return
            }
            if (isPlaceholder(response.posterUrl) ||
                (meta.replaceArtwork && !meta.posterUrl.isNullOrBlank())
            ) response.posterUrl = meta.posterUrl
            if (isPlaceholder(response.backgroundPosterUrl) ||
                (meta.replaceArtwork && !meta.backgroundPosterUrl.isNullOrBlank())
            ) {
                response.backgroundPosterUrl = meta.backgroundPosterUrl
            }
            // Sinopsis TMDB adalah utama: bila cocok ketat dan
            // sinopsisnya ada, ia menggantikan sinopsis situs.
            // Sinopsis situs hanya cadangan bila TMDB tidak ada;
            // boilerplate situs dibuang walau TMDB kosong.
            if (!meta.plot.isNullOrBlank()) {
                response.plot = meta.plot
            } else if (isPoorPlot(response.plot)) {
                response.plot = null
            }
            if ((response.score == null || response.score == Score.from10(0.0)) &&
                meta.voteAverage > 0
            ) {
                response.score = Score.from10(meta.voteAverage)
            }
            if (response.year == null) response.year = meta.year
            // Tag genre TMDB adalah utama bila cocok ketat: tag
            // situs sering tercampur network/negara/nama pemain
            // judul lain. Ragu (tidak cocok) = tidak menempel.
            if (meta.genres.isNotEmpty()) {
                response.tags = meta.genres
            }
            if (response.duration == null) response.duration = meta.duration
            if (meta.actors.isNotEmpty()) {
                val existingHasPhotos = response.actors.orEmpty().any { !it.actor.image.isNullOrBlank() }
                val tmdbHasPhotos = meta.actors.any { !it.actor.image.isNullOrBlank() }
                if (meta.replaceArtwork || response.actors.isNullOrEmpty() || (!existingHasPhotos && tmdbHasPhotos)) {
                    response.actors = meta.actors
                } else if (!meta.director.isNullOrBlank() &&
                    response.actors.orEmpty().none { it.actor.name == meta.director }
                ) {
                    // Sutradara tetap ditambah walau pemain dari situs.
                    response.actors = response.actors.orEmpty() +
                        ActorData(actor = Actor(meta.director, null), roleString = "Sutradara")
                }
            } else if (!meta.director.isNullOrBlank() &&
                response.actors.orEmpty().none { it.actor.name == meta.director }
            ) {
                response.actors = response.actors.orEmpty() +
                    ActorData(actor = Actor(meta.director, null), roleString = "Sutradara")
            }
            // Cuplikan TMDB adalah utama: trailer situs bisa saja
            // trailer film lain, jadi bila cocok ketat trailer TMDB
            // menggantikannya, bukan sekadar mengisi yang kosong.
            if (!meta.trailerUrl.isNullOrBlank()) {
                response.trailers.clear()
                response.trailers.add(TrailerData(meta.trailerUrl, null, false))
            }
            response.syncData["tmdb"] = meta.tmdbId.toString()
            if (!isMovie && response is TvSeriesLoadResponse) {
                val ms = meta.matchedSeason
                if (ms != null && ms >= 2 && response.episodes.isNotEmpty() &&
                    response.episodes.all { (it.season ?: 1) == 1 }
                ) {
                    response.episodes.forEach { it.season = ms }
                }
                enrichEpisodeList(response.episodes, meta.tmdbId)
            } else if (!isMovie && response is AnimeLoadResponse) {
                val ms = meta.matchedSeason
                for (epList in response.episodes.values) {
                    if (epList.isEmpty()) continue
                    if (ms != null && ms >= 2 && epList.all { (it.season ?: 1) == 1 }) {
                        epList.forEach { it.season = ms }
                    }
                    enrichEpisodeList(epList, meta.tmdbId)
                }
            }
        } catch (_: Exception) {
            // Metadata tambahan tidak boleh menggagalkan load.
        }
    }

    private val posterCache = ConcurrentHashMap<String, String>()

    /**
     * Poster kartu home/search: hanya kartu yang posternya kosong/
     * placeholder (atau, bila [replaceHostContains] diisi, posternya
     * berasal dari host itu — mis. host di balik challenge yang
     * gambarnya ditolak pemuat gambar) yang dicarikan poster TMDB.
     * Pencocokan tetap ketat judul persis + tahun dari nama kartu;
     * ragu = poster lama dipertahankan. Request dibatasi paralel
     * dan total waktunya agar home tidak melambat.
     */
    suspend fun enrichCards(
        items: List<SearchResponse>,
        replaceHostContains: String? = null
    ) {
        val targets = items.filter { item ->
            isPlaceholder(item.posterUrl) ||
                (replaceHostContains != null &&
                    item.posterUrl?.contains(replaceHostContains, ignoreCase = true) == true)
        }.take(24)
        if (targets.isEmpty()) return
        val semaphore = Semaphore(4)
        withTimeoutOrNull(9_000L) {
            coroutineScope {
                targets.map { item ->
                    async {
                        semaphore.withPermit {
                            runCatching {
                                val year = (item as? MovieSearchResponse)?.year
                                    ?: (item as? TvSeriesSearchResponse)?.year ?: Regex("""\b(19\d{2}|20\d{2})\b""")
                                    .find(item.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                val poster = posterFor(
                                    item.name, item.type == TvType.Movie, year
                                )
                                if (!poster.isNullOrBlank()) {
                                    item.posterUrl = poster
                                    item.posterHeaders = null
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private suspend fun posterFor(title: String, isMovie: Boolean, year: Int?): String? {
        val season = if (isMovie) null else
            Regex("""(?i)\bseason\s*(\d{1,2})\b""").find(title)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..30 }
                ?: Regex("""(?i)\bs(\d{1,2})\s*e\d{1,3}\b""").find(title)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..30 }
                ?: Regex("""(?i)(?:^|[\s\-:(])s0*(\d{1,2})(?:$|[\s\-:)])""").find(title)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..30 }
        val clean = cleanTitle(title)
        if (clean.isBlank() || normalize(clean).isBlank()) return null
        val key = "${if (isMovie) "movie" else "tv"}|${normalize(clean)}|${year ?: 0}|s${season ?: 0}"
        posterCache[key]?.let { return it }
        cache["$key|"]?.posterUrl?.let { posterCache[key] = it; return it }
        if (!isMovie && season != null && season >= 2) {
            val sCand = runCatching { seasonCandidate(clean, normalize(clean), season, year, null) }.getOrNull()
            val sPath = sCand?.optString("poster_path")?.ifBlank { null }
            if (validPath(sPath)) {
                val poster = "$IMG_W500$sPath"
                if (posterCache.size > 500) posterCache.clear()
                posterCache[key] = poster
                return poster
            }
        }
        val type = if (isMovie) "movie" else "tv"
        for (language in listOf("en-US", "id-ID")) {
            val yearParam = if (year != null) {
                if (isMovie) "&year=$year" else "&first_air_date_year=$year"
            } else ""
            val url = "$BASE_URL/search/$type?api_key=$API_KEY" +
                "&query=${URLEncoder.encode(clean, "UTF-8")}$yearParam&language=$language"
            val resp = runCatching { app.get(url, timeout = 8L) }.getOrNull() ?: continue
            if (resp.code != 200) continue
            val candidate = pickStrict(
                JSONObject(resp.text).optJSONArray("results"), normalize(clean), year, isMovie
            ) ?: continue
            val path = candidate.optString("poster_path").ifBlank { null } ?: continue
            if (!validPath(path)) continue
            val poster = "$IMG_W500$path"
            if (posterCache.size > 500) posterCache.clear()
            posterCache[key] = poster
            return poster
        }
        return null
    }

    private val seasonCache = ConcurrentHashMap<String, Map<Int, JSONObject>>()

    /**
     * Sinopsis/judul/poster/durasi per episode dari TMDB, dipasang
     * hanya bila nomor season+episode cocok persis. Sinopsis episode
     * TMDB menggantikan punya situs; ragu/beda nomor tidak ditempel.
     * Satu request per season, di-cache per series.
     */
    private suspend fun enrichEpisodeList(episodes: List<Episode>, tmdbId: Int) {
        val seasons = episodes.map { it.season ?: 1 }.distinct()
        for (season in seasons) {
            val byNumber = seasonEpisodes(tmdbId, season) ?: continue
            for (ep in episodes) {
                if ((ep.season ?: 1) != season) continue
                val num = ep.episode ?: continue
                val tmdbEp = byNumber[num] ?: continue
                tmdbEp.str("overview")?.let { ep.description = it }
                tmdbEp.str("name")?.let { ep.name = it }
                tmdbEp.str("still_path")?.let {
                    if (validPath(it)) ep.posterUrl = "$IMG_W500$it"
                }
                tmdbEp.optInt("runtime", 0).takeIf { it > 0 }?.let { ep.runTime = it }
            }
        }
    }

    private suspend fun seasonEpisodes(tmdbId: Int, season: Int): Map<Int, JSONObject>? {
        val key = "$tmdbId|$season"
        seasonCache[key]?.let { return it }
        return try {
            fun parse(text: String): MutableMap<Int, JSONObject> {
                val map = mutableMapOf<Int, JSONObject>()
                val arr = JSONObject(text).optJSONArray("episodes") ?: return map
                for (i in 0 until arr.length()) {
                    val ep = arr.optJSONObject(i) ?: continue
                    val num = ep.optInt("episode_number", 0)
                    if (num > 0) map[num] = ep
                }
                return map
            }
            fun isGenericEpName(epName: String?, num: Int): Boolean =
                epName.isNullOrBlank() || Regex("""(?i)^(?:episode|ep\.?)\s*0*$num$""").matches(epName.trim())

            val idResp = runCatching {
                app.get("$BASE_URL/tv/$tmdbId/season/$season?api_key=$API_KEY&language=id-ID", timeout = 15L)
            }.getOrNull()
            val map = if (idResp != null && idResp.code == 200) parse(idResp.text) else mutableMapOf()
            val needsEn = map.isEmpty() || map.entries.any { (num, ep) ->
                ep.str("overview").isNullOrBlank() ||
                    isGenericEpName(ep.str("name"), num) ||
                    ep.str("still_path").isNullOrBlank() ||
                    ep.optInt("runtime", 0) <= 0
            }
            if (needsEn) {
                val enResp = runCatching {
                    app.get("$BASE_URL/tv/$tmdbId/season/$season?api_key=$API_KEY&language=en-US", timeout = 15L)
                }.getOrNull()
                if (enResp != null && enResp.code == 200) {
                    for ((num, enEp) in parse(enResp.text)) {
                        val cur = map[num]
                        if (cur == null) {
                            map[num] = enEp
                        } else {
                            if (cur.str("overview").isNullOrBlank()) {
                                enEp.str("overview")?.let { cur.put("overview", it) }
                            }
                            if (isGenericEpName(cur.str("name"), num)) {
                                enEp.str("name")?.let { cur.put("name", it) }
                            }
                            if (cur.str("still_path").isNullOrBlank()) {
                                enEp.str("still_path")?.let { cur.put("still_path", it) }
                            }
                            if (cur.optInt("runtime", 0) <= 0) {
                                enEp.optInt("runtime", 0).takeIf { it > 0 }?.let { cur.put("runtime", it) }
                            }
                        }
                    }
                }
            }
            if (map.isEmpty()) return null
            if (seasonCache.size > 200) seasonCache.clear()
            seasonCache[key] = map
            map
        } catch (_: Exception) {
            null
        }
    }

    // Petunjuk negara dari situs (tag network/negara, mis. "South
    // Korea"/"COUPANG TV") membedakan judul sama beda negara:
    // Family Matters Korea (Coupang) vs Family Matters Kuwait.
    private fun originHint(hints: List<String>): String? {
        val text = hints.joinToString(" ").lowercase()
            .replace(Regex("""(?:dubbing|sulih\s+suara|bahasa|teks|audio|sub(?:title)?)\s*[:\-]?\s*(?:indonesia|indo|malay|malaysia|english|inggris)"""), " ")
            .replace(Regex("""(?:indo|malay)\s+(?:dub|sub)"""), " ")
            .replace(Regex("""\bsub\s+id\b"""), " ")
        val rules = listOf(
            Regex("""\b(?:south\s+korea|korea\s+selatan|drama\s+serial\s+korea|serial\s+korea|drama\s+korea|drakor|k-?drama|korean|korea|coupang|ocn|tvn|jtbc|sbs|kbs|mbc|tving|wavve|ena)\b""") to "KR",
            Regex("""\bkuwait\b""") to "KW",
            Regex("""\b(?:japan|japanese|jepang|j-?drama)\b""") to "JP",
            Regex("""\b(?:china|tiongkok|chinese|mandarin|c-?drama)\b""") to "CN",
            Regex("""\b(?:thailand|thai)\b""") to "TH",
            Regex("""\bindonesia\b""") to "ID",
            Regex("""\b(?:united\s+states|amerika)\b""") to "US",
            Regex("""\bunited\s+kingdom\b""") to "GB",
            Regex("""\b(?:philippines|filipina)\b""") to "PH",
            Regex("""\bindia\b""") to "IN",
            Regex("""\btaiwan\b""") to "TW",
            Regex("""\bhong\s+kong\b""") to "HK",
            Regex("""\bmalaysia\b""") to "MY",
            Regex("""\bvietnam\b""") to "VN",
            Regex("""\b(?:turkey|turki)\b""") to "TR"
        )
        return rules.firstOrNull { it.first.containsMatchIn(text) }?.second
    }

    suspend fun getMetadata(
        title: String, isMovie: Boolean, year: Int?, originHint: String? = null
    ): TmdbMetadata? {
        // Musim dari judul situs ("Good Partner Season 2" tahun
        // 2026): tahun situs adalah tahun musim itu, bukan tahun
        // tayang pertama series-nya (2024). Tanpa ini pencocokan
        // tahun gagal total dan metadata tidak pernah menempel.
        val season = if (isMovie) null else
            Regex("""(?i)\bseason\s*(\d{1,2})\b""").find(title)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..30 }
                ?: Regex("""(?i)\bs(\d{1,2})\s*e\d{1,3}\b""").find(title)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..30 }
                ?: Regex("""(?i)(?:^|[\s\-:(])s0*(\d{1,2})(?:$|[\s\-:)])""").find(title)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..30 }
        val cleanTitle = cleanTitle(title)
        // Judul yang ternormalisasi kosong (hanya tanda baca/simbol)
        // tidak boleh dicocokkan: semua kandidat kosong akan terlihat sama.
        if (cleanTitle.isBlank() || normalize(cleanTitle).isBlank()) return null
        val cacheKey = "${if (isMovie) "movie" else "tv"}|${normalize(cleanTitle)}|${year ?: 0}|s${season ?: 0}|${originHint ?: ""}"
        cache[cacheKey]?.let { return it }
        if (cacheKey in missCache) return null

        var result = try {
            fetchMetadata(cleanTitle, isMovie, year, season, originHint)
        } catch (_: Exception) {
            // Kegagalan jaringan/parsing bukan bukti tidak ada kandidat:
            // jangan simpan sebagai miss agar percobaan berikutnya bisa
            // mencoba lagi, bukan terkunci null selamanya.
            return null
        }
        // Fallback khusus serial (!isMovie): bila situs menulis "Part 2",
        // "Class 2", "Vol. 2", atau angka musim di akhir judul tanpa kata
        // "Season" (mis. "Family Matters Part 2 (2026)" vs series Kuwait
        // "Family Matters" 2026 S1), verifikasi dulu lewat season_number == N
        // di TMDB sebelum menerima hasil judul tanpa musim.
        val partMatch = if (!isMovie && season == null) {
            Regex("""(?i)^(.+?)\s+(?:class|part|cour|vol\.?|book|chapter)\s*0*(\d{1,2})\s*$""").find(cleanTitle)
                ?: Regex("""^(.+?)\s+([2-9]|1\d)\s*$""").find(cleanTitle)
        } else null
        if (partMatch != null) {
            val baseTitle = partMatch.groupValues[1].trim().trim('-', ':', ' ')
            val guessedSeason = partMatch.groupValues[2].toIntOrNull()?.takeIf { it in 2..19 }
            if (baseTitle.isNotBlank() && normalize(baseTitle).isNotBlank() && guessedSeason != null) {
                val seasonHit = runCatching {
                    fetchMetadata(baseTitle, false, year, guessedSeason, originHint, requireSeason = true)
                }.getOrNull()
                if (seasonHit != null) result = seasonHit
            }
        }
        if (cache.size > 500) cache.clear()
        if (missCache.size > 500) missCache.clear()
        if (result != null) cache[cacheKey] = result else missCache.add(cacheKey)
        return result
    }

    private suspend fun fetchMetadata(
        title: String,
        isMovie: Boolean,
        year: Int?,
        season: Int? = null,
        originHint: String? = null,
        requireSeason: Boolean = false
    ): TmdbMetadata? {
        val type = if (isMovie) "movie" else "tv"
        val wanted = normalize(title)

        var candidate: JSONObject? = null
        var seasonMatched = false
        // Musim >=2 didahulukan (termasuk saat year == null): judul sama
        // beda negara bisa tayang pertama pada tahun yang sama dengan musim
        // judul ini (Family Matters Kuwait S1 2026 vs Korea S2 2026). Yang
        // benar-benar punya season N (dan cocok tahun bila diketahui) menang.
        if (!isMovie && season != null && season >= 2) {
            candidate = seasonCandidate(title, wanted, season, year, originHint)
            seasonMatched = candidate != null
        }
        if (requireSeason && !seasonMatched) return null
        // Cari di en-US dulu (di id-ID, judul Asia sering dikembalikan
        // dalam aksara Hangul/Hanzi/Thai sehingga gagal dicocokkan ketat),
        // lalu id-ID sebagai cadangan judul Indonesia. Bila en-US sudah
        // menemukan >= 2 kandidat judul-persis yang ambigu (mis. "Tunnel"
        // Korea 2017 vs Indonesia 2019), jangan jatuh ke id-ID supaya
        // judul asing tidak tertukar dengan judul lokal.
        fun exactCount(arr: JSONArray?): Int {
            if (arr == null) return 0
            var count = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (!originMatch(item.optJSONArray("origin_country"), originHint)) continue
                val names = listOfNotNull(
                    item.str("title"), item.str("name"),
                    item.str("original_title"), item.str("original_name")
                )
                if (names.any { normalize(it).isNotBlank() && normalize(it) == wanted }) count++
            }
            return count
        }
        var ambiguousInEn = false
        for (language in if (candidate == null) listOf("en-US", "id-ID") else emptyList()) {
            if (language == "id-ID" && ambiguousInEn) break
            val yearParam = if (year != null) {
                if (isMovie) "&year=$year" else "&first_air_date_year=$year"
            } else ""
            val searchUrl = "$BASE_URL/search/$type?api_key=$API_KEY" +
                "&query=${URLEncoder.encode(title, "UTF-8")}$yearParam&language=$language"
            val searchResp = app.get(searchUrl, timeout = 15L)
            if (searchResp.code != 200) throw IllegalStateException("TMDB HTTP ${searchResp.code}")
            val results = JSONObject(searchResp.text).optJSONArray("results")
            candidate = pickStrict(results, wanted, year, isMovie, originHint)
            if (candidate != null) break
            if (language == "en-US" && exactCount(results) >= 2) ambiguousInEn = true
            // Tahun situs kadang tahun musim/posting; coba sekali tanpa
            // filter tahun, tapi pencocokan ketat tetap berlaku penuh.
            if (year != null) {
                val noYearUrl = "$BASE_URL/search/$type?api_key=$API_KEY" +
                    "&query=${URLEncoder.encode(title, "UTF-8")}&language=$language"
                val noYearResp = app.get(noYearUrl, timeout = 15L)
                if (noYearResp.code != 200) throw IllegalStateException("TMDB HTTP ${noYearResp.code}")
                val noYearResults = JSONObject(noYearResp.text).optJSONArray("results")
                candidate = pickStrict(noYearResults, wanted, year, isMovie, originHint)
                if (candidate != null) break
                if (language == "en-US" && exactCount(noYearResults) >= 2) ambiguousInEn = true
            }
        }
        val first = candidate ?: return null
        val tmdbId = first.optInt("id", 0)
        if (tmdbId == 0) return null

        // Detail + credits + videos dalam satu panggilan (id-ID dulu untuk
        // sinopsis Indonesia). Jika overview kosong, nama pemain non-Latin,
        // atau video kosong, ambil satu panggilan detail en-US sekaligus.
        val detailUrl = "$BASE_URL/$type/$tmdbId?api_key=$API_KEY&language=id-ID" +
            "&append_to_response=credits,videos&include_video_language=id,en,null"
        val detailResp = app.get(detailUrl, timeout = 15L)
        if (detailResp.code != 200) throw IllegalStateException("TMDB HTTP ${detailResp.code}")
        val detail = JSONObject(detailResp.text)

        fun hasLatin(text: String?): Boolean =
            !text.isNullOrBlank() && Regex("""[A-Za-z]""").containsMatchIn(text)

        fun pickTrailer(videos: JSONArray?): String? {
            if (videos == null || videos.length() == 0) return null
            var best: String? = null
            var bestRank = 99
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                if (!v.str("site").equals("YouTube", ignoreCase = true)) continue
                val key = v.str("key") ?: continue
                val typeStr = v.str("type").orEmpty()
                val official = v.optBoolean("official", false)
                val rank = when {
                    typeStr.equals("Trailer", true) && official -> 0
                    typeStr.equals("Trailer", true) -> 1
                    typeStr.equals("Teaser", true) && official -> 2
                    typeStr.equals("Teaser", true) -> 3
                    else -> 4
                }
                if (rank < bestRank) {
                    bestRank = rank
                    best = "https://www.youtube.com/watch?v=$key"
                    if (bestRank == 0) break
                }
            }
            return best
        }

        val idPlot = detail.str("overview") ?: first.str("overview")
        val idCast = detail.optJSONObject("credits")?.optJSONArray("cast")
        val idCastLatin = idCast != null && (0 until minOf(idCast.length(), 5)).any {
            hasLatin(idCast.optJSONObject(it)?.str("name"))
        }
        var trailerUrl = pickTrailer(detail.optJSONObject("videos")?.optJSONArray("results"))

        val enDetail: JSONObject? = if (idPlot.isNullOrBlank() || !idCastLatin || trailerUrl == null) {
            runCatching {
                val enResp = app.get(
                    "$BASE_URL/$type/$tmdbId?api_key=$API_KEY&language=en-US" +
                        "&append_to_response=credits,videos&include_video_language=en,null",
                    timeout = 15L
                )
                if (enResp.code == 200) JSONObject(enResp.text) else null
            }.getOrNull()
        } else null

        val plot = idPlot ?: enDetail?.str("overview")

        val posterPath = detail.str("poster_path")
            ?: enDetail?.str("poster_path")
            ?: first.str("poster_path")
        val backdropPath = detail.str("backdrop_path")
            ?: enDetail?.str("backdrop_path")
            ?: first.str("backdrop_path")

        val genres = mutableListOf<String>()
        (detail.optJSONArray("genres")?.takeIf { it.length() > 0 } ?: enDetail?.optJSONArray("genres"))?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.str("name")?.let { genres.add(it) }
            }
        }

        val duration = if (isMovie) {
            detail.optInt("runtime", 0).takeIf { it > 0 }
                ?: enDetail?.optInt("runtime", 0)?.takeIf { it > 0 }
        } else {
            detail.optJSONArray("episode_run_time")?.optInt(0, 0)?.takeIf { it > 0 }
                ?: enDetail?.optJSONArray("episode_run_time")?.optInt(0, 0)?.takeIf { it > 0 }
        }

        val enCredits = enDetail?.optJSONObject("credits")
        val credits = if (idCastLatin) detail.optJSONObject("credits") else (enCredits ?: detail.optJSONObject("credits"))
        val actors = mutableListOf<ActorData>()
        credits?.optJSONArray("cast")?.let { cast ->
            for (i in 0 until minOf(cast.length(), 15)) {
                val c = cast.optJSONObject(i) ?: continue
                val actorName = c.str("name") ?: continue
                val profilePath = c.str("profile_path")
                actors.add(
                    ActorData(
                        actor = Actor(
                            actorName,
                            if (validPath(profilePath)) "$IMG_W500$profilePath" else null
                        ),
                        roleString = c.str("character")
                    )
                )
            }
        }
        var director: String? = null
        credits?.optJSONArray("crew")?.let { crew ->
            for (i in 0 until crew.length()) {
                val c = crew.optJSONObject(i) ?: continue
                if (c.str("job") == "Director") {
                    director = c.str("name")
                    if (director != null) break
                }
            }
        }
        if (director == null) {
            (detail.optJSONArray("created_by")?.takeIf { it.length() > 0 } ?: enDetail?.optJSONArray("created_by"))
                ?.optJSONObject(0)?.str("name")?.let { director = it }
        }
        director?.let { name ->
            if (actors.none { it.actor.name == name }) {
                actors.add(ActorData(actor = Actor(name, null), roleString = "Sutradara"))
            }
        }

        if (trailerUrl == null) {
            trailerUrl = pickTrailer(enDetail?.optJSONObject("videos")?.optJSONArray("results"))
        }
        if (trailerUrl == null) {
            val vResp = runCatching {
                app.get("$BASE_URL/$type/$tmdbId/videos?api_key=$API_KEY", timeout = 15L)
            }.getOrNull()
            if (vResp != null && vResp.code == 200) {
                trailerUrl = pickTrailer(JSONObject(vResp.text).optJSONArray("results"))
            }
        }

        val releaseYear = (detail.str("release_date") ?: detail.str("first_air_date")
            ?: enDetail?.str("release_date") ?: enDetail?.str("first_air_date"))
            ?.take(4)?.toIntOrNull()

        return TmdbMetadata(
            tmdbId = tmdbId,
            title = detail.str("title") ?: detail.str("name"),
            plot = plot,
            posterUrl = if (validPath(posterPath)) "$IMG_W780$posterPath" else null,
            backgroundPosterUrl = if (validPath(backdropPath)) "$IMG_W1280$backdropPath" else null,
            voteAverage = detail.optDouble("vote_average", first.optDouble("vote_average", 0.0)),
            actors = actors,
            year = releaseYear,
            genres = genres,
            duration = duration,
            director = director,
            trailerUrl = trailerUrl,
            replaceArtwork = seasonMatched,
            matchedSeason = if (seasonMatched) season else null
        )
    }

    private suspend fun seasonCandidate(
        title: String, wanted: String, season: Int, year: Int?, originHint: String?
    ): JSONObject? {
        val searchUrl = "$BASE_URL/search/tv?api_key=$API_KEY" +
            "&query=${URLEncoder.encode(title, "UTF-8")}&language=en-US"
        val searchResp = app.get(searchUrl, timeout = 15L)
        if (searchResp.code != 200) return null
        val results = JSONObject(searchResp.text).optJSONArray("results") ?: return null
        val exact = mutableListOf<JSONObject>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val names = listOfNotNull(item.str("name"), item.str("original_name"))
            if (names.none { normalize(it) == wanted }) continue
            if (!originMatch(item.optJSONArray("origin_country"), originHint)) continue
            exact.add(item)
        }
        val matches = mutableListOf<JSONObject>()
        for (item in exact) {
            val id = item.optInt("id", 0)
            if (id == 0) continue
            val detailResp = runCatching {
                app.get("$BASE_URL/tv/$id?api_key=$API_KEY&language=en-US", timeout = 15L)
            }.getOrNull() ?: continue
            if (detailResp.code != 200) continue
            val dJson = JSONObject(detailResp.text)
            val seasons = dJson.optJSONArray("seasons") ?: continue
            val firstAirYear = dJson.str("first_air_date")?.take(4)?.toIntOrNull()
            var hasSeason = false
            var yearHit = (year == null)
            for (i in 0 until seasons.length()) {
                val sObj = seasons.optJSONObject(i) ?: continue
                if (sObj.optInt("season_number", -1) != season) continue
                hasSeason = true
                if (year != null) {
                    val airYear = sObj.str("air_date")?.take(4)?.toIntOrNull()
                    if (airYear != null && kotlin.math.abs(airYear - year) <= 1) yearHit = true
                    else if (firstAirYear != null && firstAirYear == year) yearHit = true
                }
            }
            if (hasSeason && yearHit) matches.add(item)
        }
        return if (matches.size == 1) matches[0] else null
    }

    /**
     * Pilih kandidat hanya bila judul ternormalisasi sama persis dan
     * tahun cocok. Tanpa tahun situs: hanya bila kandidat judul-persis
     * tepat satu. Selain itu null (jangan tempel).
     */
    private fun pickStrict(
        results: JSONArray?,
        wantedNormalized: String,
        year: Int?,
        isMovie: Boolean,
        originHint: String? = null
    ): JSONObject? {
        if (results == null || results.length() == 0) return null
        if (wantedNormalized.isBlank()) return null
        val exact = mutableListOf<JSONObject>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val names = listOfNotNull(
                item.str("title"),
                item.str("name"),
                item.str("original_title"),
                item.str("original_name")
            )
            if (names.any { normalize(it).isNotBlank() && normalize(it) == wantedNormalized }) {
                exact.add(item)
            }
        }
        if (exact.isEmpty()) return null
        // Negara asal bertentangan dengan petunjuk situs = judul lain.
        val filtered = exact.filter { item -> originMatch(item.optJSONArray("origin_country"), originHint) }
        if (filtered.isEmpty()) return null
        exact.clear(); exact.addAll(filtered)
        if (year == null) return if (exact.size == 1) exact[0] else null

        fun candidateYear(item: JSONObject): Int? =
            (item.str("release_date") ?: item.str("first_air_date"))
                ?.take(4)?.toIntOrNull()

        val sameYear = exact.filter { candidateYear(it) == year }
        if (sameYear.size == 1) return sameYear[0]
        if (sameYear.size > 1) return null
        // Selisih 1 tahun hanya untuk series dan hanya bila kandidat
        // judul-persis tunggal (tahun musim vs tahun tayang pertama).
        // Film tahunnya harus sama persis.
        if (!isMovie && exact.size == 1) {
            val cy = candidateYear(exact[0])
            if (cy != null && kotlin.math.abs(cy - year) == 1) return exact[0]
        }
        return null
    }

    private fun originMatch(countries: JSONArray?, originHint: String?): Boolean {
        if (originHint == null) return true
        if (countries == null || countries.length() == 0) return true
        val accepted = when (originHint) {
            "CN" -> setOf("CN", "TW", "HK")
            "GB" -> setOf("GB", "US")
            "US" -> setOf("US", "GB")
            else -> setOf(originHint)
        }
        return (0 until countries.length()).any { countries.optString(it) in accepted }
    }

    private fun cleanTitle(title: String): String = title
        .replace("&#038;", "&").replace("&amp;", "&")
        .replace("&#8217;", "'").replace("&#8216;", "'")
        .replace("&#039;", "'").replace("&apos;", "'")
        .replace("&#8211;", "-").replace("&#8212;", "-")
        .replace("&quot;", "\"")
        .replace(Regex("""&#(\d+);""")) { m ->
            m.groupValues[1].toIntOrNull()?.takeIf { it in 32..126 }?.toChar()?.toString() ?: m.value
        }
        .replace(Regex("""(?i)^(?:nonton|download|streaming|watch)\s+(?:film|movie|series|drama|anime|donghua)?\s*"""), "")
        .replace(Regex("""(?i)\s+(?:full\s+movie|full\s+episode|episode\s+\d+.*|ep\s*\d+.*)$"""), "")
        .replace(Regex("""(?i)\s+(?:720p|1080p|480p|360p|4k|uhd|hdr|remux|proper|repack)\b.*$"""), "")
        .replace(Regex("""(?i)\s*[-|:]\s*(?:subtitle|sub)\s+indonesia.*$"""), "")
        .replace(Regex("""(?i)\bseason\s*\d+.*$"""), "")
        .replace(Regex("""(?i)\bs\d{1,2}\s*e\d{1,3}\b.*$"""), "")
        .replace(Regex("""(?i)\s*[-:(]?\bs0*\d{1,2}\b\)?\s*$"""), "")
        .replace(Regex("""\s*\(\d{4}\).*$"""), "")
        .replace(Regex("""\s*\((?:tv|ona|ova|bd|dub(?:bing)?(?:\s*indo)?|sub\s*indo)\)\s*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""(?i)\s+(?:subtitle|sub)\s+indonesia.*$"""), "")
        .replace(Regex("""(?i)\s+(?:sub\s+indo|dub\s+indo|bahasa\s+indonesia|tamat|completed|ongoing|batch|bd)\s*$"""), "")
        .replace(Regex("""(?i)\s+(?:bluray|web-?dl|webrip|hdrip|dvdrip|hdtv)\b.*$"""), "")
        .replace(Regex("""(?i)^movie\s+"""), "")
        .trim()
        .trim('-', ':', ' ')

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("""\p{Mn}+"""), "")
        .lowercase()
        .replace("&", " and ")
        .replace(Regex("""[^a-z0-9]+"""), " ")
        .trim()
        .replace(Regex("""\s+"""), " ")

    // Sinopsis situs yang boilerplate SEO/generik dianggap kosong:
    // teks semacam itu panjangnya bisa >40 huruf sehingga aturan lama
    // tidak pernah menggantinya dengan sinopsis TMDB.
    private fun isPoorPlot(plot: String?): Boolean {
        if (plot.isNullOrBlank()) return true
        val p = plot.trim()
        if (p.length < 80) return true
        val lower = p.lowercase()
        val boilerplate = listOf(
            "memuat pemutar", "loading player", "nonton film", "nonton movie",
            "download film", "streaming film", "subtitle indonesia gratis",
            "sub indo gratis", "film ini menceritakan tentang seorang",
            "the post ", "appeared first on", "sinopsis belum tersedia",
            "belum ada sinopsis", "tidak ada sinopsis", "satu ruang. banyak cerita",
            "klik tombol play", "pilih server", "server streaming",
            "ditonton secara gratis", "nonton streaming", "movie terbaru sub indo"
        )
        if (boilerplate.any { it in lower }) return true
        // Teks yang isinya cuma judul + tahun + embel-embel situs.
        if (Regex("""(?i)^(nonton|download|streaming)\b.*\b(sub\s*indo|subtitle indonesia)\b.*$""")
                .matches(p.replace("\n", " "))
        ) return true
        return false
    }

    private fun isPlaceholder(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val u = url.lowercase()
        return u.startsWith("data:") || listOf(
            "placeholder", "no-image", "noimage", "blank.", "1x1",
            "spinner", "loading", "lazy"
        ).any { it in u }
    }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }

    private fun validPath(path: String?): Boolean =
        !path.isNullOrBlank() && path != "null"
}
