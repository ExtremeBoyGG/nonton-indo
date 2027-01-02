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
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Login GfyMultimedx lewat halaman situs asli.
 *
 * Situs mewajibkan login untuk detail/putar, katalog bebas tanpa
 * login. Pengguna menyelesaikan login (termasuk kode yang dikirim
 * situs ke email) langsung di halaman situs dalam WebView, lalu
 * cookie sesi dari WebView disimpan dan dipakai plugin untuk
 * detail/putar. Tidak ada form login bawaan plugin.
 */
object GfyAuth {
    private const val MAIN_URL = "https://gfymultimedx.online"
    private const val ACCOUNT_URL = "https://gfymultimedx.online/akun/profil"
    private const val PREFS = "nonton_indo_prefs"
    private const val KEY_SESSION = "gfy_session_cookie"
    private const val KEY_SESSION_UA = "gfy_session_ua"
    private const val KEY_SAVED_AT = "gfy_session_saved_at"

    // Kunci lama dari form login bawaan yang sudah dihapus.
    private val LEGACY_KEYS = listOf(
        "gfy_email", "gfy_pending_cookie", "gfy_pending_email", "gfy_pending_token"
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sessionCookie(context: Context?): String? {
        if (context == null) return null
        return try {
            prefs(context).getString(KEY_SESSION, null)?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun sessionCookieMap(context: Context?): Map<String, String> =
        parseCookies(sessionCookie(context))

    /** UA WebView saat login; cookie anti-bot terikat UA ini. */
    fun sessionUserAgent(context: Context?): String? {
        if (context == null) return null
        return try {
            prefs(context).getString(KEY_SESSION_UA, null)?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun savedAt(context: Context): Long =
        try {
            prefs(context).getLong(KEY_SAVED_AT, 0L)
        } catch (_: Exception) {
            0L
        }

    private fun parseCookies(raw: String?): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        raw?.split(';')?.forEach { part ->
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank()) map[kv[0].trim()] = kv[1].trim()
        }
        return map
    }

    private fun cookieString(map: Map<String, String>): String =
        map.entries.joinToString("; ") { "${it.key}=${it.value}" }

    /** Perbarui cookie sesi tersimpan dari respons situs (rotasi sesi) secara aman. */
    fun mergeSessionCookies(context: Context?, fresh: Map<String, String>) {
        if (context == null || fresh.isEmpty()) return
        val current = parseCookies(sessionCookie(context))
        if (current.isEmpty()) return
        var changed = false
        for ((k, v) in fresh) {
            if (k.isBlank() || v.isBlank() || v.equals("deleted", true)) continue
            if (current[k] != v) {
                current[k] = v
                changed = true
            }
        }
        if (changed) {
            try {
                prefs(context).edit().putString(KEY_SESSION, cookieString(current)).apply()
            } catch (_: Exception) {
            }
        }
    }

    fun clearSession(context: Context?) {
        if (context == null) return
        try {
            val editor = prefs(context).edit()
                .remove(KEY_SESSION)
                .remove(KEY_SESSION_UA)
                .remove(KEY_SAVED_AT)
            LEGACY_KEYS.forEach { editor.remove(it) }
            editor.apply()
            val cm = CookieManager.getInstance()
            val raw = runCatching { cm.getCookie(MAIN_URL).orEmpty() }.getOrDefault("")
            for (part in raw.split(';')) {
                val name = part.substringBefore('=').trim()
                if (name.isNotBlank()) {
                    cm.setCookie(MAIN_URL, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                }
            }
            cm.flush()
        } catch (_: Exception) {
        }
    }

    private fun statusText(context: Context): String {
        val raw = sessionCookie(context) ?: return "Status: belum login."
        val count = parseCookies(raw).size
        val hasLaravel = parseCookies(raw).containsKey("laravel-session")
        val at = savedAt(context)
        val whenText = if (at > 0L) {
            " sejak " + SimpleDateFormat("d MMM yyyy HH:mm", Locale("id", "ID"))
                .format(Date(at))
        } else {
            ""
        }
        val extra = if (hasLaravel) " ($count cookie, sesi aktif)" else " ($count cookie)"
        return "Status: sudah login$whenText$extra."
    }

    /**
     * Ambil ringkasan akun (email, nama/status/paket/masa aktif) langsung dari
     * halaman resmi /akun/profil memakai sesi lokal perangkat. Password dan nilai
     * mentah cookie tidak pernah dibaca, disimpan, atau ditampilkan.
     */
    private fun fetchAccountSummary(context: Context, onResult: (String) -> Unit) {
        val cookie = sessionCookie(context)
        if (cookie.isNullOrBlank()) {
            onResult("Belum login.")
            return
        }
        val ua = sessionUserAgent(context)
            ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
        val handler = Handler(Looper.getMainLooper())
        Thread {
            val summary = try {
                val conn = (URL(ACCOUNT_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Cookie", cookie)
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Referer", "$MAIN_URL/")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml")
                }
                val code = conn.responseCode
                val finalUrl = conn.url?.toString().orEmpty()
                val body = runCatching {
                    (if (code in 200..399) conn.inputStream else conn.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                conn.disconnect()

                if (finalUrl.contains("/akun/masuk", ignoreCase = true) ||
                    code in 401..403
                ) {
                    "Info akun: sesi sudah habis atau perlu login ulang (HTTP $code)."
                } else {
                    val doc = Jsoup.parse(body)
                    doc.select("script, style, nav, footer, input[type=password]").remove()
                    val text = doc.body()?.text().orEmpty()
                    val email = Regex("""[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}""")
                        .find(text)?.value
                    val lines = doc.select("p, li, div, span, td, th, h1, h2, h3, h4, h5, strong, small")
                        .map { it.ownText().ifBlank { it.text() }.trim() }
                        .filter { it.length in 3..120 }
                        .distinct()
                    val keywords = listOf(
                        "premium", "vip", "aktif", "berakhir", "expired",
                        "masa aktif", "sisa", "paket", "langganan", "hari",
                        "status", "member", "nama", "akun", "kuota", "perangkat"
                    )
                    val matched = lines.filter { line ->
                        val lower = line.lowercase()
                        !lower.contains("password") && !lower.contains("kata sandi") &&
                            keywords.any { it in lower }
                    }.take(6)
                    buildString {
                        append("Info akun (dari /akun/profil):")
                        if (!email.isNullOrBlank()) append("\n• Email: ").append(email)
                        if (matched.isNotEmpty()) {
                            matched.forEach { append("\n• ").append(it) }
                        } else if (email.isNullOrBlank()) {
                            append("\n• Sesi aktif (HTTP ").append(code)
                                .append("). Tekan \"Buka halaman akun\" untuk melihat detail lengkap.")
                        }
                        append("\n• Password & cookie mentah: tidak ditampilkan demi keamanan.")
                    }
                }
            } catch (e: Exception) {
                "Info akun gagal dimuat: ${e.message ?: "koneksi bermasalah"}."
            }
            handler.post { onResult(summary) }
        }.start()
    }

    /** Dialog pengaturan plugin: login halaman situs, info akun, status, keluar. */
    fun showSettings(context: Context) {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val status = TextView(context)
        val accountInfo = TextView(context).apply {
            setPadding(0, pad / 2, 0, pad / 2)
        }
        val loginButton = Button(context).apply {
            text = "Login lewat halaman situs"
        }
        val refreshAccountButton = Button(context).apply {
            text = "Cek info akun"
        }
        val openAccountButton = Button(context).apply {
            text = "Buka halaman akun"
        }
        val logoutButton = Button(context).apply {
            text = "Keluar / hapus sesi"
        }
        val note = TextView(context).apply {
            setPadding(0, pad / 2, 0, 0)
            text = "Login dilakukan langsung di halaman situs GfyMultimedx, " +
                "termasuk memasukkan kode yang dikirim situs ke emailmu. " +
                "Sesudah masuk, tekan \"Sudah login, simpan sesi\". " +
                "Tanpa login, katalog tetap bisa dibuka; detail dan putar wajib login. " +
                "Bila sesi kedaluwarsa, login ulang lewat tombol di atas."
        }

        fun loadAccountIfLoggedIn() {
            if (sessionCookie(context) != null) {
                accountInfo.visibility = View.VISIBLE
                accountInfo.text = "Memuat info akun dari gfymultimedx.online..."
                fetchAccountSummary(context) { summary ->
                    accountInfo.text = summary
                }
            } else {
                accountInfo.visibility = View.GONE
                accountInfo.text = ""
            }
        }

        fun refreshStatus(message: String? = null) {
            status.text = message ?: statusText(context)
            val vis = if (sessionCookie(context) != null) View.VISIBLE else View.GONE
            refreshAccountButton.visibility = vis
            openAccountButton.visibility = vis
            logoutButton.visibility = vis
        }

        loginButton.setOnClickListener {
            showWebLogin(context) { message ->
                refreshStatus(message)
                loadAccountIfLoggedIn()
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
        refreshAccountButton.setOnClickListener {
            loadAccountIfLoggedIn()
        }
        openAccountButton.setOnClickListener {
            showAccountWebView(context)
        }
        logoutButton.setOnClickListener {
            clearSession(context)
            val message = "Sudah keluar. Sesi login di perangkat ini dihapus."
            refreshStatus(message)
            loadAccountIfLoggedIn()
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }

        layout.addView(status)
        layout.addView(accountInfo)
        layout.addView(loginButton)
        layout.addView(refreshAccountButton)
        layout.addView(openAccountButton)
        layout.addView(logoutButton)
        layout.addView(note)
        refreshStatus()
        loadAccountIfLoggedIn()

        AlertDialog.Builder(context)
            .setTitle("GfyMultimedx — Akun & Login")
            .setView(ScrollView(context).apply { addView(layout) })
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun isAllowedNavHost(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = uri?.host?.lowercase().orEmpty()
        return host == "gfymultimedx.online" ||
            host.endsWith(".gfymultimedx.online") ||
            host == "challenges.cloudflare.com" ||
            host.endsWith(".cloudflare.com") ||
            host.startsWith("accounts.google.") ||
            host.endsWith(".google.com") ||
            host.endsWith(".gstatic.com")
    }

    private fun isBlockedAdHost(uri: Uri?): Boolean {
        val host = uri?.host?.lowercase().orEmpty()
        return host == "quge5.com" || host.endsWith(".quge5.com")
    }

    private fun createConfiguredWebView(context: Context): WebView =
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            // Hapus penanda "; wv" agar login web standar berjalan normal.
            settings.userAgentString = settings.userAgentString
                ?.replace("; wv", "")
                ?.replace(Regex("""Version/\d+\.\d+\s*"""), "")
                ?.trim()
                ?: settings.userAgentString

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (isBlockedAdHost(request?.url)) {
                        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url
                    if (!isAllowedNavHost(uri)) {
                        return true
                    }
                    return false
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    if (!isAllowedNavHost(uri)) {
                        return true
                    }
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    runCatching { CookieManager.getInstance().flush() }
                }
            }

            // Blokir popup / popunder iklan agar tidak mengalihkan WebView.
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

    private fun buildWebContainer(
        context: Context,
        webView: WebView,
        homeUrl: String,
        homeLabel: String,
        hintText: String? = null,
        saveLabel: String? = null,
        onSave: (() -> Unit)? = null,
        closeLabel: String = "Tutup",
        onClose: (() -> Unit)? = null
    ): Pair<LinearLayout, Button?> {
        val d = context.resources.displayMetrics.density
        val gap = (4 * d).toInt()
        fun lp(weight: Float) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            setMargins(gap, gap, gap, gap)
        }
        var saveBtnRef: Button? = null
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(gap, gap, gap, gap)
            addView(makeTvButton(context, "←") { if (webView.canGoBack()) webView.goBack() }, lp(0.9f))
            addView(makeTvButton(context, "→") { if (webView.canGoForward()) webView.goForward() }, lp(0.9f))
            addView(makeTvButton(context, "↻") { webView.reload() }, lp(0.9f))
            if (saveLabel != null && onSave != null) {
                val sb = makeTvButton(context, saveLabel, Color.parseColor("#1F6FEB"), onSave)
                saveBtnRef = sb
                addView(sb, lp(1.8f))
            } else {
                addView(makeTvButton(context, homeLabel) { webView.loadUrl(homeUrl) }, lp(1.4f))
            }
            if (onClose != null) {
                addView(makeTvButton(context, closeLabel, Color.parseColor("#8B2635"), onClose), lp(1.3f))
            }
        }
        val isTv = isTvDevice(context)
        val desiredHeight = (context.resources.displayMetrics.heightPixels * if (isTv) 0.68f else 0.60f).toInt()
        val webFrame = FrameLayout(context).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desiredHeight)
            )
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            addView(navBar)
            if (!hintText.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = hintText
                    setTextColor(Color.parseColor("#F5C518"))
                    textSize = 11.5f
                    setPadding((8 * d).toInt(), (2 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
                })
            }
            addView(webFrame)
        }
        return root to saveBtnRef
    }

    private fun attachDialogWebViewFixes(dialog: AlertDialog, webView: WebView, onDismissExtra: (() -> Unit)? = null) {
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && webView.canGoBack()) {
                webView.goBack()
                true
            } else {
                false
            }
        }
        dialog.setOnDismissListener {
            onDismissExtra?.invoke()
            webView.destroy()
        }
        dialog.show()
        // AlertDialog tanpa EditText bawaan menandai window dengan FLAG_NOT_FOCUSABLE /
        // FLAG_ALT_FOCUSABLE_IM sehingga keyboard Android tidak mau muncul di input WebView.
        dialog.window?.let { win ->
            win.clearFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            )
            if (isTvDevice(dialog.context)) {
                win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            @Suppress("DEPRECATION")
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        webView.requestFocus(View.FOCUS_DOWN)
    }

    private fun showAccountWebView(context: Context) {
        val webView = createConfiguredWebView(context)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
        sessionCookieMap(context).forEach { (k, v) ->
            cm.setCookie(MAIN_URL, "$k=$v; Path=/")
        }
        cm.flush()
        var dialogRef: AlertDialog? = null
        val (view, _) = buildWebContainer(
            context, webView, ACCOUNT_URL, "Profil",
            closeLabel = "Tutup", onClose = { runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() } }
        )
        val dialog = AlertDialog.Builder(context)
            .setTitle("Akun GfyMultimedx")
            .setView(view)
            .create()
        dialogRef = dialog
        attachDialogWebViewFixes(dialog, webView)
        webView.loadUrl(ACCOUNT_URL)
    }

    /**
     * Verifikasi langsung ke /akun/profil memakai cookie WebView:
     * bila belum login situs me-redirect ke /akun/masuk; bila sudah login
     * halaman tetap di /akun/profil (HTTP 200). Lebih akurat daripada innerText
     * karena menu mobile sering tersembunyi di dalam drawer.
     */
    private fun verifySessionWithServer(
        cookie: String,
        ua: String,
        onResult: (Boolean?) -> Unit
    ) {
        val handler = Handler(Looper.getMainLooper())
        Thread {
            val status: Boolean? = try {
                val conn = (URL(ACCOUNT_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Cookie", cookie)
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Referer", "$MAIN_URL/")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml")
                }
                val code = conn.responseCode
                val finalUrl = conn.url?.toString().orEmpty()
                conn.disconnect()
                when {
                    finalUrl.contains("/akun/masuk", ignoreCase = true) || code in 401..403 -> false
                    code in 200..299 -> true
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
            handler.post { onResult(status) }
        }.start()
    }

    /**
     * Login di WebView situs asli: pengguna menyelesaikan login
     * langsung di halaman situs, lalu cookie sesi dari WebView
     * disimpan untuk plugin.
     */
    fun showWebLogin(context: Context, onDone: (String) -> Unit) {
        val webView = createConfiguredWebView(context)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val autoHandler = Handler(Looper.getMainLooper())
        var dialogRef: AlertDialog? = null
        var saveBtnRef: Button? = null
        var finished = false
        var checking = false

        fun attemptSave(isAuto: Boolean) {
            if (finished || checking) return
            val cm = CookieManager.getInstance()
            runCatching { cm.flush() }
            val currentUrl = webView.url.orEmpty()
            if (isAuto && (currentUrl.isBlank() ||
                    currentUrl.contains("/akun/masuk", ignoreCase = true) ||
                    currentUrl.contains("/_security/verify", ignoreCase = true))
            ) {
                return
            }
            val merged = LinkedHashMap<String, String>()
            listOf(MAIN_URL, "$MAIN_URL/", ACCOUNT_URL).distinct().forEach { u ->
                parseCookies(runCatching { cm.getCookie(u).orEmpty() }.getOrDefault("")).forEach { (k, v) ->
                    if (v.isNotBlank()) merged[k] = v
                }
            }
            val cookies = cookieString(merged)
            val ua = webView.settings.userAgentString.orEmpty()
            if (cookies.isBlank() || !merged.containsKey("laravel-session")) {
                if (!isAuto) {
                    Toast.makeText(
                        context,
                        "Belum ada cookie sesi dari situs. Selesaikan login di halaman situs dulu.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return
            }

            fun saveAndClose() {
                if (finished) return
                finished = true
                autoHandler.removeCallbacksAndMessages(null)
                val editor = prefs(context).edit()
                    .putString(KEY_SESSION, cookies)
                    .putString(KEY_SESSION_UA, ua)
                    .putLong(KEY_SAVED_AT, System.currentTimeMillis())
                LEGACY_KEYS.forEach { editor.remove(it) }
                editor.apply()
                runCatching { cm.flush() }
                runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() }
                onDone(
                    if (isAuto) "Sesi login GfyMultimedx otomatis tersimpan!"
                    else "Sesi login dari halaman situs tersimpan. Detail dan putar sekarang terbuka."
                )
            }

            checking = true
            if (!isAuto) {
                saveBtnRef?.isEnabled = false
                saveBtnRef?.text = "Cek..."
            }
            verifySessionWithServer(cookies, ua) { ok ->
                checking = false
                if (finished) return@verifySessionWithServer
                if (!isAuto) {
                    saveBtnRef?.isEnabled = true
                    saveBtnRef?.text = "Simpan"
                }
                when (ok) {
                    true -> saveAndClose()
                    false -> if (!isAuto) {
                        Toast.makeText(
                            context,
                            "Server menyatakan belum login (masih diarahkan ke /akun/masuk). Selesaikan login dulu lalu coba simpan lagi.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    null -> {
                        if (isAuto) return@verifySessionWithServer
                        // Fallback bila koneksi verifikasi gagal: cek selektor DOM/textContent (bukan innerText).
                        webView.evaluateJavascript(
                            "(function(){var hasLink=!!document.querySelector('a[href*=\"/akun/profil\"],a[href*=\"/akun/keluar\"],form[action*=\"keluar\"],form[action*=\"logout\"]');" +
                                "var t=document.body?document.body.textContent:'';" +
                                "return hasLink||/keluar|logout|profil/i.test(t);})()"
                        ) { result ->
                            if (result == "true") {
                                saveAndClose()
                            } else {
                                Toast.makeText(
                                    context,
                                    "Gagal memastikan sesi (koneksi bermasalah). Coba tekan tombol lagi.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            }
        }

        val (view, saveBtn) = buildWebContainer(
            context, webView, "$MAIN_URL/akun/masuk", "Masuk",
            hintText = "Otomatis tersimpan setelah login berhasil — atau klik \"Simpan\" di atas.",
            saveLabel = "Simpan",
            onSave = { attemptSave(false) },
            closeLabel = "Batal",
            onClose = {
                finished = true
                autoHandler.removeCallbacksAndMessages(null)
                runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() }
            }
        )
        saveBtnRef = saveBtn

        val dialog = AlertDialog.Builder(context)
            .setTitle("Login GfyMultimedx")
            .setView(view)
            .create()
        dialogRef = dialog
        attachDialogWebViewFixes(dialog, webView) {
            finished = true
            autoHandler.removeCallbacksAndMessages(null)
        }

        val pollTask = object : Runnable {
            override fun run() {
                if (finished) return
                attemptSave(true)
                if (!finished) autoHandler.postDelayed(this, 3500L)
            }
        }
        autoHandler.postDelayed(pollTask, 3500L)
        webView.loadUrl("$MAIN_URL/akun/masuk")
    }
}
