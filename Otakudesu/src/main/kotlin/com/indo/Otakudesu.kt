package com.indo

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

class Otakudesu : MainAPI() {
    override var mainUrl = "https://otakudesu.host"
    override var name = "Otakudesu"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/ongoing-anime/page/" to "Anime Ongoing",
        "$mainUrl/complete-anime/page/" to "Anime Completed"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get(request.data + page, headers = ua).document
        val home = document.select("div.venz > ul > li").mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { null } ?: return@mapNotNull null
            val title = el.selectFirst("h2.jdlflm")?.text()?.trim()
                ?: a.attr("title").ifBlank { null } ?: return@mapNotNull null
            val poster = el.selectFirst("div.thumbz > img")?.attr("src")?.ifBlank { null }

            // Ambil episode info dari div.epz → "Episode 10" → 10
            val epText = el.selectFirst("div.epz")?.text()?.trim() ?: ""
            val epNum = Regex("(\\d+)").find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()

            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                addSub(epNum)
            }
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val document = app.get("$mainUrl/?s=$query&post_type=anime", headers = ua).document
        return document.select("ul.chivsrc > li").mapNotNull { el ->
            val a = el.selectFirst("h2 > a") ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { null } ?: return@mapNotNull null
            val title = a.text().trim().ifBlank { null } ?: return@mapNotNull null
            val poster = el.selectFirst("img")?.attr("src")?.ifBlank { null }
            newAnimeSearchResponse(title, href, TvType.Anime) { this.posterUrl = poster }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = ua).document

        val title = document.selectFirst("div.infozingle > p:nth-child(1) > span")
            ?.ownText()?.replace(":", "")?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title not found")

        val poster = document.selectFirst("div.fotoanime > img")?.attr("src")?.ifBlank { null }
        val description = document.select("div.sinopc > p").text().trim()
        val genres = document.select("div.infozingle > p:nth-child(11) > span > a").map { it.text() }
        val statusText = document.selectFirst("div.infozingle > p:nth-child(6) > span")
            ?.ownText()?.replace(":", "")?.trim() ?: ""
        val status = if (statusText.contains("Ongoing", true)) ShowStatus.Ongoing else ShowStatus.Completed
        val year = Regex("\\d, (\\d*)").find(
            document.select("div.infozingle > p:nth-child(9) > span").text()
        )?.groupValues?.get(1)?.toIntOrNull()

        // Episode list — Otakudesu: div.episodelist[1] (index 1 = daftar episode, bukan batch)
        val episodeLists = document.select("div.episodelist")
        val episodeList = if (episodeLists.size > 1) episodeLists[1] else episodeLists.firstOrNull()
        val episodes = episodeList?.select("ul > li")?.mapNotNull { li ->
            val a = li.selectFirst("a") ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { null } ?: return@mapNotNull null
            val name = a.text().trim().ifBlank { null } ?: return@mapNotNull null
            val ep = Regex("Episode\\s?(\\d+)", RegexOption.IGNORE_CASE).find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            newEpisode(href) { this.name = name; this.episode = ep }
        }?.reversed() ?: emptyList()

        val tracker = APIHolder.getTracker(listOf(title), TrackerType.getTypes(TvType.Anime), year, true)
        val response = newAnimeLoadResponse(title, url, TvType.Anime) {
            engName = title
            posterUrl = tracker?.image ?: poster
            backgroundPosterUrl = tracker?.cover
            this.year = year
            addEpisodes(DubStatus.Subbed, episodes)
            showStatus = status
            plot = description
            this.tags = genres
            addMalId(tracker?.malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
        }
        TmdbHelper.enrich(response, isMovie = false, hints = listOf("Japan"))
        return response
    }

    private suspend fun resolveDesuLink(url: String): String? {
        return try {
            val resp = app.get(url, headers = ua, allowRedirects = false)
            resp.headers["location"]?.ifBlank { null }
        } catch (e: Exception) { null }
    }

    private fun qualityOf(text: String): Int = when {
        text.contains("1080") -> Qualities.P1080.value
        text.contains("720")  -> Qualities.P720.value
        text.contains("480")  -> Qualities.P480.value
        text.contains("360")  -> Qualities.P360.value
        text.contains("240")  -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }

    /**
     * Streaming mirrors (div.mirrorstream). Each link carries base64 JSON {id, i, q}; the page's
     * script asks admin-ajax for a nonce, then posts the JSON with it and gets the player iframe
     * back as base64 HTML.
     */
    private suspend fun loadMirrors(
        document: org.jsoup.nodes.Document,
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val mirrors = document.select("div.mirrorstream ul").flatMap { ul ->
            val quality = qualityOf(ul.className() + " " + ul.ownText())
            ul.select("a[data-content]").map { Triple(it.attr("data-content"), it.text().trim(), quality) }
        }
        if (mirrors.isEmpty()) return

        val scripts = document.select("script").joinToString("\n") { it.data() }
        val nonceAction = NONCE_ACTION.find(scripts)?.groupValues?.get(1) ?: DEFAULT_NONCE_ACTION
        val embedAction = EMBED_ACTION.find(scripts)?.groupValues?.get(1) ?: DEFAULT_EMBED_ACTION
        val ajax = "$mainUrl/wp-admin/admin-ajax.php"
        val ajaxHeaders = ua + mapOf("X-Requested-With" to "XMLHttpRequest")

        val nonce = try {
            app.post(ajax, data = mapOf("action" to nonceAction), headers = ajaxHeaders, referer = data)
                .parsedSafe<AjaxResponse>()?.data
        } catch (e: Exception) { null } ?: return

        mirrors.amap { (content, server, quality) ->
            if (server.contains("mega", true)) return@amap // Mega decrypts in the browser; not playable here.
            try {
                val fields = tryParseJson<Map<String, Any?>>(String(base64DecodeArray(content)))
                    ?.mapValues { it.value.toString() } ?: return@amap
                val html = app.post(
                    ajax,
                    data = fields + mapOf("nonce" to nonce, "action" to embedAction),
                    headers = ajaxHeaders,
                    referer = data
                ).parsedSafe<AjaxResponse>()?.data?.let { String(base64DecodeArray(it)) } ?: return@amap
                val src = Regex("""src=["']([^"']+)""").find(html)?.groupValues?.get(1) ?: return@amap
                loadMirror(httpsify(src), server, quality, data, subtitleCallback, callback)
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun loadMirror(
        src: String,
        server: String,
        quality: Int,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val label = server.replaceFirstChar { it.uppercase() }
        when {
            // desustream players: desudrive (jwplayer, Drive API file), otakustream/ondesu (<source>,
            // googlevideo), odcdn (cdn.odcloud.net mp4), arcg (archive.org mp4).
            src.contains("desustream") -> {
                val page = app.get(src, headers = ua, referer = "$mainUrl/").text
                val file = (Regex(""""file"\s*:\s*"([^"]+)"""").find(page)?.groupValues?.get(1)
                    ?: Regex("""<source[^>]+src="([^"]+)"""").find(page)?.groupValues?.get(1)
                    ?: Regex("""https?://[^"'\s<>]+\.(?:mp4|m3u8)[^"'\s<>]*""").find(page)?.value)
                    ?.replace("\\/", "/")?.replace("&amp;", "&")
                    ?: return
                val type = if (file.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback(newExtractorLink(name, "$label ${qualityName(quality)}".trim(), file, type) {
                    this.quality = quality
                    this.referer = src
                })
            }
            // odvidhide.com is a VidHide mirror that CloudStream's extractor list does not name.
            src.contains("vidhide", true) ->
                com.lagradost.cloudstream3.extractors.VidHidePro().getUrl(src, referer, subtitleCallback, callback)
            // desudrive.com/stream/*.php wraps another host (yourupload, ...) in an iframe.
            src.contains("desudrive.com/stream") -> {
                val inner = app.get(src, headers = ua, referer = "$mainUrl/").document
                    .selectFirst("iframe[src]")?.attr("src")?.let { httpsify(it) } ?: return
                loadExtractor(inner, src, subtitleCallback, callback)
            }
            else -> loadExtractor(src, referer, subtitleCallback, callback)
        }
    }

    private fun qualityName(quality: Int) = if (quality > 0) "${quality}p" else ""

    data class AjaxResponse(@JsonProperty("data") val data: String? = null)

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val document = app.get(data, headers = ua).document

        try {
            loadMirrors(document, data, subtitleCallback, callback)
        } catch (_: Exception) {
        }

        document.select("div.download li").forEach { li ->
            val qualityText = li.selectFirst("strong")?.text() ?: ""
            val quality = qualityOf(qualityText)

            li.select("a[href]").forEach { a ->
                val href = a.attr("href").ifBlank { null } ?: return@forEach
                val serverName = a.text().trim().ifBlank { "Download" }
                if (DEAD_HOSTS.containsMatchIn(serverName)) return@forEach

                val realUrl = if (href.contains("link.desustream.com")) {
                    resolveDesuLink(href) ?: return@forEach
                } else href

                val fixedUrl = fixUrl(realUrl)
                val lowerUrl = fixedUrl.lowercase()
                // Dead or browser-only hosts: letsupload.co (SSL errors, #24), zippyshare (closed),
                // mega (decrypts in the browser). Their .mp4-looking URLs would otherwise be passed
                // to the player as direct media.
                if (DEAD_HOSTS.containsMatchIn(lowerUrl)) return@forEach

                // Hanya bypass extractor kalau memang link media langsung.
                // Pixeldrain/KrakenFiles biasanya butuh extractor (halaman, bukan file stream langsung).
                val isDirectMedia =
                    Regex("\\.(mp4|mkv|webm|m3u8)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(fixedUrl) ||
                    lowerUrl.contains("pixeldrain.com/api/file/")

                if (isDirectMedia) {
                    callback(newExtractorLink(name, serverName, fixedUrl) {
                        this.quality = quality
                        this.referer = data
                    })
                } else {
                    when {
                        lowerUrl.contains("pixeldrain.com") -> {
                            val pdId = Regex("pixeldrain\\.com/u/(\\w+)")
                                .find(fixedUrl)
                                ?.groupValues
                                ?.getOrNull(1)
                            if (pdId != null) {
                                callback(newExtractorLink("PixelDrain", serverName, "https://pixeldrain.com/api/file/$pdId") {
                                    this.quality = quality
                                    this.referer = fixedUrl
                                })
                            } else {
                                loadExtractor(fixedUrl, data, subtitleCallback, callback)
                            }
                        }

                        lowerUrl.contains("krakenfiles.com") -> {
                            try {
                                val kfDoc = app.get(fixedUrl).document
                                val streamUrl = kfDoc
                                    .selectFirst("source[src*=krakencloud], source[type=video/mp4]")
                                    ?.attr("src")
                                    ?.ifBlank { null }

                                if (streamUrl != null) {
                                    callback(newExtractorLink("KrakenFiles", serverName, streamUrl) {
                                        this.quality = quality
                                        this.referer = fixedUrl
                                    })
                                } else {
                                    loadExtractor(fixedUrl, data, subtitleCallback, callback)
                                }
                            } catch (_: Exception) {
                                loadExtractor(fixedUrl, data, subtitleCallback, callback)
                            }
                        }

                        else -> loadExtractor(fixedUrl, data, subtitleCallback, callback)
                    }
                }
            }
        }

        return true
    }

    companion object {
        private val DEAD_HOSTS = Regex("""(?i)letsup|zippyshare|mega(\.nz|\.co|$)""")
        private val NONCE_ACTION = Regex("""data:\{action:"([0-9a-f]{32})"\}""")
        private val EMBED_ACTION = Regex("""nonce:[^,]+,action:"([0-9a-f]{32})"""")
        private const val DEFAULT_NONCE_ACTION = "aa1208d27f29ca340c92c66d1926f13f"
        private const val DEFAULT_EMBED_ACTION = "2a3505c93b0035d3f455df82bf976b84"
    }
}
