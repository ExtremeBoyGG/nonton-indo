package com.indo

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.parser.Parser

/**
 * tokusatsuindo.com, a WordPress site. Every post is one episode (or one movie); a series is a
 * child category (kamen-rider/kamen-rider-my-th, other-tokusatsu/kakusei-hunter-omegahorn, ...).
 * Movies sit under the "movie" category (id 17) and its children.
 *
 * Catalog data comes from the public WP REST API (wp-json/wp/v2). Playback: the post page carries
 * a base64 iframe (data-embed) to player.tokusatsuindo.com/x/, which frames /p/, which lists an
 * MP4 proxy (stream.php, Range-capable, no referer needed) and up to two Google Drive files.
 */
class TokusatsuIndo : MainAPI() {
    override var mainUrl = "https://www.tokusatsuindo.com"
    override var name = "TokusatsuIndo"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private val api get() = "$mainUrl/wp-json/wp/v2"

    override val mainPage = mainPageOf(
        "" to "Terbaru",
        "1" to "Kamen Rider",
        "61" to "Super Sentai",
        "96" to "Ultraman",
        "21" to "Garo",
        "76" to "Tokusatsu Lainnya",
        "$MOVIE_CAT" to "Movie",
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Rendered(@JsonProperty("rendered") val rendered: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Post(
        @JsonProperty("id") val id: Int = 0,
        @JsonProperty("date") val date: String? = null,
        @JsonProperty("link") val link: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("title") val title: Rendered? = null,
        @JsonProperty("featured_media") val featuredMedia: Int? = null,
        @JsonProperty("categories") val categories: List<Int>? = null,
    ) {
        val name get() = clean(title?.rendered)
        val isMovie get() = categories?.contains(MOVIE_CAT) == true
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Category(
        @JsonProperty("id") val id: Int = 0,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("link") val link: String? = null,
        @JsonProperty("parent") val parent: Int = 0,
        @JsonProperty("count") val count: Int = 0,
        @JsonProperty("description") val description: String? = null,
    ) {
        /** A series: a child category that is not a movie grouping. */
        val isSeries get() = parent != 0 && parent != MOVIE_CAT
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Media(
        @JsonProperty("id") val id: Int = 0,
        @JsonProperty("source_url") val sourceUrl: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Source(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("url") val url: String? = null,
    )

    // ---------------------------------------------------------------- REST helpers

    private suspend fun posts(query: String): Pair<List<Post>, Int> {
        val res = app.get("$api/posts?_fields=$POST_FIELDS&$query")
        val list = tryParseJson<List<Post>>(res.text).orEmpty()
        val pages = res.headers["X-WP-TotalPages"]?.toIntOrNull() ?: 1
        return list to pages
    }

    private suspend fun categories(query: String): List<Category> =
        tryParseJson<List<Category>>(
            app.get("$api/categories?_fields=$CAT_FIELDS&per_page=100&$query").text
        ).orEmpty()

    private suspend fun images(posts: List<Post>): Map<Int, String> {
        val ids = posts.mapNotNull { it.featuredMedia?.takeIf { id -> id > 0 } }.distinct()
        if (ids.isEmpty()) return emptyMap()
        return ids.chunked(100).flatMap { chunk ->
            tryParseJson<List<Media>>(
                app.get("$api/media?_fields=id,source_url&per_page=100&include=${chunk.joinToString(",")}", timeout = 15L).text
            ).orEmpty()
        }.mapNotNull { it.sourceUrl?.takeIf(String::isNotBlank)?.let { s -> it.id to s } }.toMap()
    }

    /**
     * Turns posts into cards: a movie post stays one card, episodes are grouped into their series
     * (one card per series, with the newest episode's image).
     */
    private suspend fun toCards(posts: List<Post>): List<SearchResponse> {
        if (posts.isEmpty()) return emptyList()
        val imgs = images(posts)
        val catIds = posts.flatMap { it.categories.orEmpty() }.distinct()
        val cats = if (catIds.isEmpty()) emptyMap() else
            categories("include=${catIds.joinToString(",")}").associateBy { it.id }

        val seen = HashSet<String>()
        return posts.mapNotNull { post ->
            val poster = post.featuredMedia?.let { imgs[it] }
            val series = if (post.isMovie) null
            else post.categories.orEmpty().mapNotNull { cats[it] }.firstOrNull { it.isSeries }
            if (series != null && !series.link.isNullOrBlank()) {
                if (!seen.add(series.link)) return@mapNotNull null
                newTvSeriesSearchResponse(clean(series.name), series.link, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            } else {
                val link = post.link ?: return@mapNotNull null
                if (!seen.add(link)) return@mapNotNull null
                newMovieSearchResponse(post.name, link, if (post.isMovie) TvType.Movie else TvType.TvSeries) {
                    this.posterUrl = poster
                }
            }
        }
    }

    // ---------------------------------------------------------------- MainAPI

    /** Series cards for categories, each with the image of its newest episode. */
    private suspend fun seriesCards(cats: List<Category>): List<SearchResponse> {
        val newest = cats.amap { cat ->
            cat to posts("per_page=1&categories=${cat.id}").first.firstOrNull()
        }
        val imgs = images(newest.mapNotNull { it.second })
        return newest.mapNotNull { (cat, post) ->
            val link = cat.link ?: return@mapNotNull null
            newTvSeriesSearchResponse(clean(cat.name), link, TvType.TvSeries) {
                this.posterUrl = post?.featuredMedia?.let { imgs[it] }
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parent = request.data.toIntOrNull()
        // Franchise rows list their series (newest first); the latest and movie rows list posts.
        if (parent != null && parent != MOVIE_CAT) {
            val res = app.get("$api/categories?_fields=$CAT_FIELDS&parent=$parent&hide_empty=true&orderby=id&order=desc&per_page=$SERIES_PER_PAGE&page=$page")
            val cats = tryParseJson<List<Category>>(res.text).orEmpty()
            val pages = res.headers["X-WP-TotalPages"]?.toIntOrNull() ?: 1
            return newHomePageResponse(request.name, seriesCards(cats), hasNext = page < pages)
        }
        val cat = if (parent == null) "" else "&categories=$parent"
        val (list, pages) = posts("per_page=100&page=$page$cat")
        return newHomePageResponse(request.name, toCards(list), hasNext = page < pages)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val (list, _) = posts("per_page=60&search=$q")
        val cards = toCards(list).toMutableList()
        // Series whose name matches but whose posts did not come up in the post search.
        val known = cards.map { it.url }.toHashSet()
        cards += seriesCards(categories("search=$q").filter { it.isSeries && it.count > 0 && it.link !in known })
        return cards
    }

    override suspend fun load(url: String): LoadResponse? {
        val segments = url.removePrefix(mainUrl).trim('/').split('/').filter { it.isNotBlank() }
        val slug = segments.lastOrNull() ?: return null

        // Category links have a parent path (kamen-rider/kamen-rider-my-th); post links do not.
        if (segments.size >= 2) {
            categories("slug=$slug").firstOrNull()?.let { return loadSeries(it, url) }
        }
        val post = posts("slug=$slug").first.firstOrNull()
        if (post == null) {
            return categories("slug=$slug").firstOrNull()?.let { loadSeries(it, url) }
        }
        if (!post.isMovie) {
            val ids = post.categories.orEmpty()
            val series = if (ids.isEmpty()) null
            else categories("include=${ids.joinToString(",")}").firstOrNull { it.isSeries }
            if (series != null) return loadSeries(series, series.link ?: url)
        }
        val poster = images(listOf(post)).values.firstOrNull()
        val link = post.link ?: url
        val response = newMovieLoadResponse(post.name, link, if (post.isMovie) TvType.Movie else TvType.TvSeries, link) {
            this.posterUrl = poster
            this.year = post.date?.take(4)?.toIntOrNull()
        }
        TmdbHelper.enrich(response, isMovie = post.isMovie, hints = listOf("Japan"))
        return response
    }

    private suspend fun loadSeries(cat: Category, url: String): LoadResponse {
        val all = mutableListOf<Post>()
        var page = 1
        do {
            val (list, pages) = posts("categories=${cat.id}&per_page=100&page=$page&orderby=date&order=asc")
            all += list
            page++
        } while (page <= pages && page <= MAX_PAGES)

        // Movies filed under the series category are left out, unless the category has nothing else.
        val eps = all.filterNot { it.isMovie }.ifEmpty { all }
        val imgs = images(eps)
        val episodes = eps.map { post ->
            val num = EPISODE_NUM.find(post.name)?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(post.link ?: "") {
                this.name = post.name
                this.episode = num
                this.posterUrl = post.featuredMedia?.let { imgs[it] }
                this.addDate(post.date?.take(10))
            }
        }.filter { it.data.isNotBlank() }
            .sortedWith(compareBy(nullsLast()) { it.episode })

        val poster = eps.lastOrNull()?.featuredMedia?.let { imgs[it] }
        val response = newTvSeriesLoadResponse(clean(cat.name), url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = clean(cat.description).ifBlank { null }
            this.year = eps.firstOrNull()?.date?.take(4)?.toIntOrNull()
        }
        TmdbHelper.enrich(response, isMovie = false, hints = listOf("Japan"))
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(data, referer = "$mainUrl/").text
        val frames = DATA_EMBED.findAll(html).mapNotNull { m ->
            val decoded = try {
                String(Base64.decode(m.groupValues[1], Base64.DEFAULT))
            } catch (e: Exception) {
                null
            }
            decoded?.let { IFRAME_SRC.find(it)?.groupValues?.get(1) }
        }.map { Parser.unescapeEntities(it, true) }.distinct().toList()

        var found = false
        frames.forEachIndexed { i, src ->
            val ok = if (src.contains(PLAYER_HOST)) {
                playerLinks(src, if (frames.size > 1) " ${i + 1}" else "", callback)
            } else {
                loadExtractor(src, data, subtitleCallback, callback)
            }
            found = found || ok
        }
        return found
    }

    /** player.tokusatsuindo.com/x/ -> /p/ -> the stream.php proxy and the Google Drive files. */
    private suspend fun playerLinks(xUrl: String, suffix: String, callback: (ExtractorLink) -> Unit): Boolean {
        val outer = app.get(xUrl, referer = "$mainUrl/").text
        val inner = INNER_FRAME.find(outer)?.groupValues?.get(1)
            ?.let { Parser.unescapeEntities(it, true) }
            ?: xUrl.takeIf { it.contains("/p/") }
            ?: return false
        val page = app.get(inner, referer = xUrl).text

        var found = false
        jsonArray(page, "proxySources").forEachIndexed { i, s ->
            val url = s.url?.takeIf { it.startsWith("http") } ?: return@forEachIndexed
            callback(newExtractorLink(name, "$name$suffix ${s.label ?: "Source ${i + 1}"}", url, ExtractorLinkType.VIDEO) {
                this.referer = "https://$PLAYER_HOST/"
                this.quality = Qualities.Unknown.value
            })
            found = true
        }
        // Fallback: the Google Drive files behind "Other Server".
        jsonArray(page, "iframeSources").forEachIndexed { i, s ->
            val id = s.url?.let { DRIVE_ID.find(it)?.groupValues?.get(1) } ?: return@forEachIndexed
            val direct = "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
            callback(newExtractorLink("GDrive", "Google Drive$suffix ${s.label ?: "Source ${i + 1}"}", direct, ExtractorLinkType.VIDEO) {
                this.quality = Qualities.Unknown.value
            })
            found = true
        }
        // Older pages: a plain <source data-src=...> without the JS arrays.
        if (!found) {
            PROXY_SOURCE.find(page)?.groupValues?.get(1)?.let { Parser.unescapeEntities(it, true) }?.let { url ->
                callback(newExtractorLink(name, "$name$suffix", url, ExtractorLinkType.VIDEO) {
                    this.referer = "https://$PLAYER_HOST/"
                    this.quality = Qualities.Unknown.value
                })
                found = true
            }
        }
        return found
    }

    private fun jsonArray(page: String, variable: String): List<Source> {
        val raw = Regex("""const\s+$variable\s*=\s*(\[.*?]);""").find(page)?.groupValues?.get(1) ?: return emptyList()
        return tryParseJson<List<Source>>(raw).orEmpty()
    }

    companion object {
        private const val MOVIE_CAT = 17
        private const val MAX_PAGES = 10
        private const val SERIES_PER_PAGE = 20
        private const val PLAYER_HOST = "player.tokusatsuindo.com"
        private const val POST_FIELDS = "id,date,link,slug,title,featured_media,categories"
        private const val CAT_FIELDS = "id,name,slug,link,parent,count,description"

        private val EPISODE_NUM = Regex("""(?i)\b(?:episode|eps?)\.?\s*(\d+)""")
        private val DATA_EMBED = Regex("""data-embed="([A-Za-z0-9+/=]+)"""")
        private val IFRAME_SRC = Regex("""src="([^"]+)"""")
        private val INNER_FRAME = Regex("""id="internalPlayerFrame"[^>]*?data-src="([^"]+)"""")
        private val PROXY_SOURCE = Regex("""id="proxySource"[^>]*?data-src="([^"]+)"""")
        private val DRIVE_ID = Regex("""/d/([\w-]+)""")

        private fun clean(s: String?): String =
            Parser.unescapeEntities(s.orEmpty().replace(Regex("<[^>]+>"), ""), false).trim()
    }
}
