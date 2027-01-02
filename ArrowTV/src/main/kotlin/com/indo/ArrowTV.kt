package com.indo

import android.content.Context
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.metaproviders.TmdbLink
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * arrowtv.net. The catalog (home, search, details, seasons and episodes) comes from TMDB through
 * CloudStream's TmdbProvider; ArrowTV itself uses TMDB ids.
 *
 * Playback goes straight to the source API the Cinezo player itself uses:
 * GET punkflix.net/movie/<tmdb>.json (or /tv/<tmdb>/<season>/<episode>.json) with the player embed
 * as Referer/Origin; the JSON carries stream.hls, its quality and subtitles. Only if that fails
 * does the old path run as a last resort: open ArrowTV's watch page (/watch/movie/<tmdb>,
 * /watch/tv/<tmdb>?season=&episode=) in a WebView and take the first .m3u8 request (fragile: it
 * can catch a dead playlist, and a DASH-only source never produces one).
 *
 * Subtitles: the player lists those of the OpenSubtitles Stremio addon (same files on
 * subs5.strem.io, same count) through a proxy that refuses requests from outside the page. The
 * addon itself is a public API for clients, so it is asked directly, by IMDb id.
 */
class ArrowTV(private val appContext: Context) : TmdbProvider() {
    private val subtitleMutex = Mutex()
    override var name = "ArrowTV"
    override var mainUrl = "https://arrowtv.net"
    override var lang = "en"
    override val hasMainPage = true
    override val useMetaLoadResponse = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    // TmdbProvider menyediakan getMainPage (Popular/Top Movies/Series)
    // tetapi tidak mendefinisikan mainPage; tanpa entri ini CloudStream
    // tidak pernah memanggil getMainPage dan beranda tampil kosong.
    override val mainPage = mainPageOf("" to "ArrowTV")

    // TmdbProvider bawaan hardcode en-US dan tanpa backdrop; suntik
    // ulang metadata TMDB id-ID (fallback en) + cuplikan + sinopsis
    // episode. Judul+tahun dari TMDB sendiri, cocok ketat helper.
    override suspend fun load(url: String): LoadResponse? {
        val response = super.load(url) ?: return null
        runCatching { TmdbHelper.enrich(response, response is MovieLoadResponse) }
        return response
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val link = tryParseJson<TmdbLink>(data) ?: return false
        val id = link.tmdbID ?: return false
        val isTv = link.season != null && link.episode != null
        val pageUrl = if (isTv) {
            "$mainUrl/watch/tv/$id?season=${link.season}&episode=${link.episode}"
        } else {
            "$mainUrl/watch/movie/$id"
        }
        val embedUrl = if (isTv) {
            "$PLAYER_ORIGIN/embed/tv/$id/${link.season}/${link.episode}"
        } else {
            "$PLAYER_ORIGIN/embed/movie/$id"
        }
        val apiUrl = if (isTv) {
            "$PUNKFLIX/tv/$id/${link.season}/${link.episode}.json"
        } else {
            "$PUNKFLIX/movie/$id.json"
        }

        return coroutineScope {
            // In parallel, so the OpenSubtitles lookup adds no waiting.
            launch { addSubtitles(link, subtitleCallback) }

            // Main path: the source API directly.
            val direct = try {
                fetchDirectStream(apiUrl, embedUrl, subtitleCallback, callback)
            } catch (e: Exception) {
                Log.d(TAG, "punkflix failed: $e")
                DirectResult.Failed
            }
            if (direct == DirectResult.Ok) return@coroutineScope true
            // Explicit 404: the title is not on the source at all, so the
            // WebView fallback would only burn its full timeout. Fail fast.
            if (direct == DirectResult.NotFound) {
                Log.d(TAG, "punkflix 404, skipping webview fallback")
                throw com.lagradost.cloudstream3.ErrorLoadingException(
                    "Judul ini belum tersedia di ArrowTV."
                )
            }

            // Last resort only: the old WebView playlist catch.
            val caught = try {
                catchPlaylist(pageUrl)
            } catch (e: Exception) {
                Log.d(TAG, "webview failed: $e")
                null
            } ?: throw com.lagradost.cloudstream3.ErrorLoadingException(
                "Tautan putar ArrowTV gagal diambil. Coba lagi atau ganti jaringan."
            )

            fun header(name: String) = caught.headers.entries.firstOrNull { it.key.equals(name, true) }?.value
            val linkHeaders = mutableMapOf<String, String>()
            header("User-Agent")?.let { linkHeaders["User-Agent"] = it }
            linkHeaders["Origin"] = header("Origin") ?: PLAYER_ORIGIN
            callback(newExtractorLink(name, "$name HLS", caught.url, type = ExtractorLinkType.M3U8) {
                this.referer = header("Referer") ?: "$PLAYER_ORIGIN/"
                this.headers = linkHeaders
                this.quality = Qualities.Unknown.value
            })
            true
        }
    }

    /**
     * Direct source lookup: punkflix.net/<movie|tv>/....json, asked with the Cinezo embed as
     * Referer and Origin (that is how the player itself asks). The JSON's stream.hls becomes the
     * M3U8 link, quality.resolution (when present) its quality, and subtitles[] from the same
     * JSON go to [subtitleCallback]. Shapes vary, so every field is read defensively: a missing
     * or unexpected shape fails and the WebView fallback takes over (an explicit 404 does not).
     */
    private enum class DirectResult { Ok, Failed, NotFound }

    // "1920x804" is width x height: the height (after the x) decides the
    // label. Filtering all digits would read 1920804 and label it 2160p.
    private fun parseResolution(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val m = Regex("""(\d+)\s*[xX×]\s*(\d+)""").find(raw)
        if (m != null) {
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            return when {
                w >= 3800 || h >= 2160 -> 2160
                w >= 2500 || h >= 1440 -> 1440
                w >= 1900 || h >= 1080 -> 1080
                w >= 1260 || h >= 720 -> 720
                w >= 840 || h >= 480 -> 480
                w >= 600 || h >= 360 -> 360
                else -> h.takeIf { it in 100..4320 }
            }
        }
        return raw.filter { it.isDigit() }.toIntOrNull()?.takeIf { it in 100..4320 }
    }

    private suspend fun fetchDirectStream(
        apiUrl: String,
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): DirectResult {
        val resp = app.get(
            apiUrl,
            headers = mapOf(
                "User-Agent" to PUNKFLIX_UA,
                "Referer" to embedUrl,
                "Origin" to PLAYER_ORIGIN,
                "Accept" to "application/json"
            )
        )
        if (resp.code == 404) return DirectResult.NotFound
        val text = resp.text
        if (text.isBlank()) return DirectResult.Failed
        val root = JSONObject(text)
        val stream = root.optJSONObject("stream") ?: root
        val hls = stream.optString("hls").ifBlank { null }
            ?: stream.optString("url").takeIf { it.contains(".m3u8") }
            ?: return DirectResult.Failed
        if (!hls.startsWith("http")) return DirectResult.Failed

        val resolution = when (val qualityRaw = stream.opt("quality") ?: root.opt("quality")) {
            is JSONObject -> qualityRaw.optInt("resolution", 0).takeIf { it in 100..4320 }
                ?: parseResolution(qualityRaw.optString("resolution"))
                ?: parseResolution(qualityRaw.optString("label"))
            is Number -> qualityRaw.toInt().takeIf { it in 100..4320 }
            is String -> parseResolution(qualityRaw)
            else -> stream.optInt("resolution", 0).takeIf { it in 100..4320 }
                ?: parseResolution(stream.optString("resolution"))
        }
        val quality = when {
            resolution == null -> Qualities.Unknown.value
            resolution >= 2160 -> Qualities.P2160.value
            resolution >= 1440 -> Qualities.P1440.value
            resolution >= 1080 -> Qualities.P1080.value
            resolution >= 720 -> Qualities.P720.value
            resolution >= 480 -> Qualities.P480.value
            resolution >= 360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }

        callback(newExtractorLink(name, "$name HLS", hls, type = ExtractorLinkType.M3U8) {
            this.referer = "$PLAYER_ORIGIN/"
            this.headers = mapOf(
                "User-Agent" to PUNKFLIX_UA,
                "Origin" to PLAYER_ORIGIN,
                "Referer" to "$PLAYER_ORIGIN/"
            )
            this.quality = quality
        })

        val subs = runCatching {
            root.optJSONArray("subtitles") ?: stream.optJSONArray("subtitles")
        }.getOrNull()
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val (lang, url) = when (val item = subs.opt(i)) {
                    is JSONObject -> {
                        val subUrl = item.optString("url").ifBlank { item.optString("file") }
                            .ifBlank { item.optString("src") }.ifBlank { null }
                        val subLang = item.optString("lang").ifBlank { item.optString("language") }
                            .ifBlank { item.optString("label") }.ifBlank { item.optString("name") }
                            .ifBlank { null }
                        subLang to subUrl
                    }
                    is String -> null to item.ifBlank { null }
                    else -> null to null
                }
                if (!url.isNullOrBlank() && url.startsWith("http")) {
                    // OpenSubtitles runs in parallel; keep callback calls serialized.
                    subtitleMutex.withLock {
                        subtitleCallback(newSubtitleFile(lang?.let { languageName(it) } ?: "Subtitle", url))
                    }
                }
            }
        }
        Log.d(TAG, "punkflix stream ok, quality=$quality")
        return DirectResult.Ok
    }

    private class Caught(val url: String, val headers: Map<String, String>)

    private data class OsSubtitle(
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("url") val url: String? = null,
    )

    private data class OsResponse(@JsonProperty("subtitles") val subtitles: List<OsSubtitle>? = null)

    /**
     * Subtitles from the OpenSubtitles Stremio addon: movie/<imdb> or series/<imdb>:S:E (episode
     * links carry the show's IMDb id). Each is passed with its language name only; CloudStream
     * numbers equal names itself ("English 1", "English 2", ...).
     */
    private suspend fun addSubtitles(link: TmdbLink, subtitleCallback: (SubtitleFile) -> Unit) {
        val imdb = link.imdbID?.takeIf { it.startsWith("tt") } ?: return
        val path = if (link.season != null && link.episode != null) {
            "series/$imdb:${link.season}:${link.episode}"
        } else {
            "movie/$imdb"
        }
        val subs = try {
            app.get("$OPENSUBTITLES_ADDON/subtitles/$path.json", timeout = 15L).parsedSafe<OsResponse>()?.subtitles
        } catch (e: Exception) {
            Log.d(TAG, "subtitles failed: $e")
            null
        }.orEmpty()

        subs.mapNotNull {
            val lang = it.lang?.takeIf { l -> l.isNotBlank() } ?: return@mapNotNull null
            val subUrl = it.url?.takeIf { u -> u.isNotBlank() } ?: return@mapNotNull null
            languageName(lang) to subUrl
        }
            .sortedBy { it.first }
            .distinctBy { it.second }
            .forEach { (language, url) ->
                subtitleMutex.withLock { subtitleCallback(newSubtitleFile(language, url)) }
            }
        Log.d(TAG, "subtitles: ${subs.size} for $path")
    }

    private fun languageName(code: String): String {
        val low = code.lowercase()
        // OpenSubtitles' own code for Brazilian Portuguese, not in CloudStream's table.
        if (low == "pob") return "Portuguese (Brazil)"
        // The addon uses ISO 639-2/B codes, which CloudStream's table leaves empty for these.
        val tag = BIBLIOGRAPHIC_TO_TERMINOLOGY[low] ?: low
        return SubtitleHelper.fromTagToEnglishLanguageName(tag) ?: code
    }

    /**
     * Opens [pageUrl] in a WebView of our own and waits for the first HLS playlist request (the
     * player's master). CloudStream's WebViewResolver is not used: it answers .css requests with an
     * empty body, which breaks sites that wait for their stylesheets; here every request is left
     * alone. The WebView is built with the plugin's context (com.lagradost.api.getContext() is not
     * available to plugins).
     */
    private suspend fun catchPlaylist(pageUrl: String): Caught? {
        val found = CompletableDeferred<Caught>()
        var webView: WebView? = null
        var playerSeen = false
        Log.d(TAG, "webview start: $pageUrl")
        withContext(Dispatchers.Main) {
            webView = WebView(appContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                var consoleErrors = 0
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                        if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR && consoleErrors++ < 10) {
                            Log.d(TAG, "console: ${message.message().take(160)} (${message.sourceId().substringAfterLast('/').take(40)}:${message.lineNumber()})")
                        }
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        Log.d(TAG, "page finished: ${url.take(80)} title=${view.title}")
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame || request.url.host?.contains("cinezo") == true) {
                            Log.d(TAG, "load error: ${request.url.host}${(request.url.path ?: "").take(40)} ${error.errorCode} ${error.description}")
                        }
                    }

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                        if (request.isForMainFrame || request.url.host?.contains("cinezo") == true) {
                            Log.d(TAG, "http error: ${request.url.host}${(request.url.path ?: "").take(40)} ${response.statusCode}")
                        }
                    }

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        if (TRACE_URL.containsMatchIn(url)) {
                            Log.d(TAG, "webview request: ${request.method} ${request.url.host}${(request.url.path ?: "").take(40)}")
                        }
                        if (PLAYER_URL.containsMatchIn(url)) playerSeen = true
                        if (PLAYLIST_URL.containsMatchIn(url) && !found.isCompleted) {
                            found.complete(Caught(url, request.requestHeaders ?: emptyMap()))
                        }
                        return null
                    }
                }
                loadUrl(pageUrl, mapOf("Referer" to "$mainUrl/"))
            }
        }
        var lastState = ""
        val startedAt = System.currentTimeMillis()
        var reloaded = false
        val caught = withTimeoutOrNull(CATCH_TIMEOUT_MS) {
            // Every 3 s, unless the playlist comes first: log what the page shows (main frame only),
            // and once, if the page has not asked for the Cinezo player after 10 s, reload it (seen on
            // a phone: the player never came, while the same page loaded it a few minutes later).
            while (withTimeoutOrNull(3000) { found.await() } == null) {
                val reload = !playerSeen && !reloaded && System.currentTimeMillis() - startedAt > PLAYER_WAIT_MS
                if (reload) {
                    reloaded = true
                    Log.d(TAG, "no player after ${PLAYER_WAIT_MS / 1000} s, reloading")
                }
                withContext(Dispatchers.Main) {
                    if (reload) webView?.reload()
                    webView?.evaluateJavascript(STATE_JS) { state ->
                        if (state != lastState) {
                            lastState = state
                            Log.d(TAG, "page state: ${state.take(240)}")
                        }
                    }
                }
            }
            found.await()
        }
        withContext(Dispatchers.Main) {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
        if (caught == null) Log.d(TAG, "no playlist within ${CATCH_TIMEOUT_MS / 1000} s, last page state: $lastState")
        else Log.d(TAG, "stream: ${caught.url.substringAfter("://").substringBefore("/")}")
        return caught
    }

    companion object {
        private const val TAG = "ArrowTV"
        private const val CATCH_TIMEOUT_MS = 45_000L
        private const val PLAYER_WAIT_MS = 10_000L
        private const val PLAYER_ORIGIN = "https://player.cinezo.live"
        private const val PUNKFLIX = "https://punkflix.net"
        private const val PUNKFLIX_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
        private const val OPENSUBTITLES_ADDON = "https://opensubtitles-v3.strem.io"

        private val BIBLIOGRAPHIC_TO_TERMINOLOGY = mapOf(
            "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho",
            "cze" to "ces", "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu",
            "gre" to "ell", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa",
            "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym",
        )

        private val PLAYLIST_URL = Regex("""\.m3u8(\?|$)""")
        private val PLAYER_URL = Regex("""player\.cinezo\.live/embed/""")

        // Requests logged while the WebView runs: the watch page, a Cloudflare check, the player and
        // its source lookups.
        private val TRACE_URL = Regex(
            """arrowtv\.net/watch|challenges\.cloudflare\.com|/cdn-cgi/challenge|player\.cinezo\.live/embed|punkflix\.net/|yenime\.net/|flikhub\.net/"""
        )

        private const val STATE_JS = """
            (function () {
                var frames = Array.prototype.map.call(document.querySelectorAll('iframe'), function (f) {
                    return (f.src || '-').replace(/^https?:\/\//, '').slice(0, 60);
                }).join(',');
                var text = document.body ? document.body.innerText.replace(/\s+/g, ' ').slice(0, 100) : '';
                return 'ready=' + document.readyState + ' title=' + document.title + ' iframes=' + frames + ' text=' + text;
            })();
        """
    }
}
