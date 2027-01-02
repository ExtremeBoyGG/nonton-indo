package com.indo

import android.app.AlertDialog
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tools centang Cloudflare manual untuk LayarAsia.
 *
 * Host aktif situs memasang challenge Cloudflare yang di sebagian
 * jaringan tidak selesai lewat jalur otomatis. Di sini pengguna
 * membuka situsnya di WebView dan menyelesaikan verifikasi sekali;
 * cookie cf_clearance yang terbit disimpan beserta User-Agent
 * WebView yang sama persis (clearance terikat UA + IP), lalu dipakai
 * semua request plugin sebelum jalur otomatis dicoba.
 */
object LayarAsiaVerify {
    private const val PREFS = "nonton_indo_prefs"
    private const val KEY_COOKIE = "layarasia_cf_cookie"
    private const val KEY_UA = "layarasia_cf_ua"
    private const val KEY_TIME = "layarasia_cf_time"
    private const val KEY_HOST = "layarasia_cf_host"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Cookie + UA verifikasi manual tersimpan, bila ada. */
    fun saved(context: Context?): Pair<String, String>? {
        if (context == null) return null
        return try {
            val cookie = prefs(context).getString(KEY_COOKIE, null)?.ifBlank { null }
            val ua = prefs(context).getString(KEY_UA, null)?.ifBlank { null }
            if (cookie != null && ua != null) cookie to ua else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Simpan SELURUH cookie host + UA persis. Simpanan di
     * SharedPreferences aplikasi: tidak terhapus saat plugin
     * diperbarui dan tidak dihapus saat request gagal sesaat.
     */
    fun save(context: Context?, cookies: String, ua: String, host: String, preserveTime: Boolean = false) {
        if (context == null || cookies.isBlank() || ua.isBlank()) return
        try {
            val editor = prefs(context).edit()
                .putString(KEY_COOKIE, cookies)
                .putString(KEY_UA, ua)
                .putString(KEY_HOST, host)
            if (!preserveTime || prefs(context).getLong(KEY_TIME, 0L) <= 0L) {
                editor.putLong(KEY_TIME, System.currentTimeMillis())
            }
            editor.apply()
        } catch (_: Exception) {
        }
    }

    /**
     * Rolling refresh aman: jangan pernah menghapus cf_clearance saat
     * server mengirim Set-Cookie kosong, dan pertahankan waktu verifikasi
     * kecuali nilai cf_clearance benar-benar diperbarui Cloudflare.
     */
    fun refreshFromCookies(
        context: Context?,
        cookies: Map<String, String>,
        host: String
    ) {
        if (context == null || cookies.isEmpty()) return
        val current = saved(context) ?: return
        if (hostOf(savedHost(context).orEmpty()) != hostOf(host)) return
        val merged = LinkedHashMap<String, String>()
        for (pair in current.first.split(";")) {
            val name = pair.substringBefore("=").trim()
            if (name.isNotBlank() && pair.contains("=")) merged[name] = pair.trim()
        }
        val oldCf = merged["cf_clearance"]
        var changed = false
        var cfRotated = false
        for ((name, value) in cookies) {
            if (name.isBlank() || value.isBlank()) continue
            if (name == "cf_clearance" && value.length < 20) continue
            val newPair = "$name=$value"
            if (merged[name] != newPair) {
                merged[name] = newPair
                changed = true
                if (name == "cf_clearance" && oldCf != newPair) cfRotated = true
            }
        }
        if (changed && merged.containsKey("cf_clearance")) {
            save(context, merged.values.joinToString("; "), current.second, host, preserveTime = !cfRotated)
        }
    }

    private fun extractCookieValue(raw: String?, name: String): String? {
        raw?.split(';')?.forEach { part ->
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0].trim().equals(name, true)) {
                return kv[1].trim()
            }
        }
        return null
    }

    private fun collectCookies(urls: List<String>): String {
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }
        val merged = LinkedHashMap<String, String>()
        for (u in urls.distinct()) {
            val raw = runCatching { cm.getCookie(u).orEmpty() }.getOrDefault("")
            for (part in raw.split(';')) {
                val kv = part.trim().split('=', limit = 2)
                if (kv.size == 2 && kv[0].isNotBlank() && kv[1].isNotBlank()) {
                    merged[kv[0].trim()] = kv[1].trim()
                }
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /**
     * Panen cookie WebView (sesudah killer berhasil) hanya bila
     * belum ada cookie manual atau cookie lama memang sudah ditolak.
     */
    fun harvestWebViewCookies(context: Context?, host: String, overwriteExisting: Boolean = false) {
        if (context == null) return
        try {
            if (!overwriteExisting && saved(context) != null) return
            val cookies = collectCookies(listOf(host, "${host.trimEnd('/')}/", "https://layar.asia"))
            val cfVal = extractCookieValue(cookies, "cf_clearance")
            if (!cookies.isBlank() && cfVal != null && cfVal.length >= 20) {
                save(context, cookies, WebSettings.getDefaultUserAgent(context), host)
            }
        } catch (_: Exception) {
        }
    }

    private fun hostOf(url: String): String =
        Regex("""https?://([^/]+)""").find(url)?.groupValues?.getOrNull(1)
            ?.lowercase().orEmpty()

    /** Host tempat cookie verifikasi diterbitkan, bila tercatat. */
    fun savedHost(context: Context?): String? {
        if (context == null) return null
        return try {
            prefs(context).getString(KEY_HOST, null)?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        val savedHost = prefs(context).getString(KEY_HOST, null)
        prefs(context).edit()
            .remove(KEY_COOKIE).remove(KEY_UA).remove(KEY_TIME).remove(KEY_HOST)
            .apply()
        try {
            // Hanya cookie host LayarAsia; removeAllCookies akan ikut
            // menghapus sesi login plugin lain di WebView yang sama.
            val cm = CookieManager.getInstance()
            val hosts = listOfNotNull(
                savedHost,
                "https://server-2.layar.asia",
                "https://layar.asia"
            ).distinct()
            for (h in hosts) {
                val raw = runCatching { cm.getCookie(h).orEmpty() }.getOrDefault("")
                for (part in raw.split(';')) {
                    val name = part.substringBefore('=').trim()
                    if (name.isNotBlank()) {
                        cm.setCookie(h, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                    }
                }
            }
            cm.flush()
        } catch (_: Exception) {
        }
    }

    private fun formatAge(savedAtMillis: Long): String {
        val diff = (System.currentTimeMillis() - savedAtMillis).coerceAtLeast(0L)
        val minutes = diff / 60_000L
        val hours = minutes / 60L
        val days = hours / 24L
        return when {
            days > 0 -> "$days hari ${hours % 24} jam lalu"
            hours > 0 -> "$hours jam ${minutes % 60} menit lalu"
            minutes > 0 -> "$minutes menit lalu"
            else -> "baru saja"
        }
    }

    private fun statusText(context: Context, mainUrl: String): String {
        val pair = saved(context)
        val time = prefs(context).getLong(KEY_TIME, 0L)
        val host = prefs(context).getString(KEY_HOST, null)
        if (pair == null || time <= 0L) {
            return "Status cookie: belum ada verifikasi manual tersimpan."
        }
        val cookieParts = pair.first.split(";").map { it.trim() }.filter { it.contains("=") }
        val hasCf = cookieParts.any { it.startsWith("cf_clearance=") }
        val hostMatch = if (!host.isNullOrBlank()) {
            if (hostOf(host) == hostOf(mainUrl)) "cocok" else "berbeda ($host vs $mainUrl)"
        } else {
            "tidak tercatat"
        }
        val fmt = SimpleDateFormat("d MMM yyyy HH:mm", Locale("id", "ID"))
        return buildString {
            append("Info cookie verifikasi (nilai mentah tidak ditampilkan):")
            append("\n• Host: ").append(host ?: "-").append(" (").append(hostMatch).append(")")
            append("\n• Disimpan: ").append(fmt.format(Date(time))).append(" (").append(formatAge(time)).append(")")
            append("\n• Jumlah cookie: ").append(cookieParts.size)
            append("\n• cf_clearance: ").append(if (hasCf) "ADA" else "TIDAK ADA")
            append("\n• User-Agent tersimpan: ").append(if (pair.second.isNotBlank()) "ADA" else "TIDAK ADA")
        }
    }

    /** Tes langsung apakah cookie verifikasi saat ini masih diterima server dan mengembalikan katalog. */
    private fun checkCookieHealth(context: Context, mainUrl: String, onResult: (String) -> Unit) {
        val pair = saved(context)
        if (pair == null) {
            onResult("Tes koneksi: belum ada cookie tersimpan.")
            return
        }
        val handler = Handler(Looper.getMainLooper())
        Thread {
            val started = System.currentTimeMillis()
            val base = mainUrl.trimEnd('/')
            val result = try {
                val conn = (URL("$base/series/?order=update").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Cookie", pair.first)
                    setRequestProperty("User-Agent", pair.second)
                    setRequestProperty("Referer", "$base/")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml")
                }
                val code = conn.responseCode
                val body = runCatching {
                    (if (code in 200..399) conn.inputStream else conn.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                val elapsed = System.currentTimeMillis() - started
                conn.disconnect()
                val lower = body.lowercase()
                val isChallenge = lower.contains("just a moment") ||
                    lower.contains("challenges.cloudflare.com") ||
                    lower.contains("cf-chl") ||
                    lower.contains("attention required")
                when {
                    code == 200 && !isChallenge -> {
                        val cards = runCatching {
                            Jsoup.parse(body).select("article.bs, .listupd article, .film-item").size
                        }.getOrDefault(0)
                        val kb = body.length / 1024
                        "Tes kesehatan: SEHAT (HTTP 200, $cards judul terdeteksi, $kb KB, $elapsed ms). Cookie masih diterima server."
                    }
                    isChallenge || code == 403 ->
                        "Tes kesehatan: KEDALUWARSA / CHALLENGE (HTTP $code, $elapsed ms). Silakan centang ulang verifikasi Cloudflare."
                    else ->
                        "Tes kesehatan: BERMASALAH (HTTP $code, $elapsed ms). Coba centang ulang bila katalog kosong."
                }
            } catch (e: Exception) {
                val elapsed = System.currentTimeMillis() - started
                "Tes kesehatan: GAGAL TERHUBUNG (${e.message ?: "timeout"}, $elapsed ms)."
            }
            handler.post { onResult(result) }
        }.start()
    }

    fun showSettings(context: Context, mainUrl: String) {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val status = TextView(context).apply { text = statusText(context, mainUrl) }
        val healthView = TextView(context).apply {
            setPadding(0, pad / 2, 0, pad / 2)
        }
        val note = TextView(context).apply {
            text = "Bila beranda LayarAsia gelap/kosong atau tes kesehatan menunjukkan " +
                "kedaluwarsa/challenge, tekan \"Centang verifikasi Cloudflare\", " +
                "tunggu sampai katalog situs muncul, lalu tekan \"Simpan verifikasi\". " +
                "Verifikasi terikat jaringan dan perangkat ini; ganti jaringan/IP bisa membuatmu perlu centang ulang."
        }
        val checkButton = Button(context).apply { text = "Cek kesehatan cookie sekarang" }
        val openButton = Button(context).apply { text = "Centang verifikasi Cloudflare" }
        val clearButton = Button(context).apply { text = "Hapus verifikasi tersimpan" }

        fun runHealthCheck() {
            if (saved(context) == null) {
                healthView.text = "Tes kesehatan: belum ada cookie tersimpan."
                checkButton.visibility = View.GONE
                return
            }
            checkButton.visibility = View.VISIBLE
            healthView.text = "Tes kesehatan: mengecek koneksi ke $mainUrl..."
            checkCookieHealth(context, mainUrl) { msg ->
                healthView.text = msg
            }
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("LayarAsia — Kesehatan Cookie & Verifikasi")
            .setView(android.widget.ScrollView(context).apply { addView(layout) })
            .setNegativeButton("Tutup", null)
            .create()

        checkButton.setOnClickListener { runHealthCheck() }
        openButton.setOnClickListener {
            dialog.dismiss()
            openWebView(context, mainUrl)
        }
        clearButton.setOnClickListener {
            clear(context)
            status.text = statusText(context, mainUrl)
            runHealthCheck()
            Toast.makeText(context, "Verifikasi tersimpan dihapus.", Toast.LENGTH_LONG).show()
        }

        layout.addView(status)
        layout.addView(healthView)
        layout.addView(checkButton)
        layout.addView(openButton)
        layout.addView(clearButton)
        layout.addView(note)
        runHealthCheck()
        dialog.show()
    }

    private fun isAllowedVerifyHost(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = uri?.host?.lowercase().orEmpty()
        return host == "layar.asia" ||
            host.endsWith(".layar.asia") ||
            host == "layarasia.site" ||
            host.endsWith(".layarasia.site") ||
            host == "challenges.cloudflare.com" ||
            host.endsWith(".cloudflare.com")
    }

    private fun isTvDevice(context: Context): Boolean {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun makeTvButton(
        context: Context,
        label: String,
        bgColor: Int = Color.parseColor("#2B313C"),
        onClick: () -> Unit
    ): Button {
        val d = context.resources.displayMetrics.density
        val normal = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 6 * d
            setStroke((1 * d).toInt(), Color.parseColor("#444C56"))
        }
        val focused = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 6 * d
            setStroke((3 * d).toInt(), Color.parseColor("#F5C518"))
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
        return Button(context).apply {
            text = label
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 13f
            background = states
            minimumHeight = 0
            minHeight = (38 * d).toInt()
            minimumWidth = 0
            minWidth = 0
            setPadding((6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt())
            isFocusable = true
            isFocusableInTouchMode = false
            setOnClickListener { onClick() }
        }
    }

    private fun openWebView(context: Context, mainUrl: String) {
        val isTv = isTvDevice(context)
        val initialCf = extractCookieValue(
            collectCookies(listOf(mainUrl, "https://server-2.layar.asia", "https://layar.asia")),
            "cf_clearance"
        )
        val autoHandler = Handler(Looper.getMainLooper())
        var dialogRef: AlertDialog? = null
        var finished = false
        var pageLoaded = false
        var checkingDom = false
        var trySaveFn: ((Boolean) -> Unit)? = null

        val webView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return !isAllowedVerifyHost(request?.url)
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    return !isAllowedVerifyHost(uri)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    pageLoaded = false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoaded = true
                    runCatching { CookieManager.getInstance().flush() }
                    autoHandler.postDelayed({ trySaveFn?.invoke(true) }, 1200L)
                }
            }
            // Blokir popup / redirect iklan agar verifikasi Cloudflare tetap di layarasia.
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }
            isFocusable = true
            isFocusableInTouchMode = true
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {
                        if (!v.hasFocus()) v.requestFocus()
                    }
                }
                false
            }
        }
        val ua = WebSettings.getDefaultUserAgent(context)
        webView.settings.userAgentString = ua
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val d = context.resources.displayMetrics.density
        val gap = (4 * d).toInt()
        fun lp(weight: Float) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            setMargins(gap, gap, gap, gap)
        }

        val statusBanner = TextView(context).apply {
            text = "Otomatis tersimpan begitu verifikasi lolos — atau klik \"Simpan\" di atas."
            setTextColor(Color.parseColor("#F5C518"))
            textSize = 11.5f
            setPadding((8 * d).toInt(), (2 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
        }

        fun finishAndSave(cookies: String, origin: String, isAuto: Boolean) {
            if (finished) return
            finished = true
            autoHandler.removeCallbacksAndMessages(null)
            save(context, cookies, ua, origin)
            runCatching { CookieManager.getInstance().flush() }
            Toast.makeText(
                context,
                if (isAuto) "Katalog muncul & verifikasi tersimpan! Buka lagi LayarAsia."
                else "Verifikasi tersimpan! Buka lagi LayarAsia.",
                Toast.LENGTH_LONG
            ).show()
            runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() }
        }

        fun isChallengeTitleText(title: String): Boolean {
            val t = title.lowercase()
            return t.isBlank() ||
                t.contains("just a moment") ||
                t.contains("attention required") ||
                t.contains("checking your browser") ||
                t.contains("tunggu sebentar") ||
                t.contains("memverifikasi") ||
                t.contains("verifying") ||
                t.contains("security check") ||
                t.contains("one more step") ||
                t.contains("cloudflare")
        }

        fun attemptSave(isAuto: Boolean) {
            if (finished || (isAuto && checkingDom)) return
            val finalUrl = webView.url?.ifBlank { null } ?: mainUrl
            val pageTitle = webView.title.orEmpty()
            val challengeTitle = isChallengeTitleText(pageTitle)
            val origin = Regex("""https?://[^/]+""").find(finalUrl)?.value?.takeIf {
                isAllowedVerifyHost(runCatching { Uri.parse(it) }.getOrNull())
            } ?: mainUrl
            val cookies = collectCookies(listOf(finalUrl, origin, mainUrl, "https://server-2.layar.asia", "https://layar.asia"))
            val cfVal = extractCookieValue(cookies, "cf_clearance")
            val validCf = !cookies.isBlank() && cfVal != null && cfVal.length >= 20

            // Untuk auto-save: jangan pernah tutup dialog saat masih loading, judul kosong/challenge, atau belum selesai verifikasi.
            if (isAuto && (!validCf || !pageLoaded || challengeTitle)) return

            if (!validCf) {
                Toast.makeText(
                    context,
                    "Cookie verifikasi belum terbit. Selesaikan centangnya dan tunggu katalog situs muncul, lalu tekan Simpan lagi.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            // Pastikan DOM benar-benar tidak sedang di halaman challenge Cloudflare & katalog LayarAsia sudah tampil.
            checkingDom = true
            val domProbeJs = "(function(){" +
                "var body=(document.body&&document.body.innerText||'').toLowerCase();" +
                "var hasCf=!!(document.querySelector('#challenge-running,#challenge-stage,#challenge-form,#cf-spinner,iframe[src*=\"challenges.cloudflare.com\"]')" +
                "||body.indexOf('just a moment')!==-1||body.indexOf('checking your browser')!==-1" +
                "||body.indexOf('verify you are human')!==-1||body.indexOf('verifying you are human')!==-1" +
                "||body.indexOf('tunggu sebentar')!==-1||body.indexOf('verifikasi bahwa anda manusia')!==-1" +
                "||body.indexOf('memverifikasi bahwa anda')!==-1);" +
                "if(hasCf)return 'CF';" +
                "var cards=document.querySelectorAll('article.bs,.listupd article,.film-item,.releases,a[href*=\"/series/\"]').length;" +
                "return cards>=3?'READY':'WAIT';" +
                "})()"
            runCatching {
                webView.evaluateJavascript(domProbeJs) { raw ->
                    checkingDom = false
                    if (finished) return@evaluateJavascript
                    val state = raw?.trim()?.trim('"').orEmpty()
                    when (state) {
                        "READY" -> {
                            // Auto-save wajib menunggu DOM katalog benar-benar tampil (READY).
                            // Bila cf_clearance sama persis dengan awal namun katalog sudah tampil normal, boleh simpan.
                            if (!isAuto || cfVal != initialCf || !challengeTitle) {
                                finishAndSave(cookies, origin, isAuto)
                            }
                        }
                        "CF" -> {
                            if (!isAuto) {
                                Toast.makeText(
                                    context,
                                    "Verifikasi Cloudflare masih berjalan — tunggu sampai katalog LayarAsia muncul, lalu tekan Simpan lagi.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        else -> {
                            if (!isAuto) {
                                if (!challengeTitle) {
                                    finishAndSave(cookies, origin, false)
                                } else {
                                    Toast.makeText(
                                        context,
                                        "Halaman masih memuat — tunggu sampai katalog LayarAsia muncul, lalu tekan Simpan lagi.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }.onFailure {
                checkingDom = false
                if (!isAuto && !challengeTitle) finishAndSave(cookies, origin, false)
            }
        }
        trySaveFn = ::attemptSave

        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(gap, gap, gap, gap)
            addView(makeTvButton(context, "←") { if (webView.canGoBack()) webView.goBack() }, lp(0.9f))
            addView(makeTvButton(context, "→") { if (webView.canGoForward()) webView.goForward() }, lp(0.9f))
            addView(makeTvButton(context, "↻") { webView.reload() }, lp(0.9f))
            addView(
                makeTvButton(context, "Simpan", Color.parseColor("#1F6FEB")) { attemptSave(false) },
                lp(1.8f)
            )
            addView(
                makeTvButton(context, "Batal", Color.parseColor("#8B2635")) {
                    finished = true
                    autoHandler.removeCallbacksAndMessages(null)
                    runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() }
                },
                lp(1.3f)
            )
        }

        val desiredHeight = (context.resources.displayMetrics.heightPixels * if (isTv) 0.68f else 0.60f).toInt()
        val webFrame = FrameLayout(context).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desiredHeight)
            )
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            addView(navBar)
            addView(statusBanner)
            addView(webFrame)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("Verifikasi LayarAsia")
            .setView(container)
            .create()
        dialogRef = dialog
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && webView.canGoBack()) {
                webView.goBack()
                true
            } else {
                false
            }
        }
        dialog.setOnDismissListener {
            finished = true
            autoHandler.removeCallbacksAndMessages(null)
            webView.destroy()
        }
        dialog.show()
        dialog.window?.let { win ->
            win.clearFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            )
            if (isTv) {
                win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            @Suppress("DEPRECATION")
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        val pollTask = object : Runnable {
            override fun run() {
                if (finished) return
                attemptSave(true)
                if (!finished) autoHandler.postDelayed(this, 2500L)
            }
        }
        autoHandler.postDelayed(pollTask, 2500L)
        webView.loadUrl(mainUrl)
    }
}
