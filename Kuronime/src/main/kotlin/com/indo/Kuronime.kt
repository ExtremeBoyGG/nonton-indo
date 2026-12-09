package com.indo

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * kuronime.sbs is an Inertia.js (Laravel + Svelte) site: every page carries its data as JSON in
 * `script[data-page=app]`. Episode sources are not in the page; they come from
 * POST /api/v1/episodes/{slug}/stream, which needs the XSRF cookie from /api/v1/csrf-token and
 * an ECDH P-256 public key (`k`). The answer is AES-GCM encrypted with a key derived by
 * HKDF-SHA256 (salt = our public key, info = "kuro-response-v1:stream", AAD = "v1:stream").
 */
class Kuronime : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    override var name = "Kuronime"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "latest" to "Episode Terbaru",
        "status=ongoing" to "Ongoing",
        "status=completed" to "Completed",
        "type=movie" to "Movie",
        "" to "Daftar Anime",
    )

    // ---- page data ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaPage(val component: String? = null, val props: Props? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Props(
        val anime: Any? = null, // a list on archive pages, an object on anime/episode pages
        val latest: Latest? = null,
        val episodes: List<EpisodeItem>? = null,
        val pagination: Pagination? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Latest(val all: List<AnimeItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Pagination(val page: Int? = null, val lastPage: Int? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Label(val label: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeItem(
        val title: String? = null,
        val href: String? = null,
        val poster: String? = null,
        val banner: String? = null,
        val type: String? = null,
        val year: Int? = null,
        val episode: Int? = null,
        val description: String? = null,
        val status: String? = null,
        val score: Double? = null,
        val trailer: String? = null,
        val genres: List<Label>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeItem(val number: Int? = null, val title: String? = null, val href: String? = null)

    private fun pageData(doc: Document): InertiaPage? =
        tryParseJson<InertiaPage>(doc.selectFirst("script[data-page=app]")?.data())

    private fun animeList(props: Props?): List<AnimeItem> {
        val raw = props?.anime as? List<*> ?: return props?.latest?.all.orEmpty()
        return raw.mapNotNull { tryParseJson<AnimeItem>(it?.toJson()) }
    }

    private fun animeObject(props: Props?): AnimeItem? =
        (props?.anime as? Map<*, *>)?.let { tryParseJson<AnimeItem>(it.toJson()) }

    private fun tvType(type: String?) = when (type?.lowercase()) {
        "movie" -> TvType.AnimeMovie
        "ova", "special" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun AnimeItem.toSearch(): SearchResponse? {
        val link = href?.let { fixUrl(it) } ?: return null
        val name = title?.trim()?.ifBlank { null } ?: return null
        val item = this
        return newAnimeSearchResponse(name, link, tvType(type)) {
            posterUrl = item.poster
            year = item.year
            addSub(item.episode)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val query = request.data.let { if (it.isBlank()) "" else "?$it" }
        val url = when {
            request.data == "latest" -> if (page > 1) "$mainUrl/page/$page" else mainUrl
            page > 1 -> "$mainUrl/anime/page/$page$query"
            else -> "$mainUrl/anime$query"
        }
        val props = pageData(app.get(url).document)?.props
        val items = animeList(props).mapNotNull { it.toSearch() }.distinctBy { it.url }
        val hasNext = props?.pagination?.let { (it.page ?: page) < (it.lastPage ?: 0) } ?: (page == 1)
        return newHomePageResponse(HomePageList(request.name, items), hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        return animeList(pageData(app.get("$mainUrl/anime?q=$q").document)?.props)
            .mapNotNull { it.toSearch() }
    }

    override suspend fun load(url: String): LoadResponse {
        var page = pageData(app.get(url).document) ?: throw ErrorLoadingException("No page data")
        // Episode links (from "Episode Terbaru") open the anime they belong to.
        if (page.component?.startsWith("episode") == true) {
            val animeHref = animeObject(page.props)?.href ?: throw ErrorLoadingException("Anime not found")
            page = pageData(app.get(fixUrl(animeHref)).document) ?: throw ErrorLoadingException("No page data")
        }
        val anime = animeObject(page.props) ?: throw ErrorLoadingException("Anime not found")
        val title = anime.title ?: throw ErrorLoadingException("Title not found")
        val animeUrl = anime.href?.let { fixUrl(it) } ?: url

        val episodes = page.props?.episodes.orEmpty().mapNotNull { ep ->
            val href = ep.href ?: return@mapNotNull null
            newEpisode(fixUrl(href)) {
                this.name = ep.number?.let { "Episode $it" } ?: ep.title
                this.episode = ep.number
            }
        }.distinctBy { it.data }.sortedBy { it.episode }

        return newAnimeLoadResponse(title, animeUrl, tvType(anime.type)) {
            engName = title
            posterUrl = anime.poster
            backgroundPosterUrl = anime.banner ?: anime.poster
            year = anime.year
            plot = anime.description
            tags = anime.genres?.mapNotNull { it.label }
            showStatus = when (anime.status?.lowercase()) {
                "ongoing" -> ShowStatus.Ongoing
                "completed" -> ShowStatus.Completed
                else -> null
            }
            anime.score?.let { score = Score.from10(it) }
            addTrailer(anime.trailer)
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // ---- sources ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Envelope(val v: Int? = null, val k: String? = null, val n: String? = null, val c: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Stream(val url: String? = null, val isWaiting: Boolean? = null, val reason: String? = null)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val slug = data.trimEnd('/').substringAfterLast('/')
        val url = fetchStream(slug, data)?.url ?: return false
        // The master playlist keeps audio in its own rendition (EXT-X-MEDIA TYPE=AUDIO); splitting it
        // per variant would leave video-only playlists, so hand the master to the player as is.
        callback(
            newExtractorLink(name, "$name VIP", url, ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    private suspend fun fetchStream(slug: String, referer: String): Stream? {
        val tokenRes = app.get(
            "$mainUrl/api/v1/csrf-token",
            headers = mapOf("Accept" to "application/json"),
            referer = referer
        )
        val cookies = tokenRes.cookies
        val xsrf = cookies.entries.firstOrNull { it.key.endsWith("-xsrf") }?.value
            ?.let { URLDecoder.decode(it, "UTF-8") } ?: return null

        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        val rawPublic = byteArrayOf(4) + publicKey.w.affineX.toFixed(32) + publicKey.w.affineY.toFixed(32)

        val res = app.post(
            "$mainUrl/api/v1/episodes/$slug/stream",
            headers = mapOf(
                "Accept" to "application/json",
                "X-Requested-With" to "XMLHttpRequest",
                "X-XSRF-TOKEN" to xsrf,
                "Origin" to mainUrl,
            ),
            referer = referer,
            cookies = cookies,
            json = mapOf("k" to rawPublic.b64url())
        ).text
        val envelope = tryParseJson<Envelope>(res)
        val serverKeyText = envelope?.k
        val nonce = envelope?.n
        val cipherText = envelope?.c
        if (envelope?.v != 1 || serverKeyText == null || nonce == null || cipherText == null) {
            return tryParseJson<Stream>(res)
        }

        val serverRaw = serverKeyText.unb64url()
        val serverKey = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(
                ECPoint(BigInteger(1, serverRaw.copyOfRange(1, 33)), BigInteger(1, serverRaw.copyOfRange(33, 65))),
                publicKey.params
            )
        )
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(serverKey, true)
            generateSecret()
        }
        val aesKey = hkdfSha256(shared, salt = rawPublic, info = "kuro-response-v1:stream".toByteArray())
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, nonce.unb64url()))
            updateAAD("v1:stream".toByteArray())
            doFinal(cipherText.unb64url())
        }
        return tryParseJson<Stream>(String(plain))
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        return mac.doFinal(info + byteArrayOf(1)).copyOf(32)
    }

    private fun BigInteger.toFixed(size: Int): ByteArray {
        val bytes = toByteArray()
        return when {
            bytes.size == size -> bytes
            bytes.size > size -> bytes.copyOfRange(bytes.size - size, bytes.size)
            else -> ByteArray(size - bytes.size) + bytes
        }
    }

    private val b64Flags = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    private fun ByteArray.b64url(): String = android.util.Base64.encodeToString(this, b64Flags)
    private fun String.unb64url(): ByteArray = android.util.Base64.decode(this, b64Flags)
}
