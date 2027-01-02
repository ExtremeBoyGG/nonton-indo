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
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Login akun resmi Bstation / Bilibili.tv (https://www.bilibili.tv/id) di WebView.
 *
 * Pengguna menyelesaikan login sendiri di halaman resmi situs (email/QR/dll.).
 * Password dan nilai mentah cookie tidak pernah disentuh, diekspor, atau ditampilkan;
 * hanya sesi lokal perangkat yang disimpan agar kualitas putar mengikuti hak akun sendiri
 * (tanpa login maksimal 480P pada OGV; dengan login sesuai hak akun hingga 720P/1080P).
 */
object BilibiliAuth {
    private const val MAIN_URL = "https://www.bilibili.tv/id"
    private const val ORIGIN_URL = "https://www.bilibili.tv"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val COOKIE_DOMAINS = listOf(
        "https://www.bilibili.tv",
        "https://www.bilibili.tv/id",
        "https://bilibili.tv",
        "https://api.bilibili.tv",
        "https://passport.bilibili.tv"
    )
    private val AUTH_COOKIE_NAMES = setOf(
        "sessdata", "dedeuserid", "bili_jct", "sid", "bstar_sid", "access_token", "bili_token"
    )
    private const val PREFS = "nonton_indo_prefs"
    private const val KEY_COOKIE = "bilibilitv_session_cookie"
    private const val KEY_UA = "bilibilitv_session_ua"
    private const val KEY_SAVED_AT = "bilibilitv_session_saved_at"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sessionCookie(context: Context?): String? {
        if (context == null) return null
        return try {
            prefs(context).getString(KEY_COOKIE, null)?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun sessionUserAgent(context: Context?): String? {
        if (context == null) return null
        return try {
            prefs(context).getString(KEY_UA, null)?.ifBlank { null }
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

    private fun parseCookieMap(raw: String?): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        raw?.split(';')?.forEach { part ->
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank()) {
                map[kv[0].trim()] = kv[1].trim()
            }
        }
        return map
    }

    private fun cookieCount(raw: String?): Int = parseCookieMap(raw).size

    private fun detectedAuthFlags(raw: String?): List<String> =
        parseCookieMap(raw).keys
            .filter { it.lowercase() in AUTH_COOKIE_NAMES }
            .sorted()

    private fun collectAllCookies(): String {
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }
        val merged = LinkedHashMap<String, String>()
        for (domain in COOKIE_DOMAINS) {
            val raw = runCatching { cm.getCookie(domain).orEmpty() }.getOrDefault("")
            parseCookieMap(raw).forEach { (k, v) ->
                if (v.isNotBlank()) merged[k] = v
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun clearSession(context: Context?) {
        if (context == null) return
        try {
            prefs(context).edit()
                .remove(KEY_COOKIE)
                .remove(KEY_UA)
                .remove(KEY_SAVED_AT)
                .apply()
            val cm = CookieManager.getInstance()
            for (domain in COOKIE_DOMAINS) {
                val raw = runCatching { cm.getCookie(domain).orEmpty() }.getOrDefault("")
                for (part in raw.split(';')) {
                    val name = part.substringBefore('=').trim()
                    if (name.isNotBlank()) {
                        cm.setCookie(domain, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                    }
                }
            }
            cm.flush()
        } catch (_: Exception) {
        }
    }

    private fun statusText(context: Context): String {
        val raw = sessionCookie(context)
            ?: return "Status: belum login (mode tamu: OGV hingga 480P, sebagian UGC hingga 720P, subtitle Indonesia aktif)."
        val count = cookieCount(raw)
        val at = savedAt(context)
        val whenText = if (at > 0L) {
            " sejak " + SimpleDateFormat("d MMM yyyy HH:mm", Locale("id", "ID"))
                .format(Date(at))
        } else {
            ""
        }
        val flags = detectedAuthFlags(raw)
        val authStatus = if (flags.isNotEmpty()) {
            "sesi akun terdeteksi (${flags.joinToString(", ")})"
        } else {
            "belum ada penanda akun — disarankan login ulang"
        }
        return buildString {
            append("Status: tersimpan").append(whenText)
            append("\n• Jumlah cookie: ").append(count)
            append("\n• Keterangan: ").append(authStatus)
            append("\n• Password & cookie mentah: tidak ditampilkan demi keamanan.")
        }
    }

    fun showSettings(context: Context) {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val status = TextView(context)
        val loginButton = Button(context).apply { text = "Login akun Bstation di WebView" }
        val openAccountButton = Button(context).apply { text = "Buka halaman Bstation" }
        val checkButton = Button(context).apply { text = "Cek status sesi" }
        val logoutButton = Button(context).apply { text = "Keluar / hapus sesi" }
        val note = TextView(context).apply {
            setPadding(0, pad / 2, 0, 0)
            text = "WebView login memakai tampilan desktop Bstation agar tombol \"Masuk\" (email/QR) " +
                "langsung terlihat dan tidak dialihkan ke aplikasi. " +
                "Setelah selesai login, tekan \"Sudah login, simpan sesi\". " +
                "Catatan: login Google kadang dibatasi oleh kebijakan keamanan Google di dalam WebView, " +
                "gunakan email/sandi atau QR di halaman resmi Bstation."
        }

        fun refreshStatus(message: String? = null) {
            status.text = message ?: statusText(context)
            val vis = if (sessionCookie(context) != null) View.VISIBLE else View.GONE
            openAccountButton.visibility = vis
            checkButton.visibility = vis
            logoutButton.visibility = vis
        }

        loginButton.setOnClickListener {
            showWebLogin(context) { message ->
                refreshStatus(message)
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
        openAccountButton.setOnClickListener {
            showAccountWebView(context)
        }
        checkButton.setOnClickListener {
            refreshStatus()
        }
        logoutButton.setOnClickListener {
            clearSession(context)
            val message = "Sudah keluar. Sesi Bstation di perangkat ini dihapus."
            refreshStatus(message)
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }

        layout.addView(status)
        layout.addView(loginButton)
        layout.addView(openAccountButton)
        layout.addView(checkButton)
        layout.addView(logoutButton)
        layout.addView(note)
        refreshStatus()

        AlertDialog.Builder(context)
            .setTitle("Bstation (Bilibili.tv) — Akun & Login")
            .setView(ScrollView(context).apply { addView(layout) })
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun isBlockedDeepLink(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase().orEmpty()
        return scheme.isNotEmpty() && scheme != "http" && scheme != "https" && scheme != "about" && scheme != "data" && scheme != "blob"
    }

    private fun prepareFocusableWebView(context: Context): WebView =
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            // UA desktop bersih tanpa "; wv" agar Bstation menampilkan modal login web (email/QR)
            // dan tidak memaksa redirect ke aplikasi Android.
            settings.userAgentString = DESKTOP_UA

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    if (isBlockedDeepLink(request?.url)) return true
                    return false
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    if (isBlockedDeepLink(uri)) return true
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    runCatching { CookieManager.getInstance().flush() }
                }
            }

            // Arahkan popup login / OAuth ke WebView yang sama agar tidak diam saja saat tombol diklik.
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val mainWeb = view ?: return false
                    val temp = WebView(context)
                    temp.settings.javaScriptEnabled = true
                    temp.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                            val target = request?.url
                            if (!isBlockedDeepLink(target) && target != null) {
                                mainWeb.loadUrl(target.toString())
                            }
                            v?.destroy()
                            return true
                        }
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    transport.webView = temp
                    resultMsg.sendToTarget()
                    return true
                }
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
        hintText: String? = null,
        saveLabel: String? = null,
        onSave: (() -> Unit)? = null,
        closeLabel: String = "Tutup",
        onClose: (() -> Unit)? = null
    ): LinearLayout {
        val d = context.resources.displayMetrics.density
        val gap = (4 * d).toInt()
        fun lp(weight: Float) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            setMargins(gap, gap, gap, gap)
        }
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(gap, gap, gap, gap)
            addView(makeTvButton(context, "←") { if (webView.canGoBack()) webView.goBack() }, lp(0.9f))
            addView(makeTvButton(context, "→") { if (webView.canGoForward()) webView.goForward() }, lp(0.9f))
            addView(makeTvButton(context, "↻") { webView.reload() }, lp(0.9f))
            if (saveLabel != null && onSave != null) {
                addView(makeTvButton(context, saveLabel, Color.parseColor("#1F6FEB"), onSave), lp(1.8f))
            }
            if (onClose != null) {
                addView(makeTvButton(context, closeLabel, Color.parseColor("#8B2635"), onClose), lp(1.3f))
            }
        }
        val isTv = isTvDevice(context)
        val desiredHeight = (context.resources.displayMetrics.heightPixels * if (isTv) 0.68f else 0.62f).toInt()
        val webFrame = FrameLayout(context).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desiredHeight)
            )
        }
        return LinearLayout(context).apply {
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
    }

    private fun applyKeyboardFix(dialog: AlertDialog, webView: WebView) {
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && webView.canGoBack()) {
                webView.goBack()
                true
            } else {
                false
            }
        }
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
        val webView = prepareFocusableWebView(context)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
        sessionCookie(context)?.split(';')?.forEach { part ->
            val trimmed = part.trim()
            if (trimmed.contains('=')) cm.setCookie(ORIGIN_URL, "$trimmed; Path=/")
        }
        cm.flush()
        var dialogRef: AlertDialog? = null
        val dialog = AlertDialog.Builder(context)
            .setTitle("Halaman Bstation")
            .setView(
                buildWebContainer(
                    context, webView,
                    closeLabel = "Tutup", onClose = { runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() } }
                )
            )
            .create()
        dialogRef = dialog
        dialog.setOnDismissListener { webView.destroy() }
        dialog.show()
        applyKeyboardFix(dialog, webView)
        webView.loadUrl(MAIN_URL)
    }

    private fun showWebLogin(context: Context, onDone: (String) -> Unit) {
        val webView = prepareFocusableWebView(context)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val initialCookies = collectAllCookies()
        val hadAuthAtOpen = detectedAuthFlags(initialCookies).isNotEmpty()
        val autoHandler = Handler(Looper.getMainLooper())
        var dialogRef: AlertDialog? = null
        var finished = false

        fun attemptSave(isAuto: Boolean) {
            if (finished) return
            val cookieStr = collectAllCookies()
            val flags = detectedAuthFlags(cookieStr)
            if (cookieStr.isBlank() || flags.isEmpty()) {
                if (!isAuto) {
                    val count = cookieCount(cookieStr)
                    Toast.makeText(
                        context,
                        "Belum terdeteksi sesi login akun ($count cookie tamu). Tekan \"Masuk\" di pojok kanan atas halaman, selesaikan login, lalu simpan sesi.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return
            }
            if (isAuto && hadAuthAtOpen && cookieStr == initialCookies) return
            finished = true
            autoHandler.removeCallbacksAndMessages(null)
            val ua = webView.settings.userAgentString.ifBlank { DESKTOP_UA }
            prefs(context).edit()
                .putString(KEY_COOKIE, cookieStr)
                .putString(KEY_UA, ua)
                .putLong(KEY_SAVED_AT, System.currentTimeMillis())
                .apply()
            runCatching { CookieManager.getInstance().flush() }
            runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() }
            onDone(
                if (isAuto) "Sesi Bstation otomatis tersimpan (${flags.joinToString(", ")})!"
                else "Sesi Bstation tersimpan (${flags.joinToString(", ")})! Kualitas video akan mengikuti hak akunmu."
            )
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("Login Bstation (bilibili.tv)")
            .setView(
                buildWebContainer(
                    context, webView,
                    hintText = "Otomatis tersimpan begitu selesai login/scan QR — atau klik \"Simpan\" di atas.",
                    saveLabel = "Simpan",
                    onSave = { attemptSave(false) },
                    closeLabel = "Batal",
                    onClose = {
                        finished = true
                        autoHandler.removeCallbacksAndMessages(null)
                        runCatching { if (dialogRef?.isShowing == true) dialogRef?.dismiss() }
                    }
                )
            )
            .create()
        dialogRef = dialog
        dialog.setOnDismissListener {
            finished = true
            autoHandler.removeCallbacksAndMessages(null)
            webView.destroy()
        }
        dialog.show()
        applyKeyboardFix(dialog, webView)

        val pollTask = object : Runnable {
            override fun run() {
                if (finished) return
                attemptSave(true)
                if (!finished) autoHandler.postDelayed(this, 2500L)
            }
        }
        autoHandler.postDelayed(pollTask, 2500L)
        webView.loadUrl(MAIN_URL)
    }
}
