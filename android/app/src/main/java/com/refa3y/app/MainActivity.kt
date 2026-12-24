package com.refa3y.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Screen 1 "Server": start / stop and the addresses other devices type. Screen 2 "REFA3Y": the web app itself, in a WebView. */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadScheduledExecutor()
    private val BG = 0xFF0F1117.toInt(); private val CARD = 0xFF171A23.toInt(); private val LINE = 0xFF2A2F3F.toInt()
    private val TEXT = 0xFFE8EAF0.toInt(); private val DIM = 0xFF9AA3B5.toInt(); private val ACCENT = 0xFF6D8CFF.toInt()
    private val GOOD = 0xFF34D399.toInt(); private val BAD = 0xFFF87171.toInt(); private val WARN = 0xFFFBBF24.toInt()

    private lateinit var content: FrameLayout
    private lateinit var control: ScrollView
    private lateinit var web: WebView
    private lateinit var splash: TextView
    private lateinit var tabServer: TextView
    private lateinit var tabApp: TextView
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var statusSub: TextView
    private lateinit var mainBtn: Button
    private lateinit var addrBox: LinearLayout
    private lateinit var batteryBtn: Button
    private lateinit var storageBtn: Button

    @Volatile private var up = false
    private var loaded = false
    private var tab = 1
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var lastAddrKey = ""
    private var failed = false
    private var lastLoad = 0L

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = BG; window.navigationBarColor = 0xFF0B0D12.toInt()
        window.decorView.systemUiVisibility = 0
        buildUi()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        // first launch: the point of the app is to host REFA3Y, so start right away
        if (!prefs.getBoolean("launched", false)) { prefs.edit().putBoolean("launched", true).apply(); State.setWanted(this, true); State.setStatus(this, "starting"); ServerService.start(this) }
        else if (State.isWanted(this)) runCatching { ServerService.start(this) }
        selectTab(if (State.isWanted(this)) 1 else 0)
        pool.scheduleWithFixedDelay({ poll() }, 0, 2, TimeUnit.SECONDS)
    }

    // ------------------------------------------------------------------ UI
    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        web = WebView(this).apply {
            setBackgroundColor(BG)
            settings.apply {
                javaScriptEnabled = true; domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                loadWithOverviewMode = true; useWideViewPort = true
                allowFileAccess = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val h = r.url.host ?: return false
                    if (h == "127.0.0.1" || h == "localhost" || lanAddresses().any { it.second == h }) return false
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }; return true
                }
                override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                    if (r.isForMainFrame) { failed = true; loaded = false; showSplash("Could not open REFA3Y (${e.description}). Retrying…") }
                }
                override fun onPageFinished(v: WebView, url: String?) { if (failed) failed = false else hideSplash() }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                    if (customView != null) { cb.onCustomViewHidden(); return }
                    customView = view; customCb = cb
                    (window.decorView as FrameLayout).addView(view, FrameLayout.LayoutParams(-1, -1))
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    hideBars(true)
                }
                override fun onHideCustomView() { leaveFullscreen() }
            }
            setDownloadListener { url, _, _, _, _ -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
        }
        WebView.setWebContentsDebuggingEnabled(true)
        content.addView(web, FrameLayout.LayoutParams(-1, -1))
        splash = TextView(this).apply {
            setTextColor(DIM); textSize = 16f; gravity = Gravity.CENTER; setBackgroundColor(BG); setPadding(dp(32), 0, dp(32), 0)
            text = "Starting REFA3Y…"
        }
        content.addView(splash, FrameLayout.LayoutParams(-1, -1))

        control = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true }
        control.addView(buildControl())
        content.addView(control, FrameLayout.LayoutParams(-1, -1))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFF0B0D12.toInt()) }
        tabServer = tabView("Server") { selectTab(0) }
        tabApp = tabView("REFA3Y") { selectTab(1) }
        bar.addView(tabServer, LinearLayout.LayoutParams(0, dp(52), 1f)); bar.addView(tabApp, LinearLayout.LayoutParams(0, dp(52), 1f))
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }

    private fun tabView(label: String, click: () -> Unit) = TextView(this).apply {
        text = label; gravity = Gravity.CENTER; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setOnClickListener { click() }
    }

    private fun selectTab(t: Int) {
        tab = t
        control.visibility = if (t == 0) View.VISIBLE else View.GONE
        web.visibility = if (t == 1) View.VISIBLE else View.GONE
        splash.visibility = if (t == 1 && !loaded) View.VISIBLE else View.GONE
        tabServer.setTextColor(if (t == 0) ACCENT else DIM); tabApp.setTextColor(if (t == 1) ACCENT else DIM)
        if (t == 0) refreshControl()
    }

    private fun showSplash(msg: String) { splash.text = msg; if (tab == 1) splash.visibility = View.VISIBLE }
    private fun hideSplash() { loaded = true; splash.visibility = View.GONE }

    private fun round(color: Int, r: Int = 14, stroke: Int = 0) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }

    private fun label(t: String, size: Float = 14f, color: Int = TEXT, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(t: String, primary: Boolean = false, click: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 14f; setTextColor(if (primary) Color.WHITE else TEXT)
        background = round(if (primary) ACCENT else 0xFF1F2330.toInt(), 12, if (primary) 0 else LINE)
        stateListAnimator = null; minHeight = dp(46); minimumHeight = dp(46)
        setOnClickListener { click() }
    }

    private fun card(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = round(CARD, 16, LINE); setPadding(dp(16), dp(14), dp(16), dp(14))
        v.forEach { addView(it) }
    }

    private fun LinearLayout.add(v: View, top: Int = 12) { addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }) }

    private fun buildControl(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(24), dp(16), dp(24)) }
        col.addView(label("REFA3Y", 28f, TEXT, true))
        col.addView(label("Your streaming server, running on this phone", 14f, DIM))

        // status card
        statusDot = View(this)
        statusText = label("Stopped", 20f, TEXT, true)
        statusSub = label("", 13f, DIM)
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(statusDot, LinearLayout.LayoutParams(dp(14), dp(14)).apply { rightMargin = dp(10) })
        head.addView(statusText)
        mainBtn = button("Start server", true) { toggleServer() }
        val st = card(head, statusSub.also { it.setPadding(0, dp(6), 0, 0) })
        st.add(mainBtn, 14)
        col.add(st, 20)

        // addresses
        addrBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.add(addrBox, 14)

        // settings
        val auto = Switch(this).apply {
            text = "Start when the phone boots"; setTextColor(TEXT); textSize = 14f
            isChecked = getSharedPreferences("prefs", MODE_PRIVATE).getBoolean("autostart", true)
            setOnCheckedChangeListener { _, on -> getSharedPreferences("prefs", MODE_PRIVATE).edit().putBoolean("autostart", on).apply() }
        }
        batteryBtn = button("Keep running 24/7 (turn off battery limits)") { askBattery() }
        storageBtn = button("Allow access to videos on this phone") { askStorage() }
        val set = card(label("Make it reliable", 16f, TEXT, true), label("Android stops background apps to save battery. Allow these so other devices can always reach REFA3Y.", 13f, DIM).also { it.setPadding(0, dp(4), 0, 0) })
        set.add(batteryBtn); set.add(storageBtn); set.add(auto, 14)
        col.add(set, 14)

        val tools = card(label("Help", 16f, TEXT, true))
        tools.add(button("Open REFA3Y in the phone's browser") { openBrowser() })
        tools.add(button("Share error log") { shareLog() }, 10)
        tools.add(label("If something does not work, press “Share error log” and send it to the developer.", 12f, DIM), 10)
        col.add(tools, 14)
        col.add(label("REFA3Y for Android 1.0 · same server as the Windows version", 12f, DIM).also { it.gravity = Gravity.CENTER }, 18)
        return col
    }

    // ------------------------------------------------------------------ state
    private fun poll() {
        val ok = runCatching {
            val c = URL("http://127.0.0.1:$HTTP_PORT/api/status").openConnection() as HttpURLConnection
            c.connectTimeout = 1200; c.readTimeout = 2500
            val code = c.responseCode; c.inputStream.use { it.readBytes() }; c.disconnect(); code == 200
        }.getOrDefault(false)
        ui.post {
            val was = up; up = ok
            if (ok && !loaded && System.currentTimeMillis() - lastLoad > 6000) { lastLoad = System.currentTimeMillis(); web.loadUrl("http://127.0.0.1:$HTTP_PORT/") }
            if (!ok && tab == 1 && !loaded) {
                val (s, e) = State.status(this)
                showSplash(when { s == "error" -> "REFA3Y could not start:\n$e"; State.isWanted(this) -> "Starting REFA3Y…"; else -> "The server is stopped.\nOpen the Server tab and press Start." })
            }
            if (!ok && was) loaded = false
            refreshControl()
        }
    }

    private fun refreshControl() {
        val (s, err) = State.status(this)
        val wanted = State.isWanted(this)
        val (color, title, sub) = when {
            up -> Triple(GOOD, "Running", "REFA3Y is serving this phone and other devices on your network.")
            s == "error" -> Triple(BAD, "Problem", err.ifBlank { "The server could not start." })
            wanted -> Triple(WARN, "Starting…", "The first start unpacks the app and takes up to a minute.")
            else -> Triple(DIM, "Stopped", "Other devices cannot open REFA3Y until you start it.")
        }
        statusDot.background = round(color, 7); statusText.text = title; statusSub.text = sub
        mainBtn.text = if (up || wanted) "Stop server" else "Start server"
        mainBtn.background = round(if (up || wanted) 0xFF3A1F25.toInt() else ACCENT, 12, if (up || wanted) BAD else 0)
        val pm = getSystemService(PowerManager::class.java)
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        batteryBtn.text = if (batOk) "✓ Battery limits are off for REFA3Y" else "Keep running 24/7 (turn off battery limits)"
        batteryBtn.isEnabled = !batOk
        val stOk = if (Build.VERSION.SDK_INT < 30) checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED else Environment.isExternalStorageManager()
        storageBtn.text = if (stOk) "✓ REFA3Y can read videos on this phone" else "Allow access to videos on this phone"
        storageBtn.isEnabled = !stOk

        val addrs = lanAddresses()
        val key = addrs.toString() + up
        if (key != lastAddrKey) {
            lastAddrKey = key
            addrBox.removeAllViews()
            if (addrs.isEmpty()) {
                addrBox.addView(card(label("Not on a network", 16f, WARN, true), label("Connect this phone to your Wi-Fi (or turn on its hotspot) so other devices can reach it.", 13f, DIM).also { it.setPadding(0, dp(4), 0, 0) }))
            } else {
                val c = card(label("Open this on your TV, laptop or other phones", 14f, DIM))
                addrs.forEach { (n, ip) ->
                    val url = "http://$ip:$HTTP_PORT"
                    c.add(label("$n  ·  REFA3Y", 12f, DIM), 12)
                    c.addView(label(url, 22f, ACCENT, true).also { it.setOnClickListener { copy(url) } })
                    c.add(label("Jellyfin apps (LG / Android TV)  ·  $ip:$JELLYFIN_PORT", 12f, DIM), 6)
                    c.addView(label("http://$ip:$JELLYFIN_PORT", 15f, TEXT).also { it.setOnClickListener { copy("http://$ip:$JELLYFIN_PORT") } })
                }
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val first = "http://${addrs.first().second}:$HTTP_PORT"
                row.addView(button("Copy address") { copy(first) }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
                row.addView(button("Share") { share(first) }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) })
                c.add(row, 16)
                c.add(label("Devices must be on the same Wi-Fi. If a device cannot connect, turn off “AP / client isolation” in the router settings.", 12f, DIM), 10)
                addrBox.addView(c)
            }
        }
    }

    // ------------------------------------------------------------------ actions
    private fun toggleServer() {
        if (up || State.isWanted(this)) { ServerService.stop(this); State.setStatus(this, "stopped"); loaded = false; up = false; refreshControl() }
        else {
            State.setStatus(this, "starting"); State.setWanted(this, true); ServerService.start(this); loaded = false; refreshControl()
        }
    }

    private fun copy(t: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("REFA3Y", t))
        Toast.makeText(this, "Copied $t", Toast.LENGTH_SHORT).show()
    }

    private fun share(t: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Open REFA3Y: $t"), "Share address"))
    }

    private fun openBrowser() {
        val ip = lanAddresses().firstOrNull()?.second ?: "127.0.0.1"
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$ip:$HTTP_PORT"))) }
    }

    private fun askBattery() {
        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            .onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT < 30) { requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 2); return }
        runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
            .onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }

    private fun shareLog() {
        val log = State.logText(this).ifBlank { "(the log is empty - start the server first)" }
        val head = "REFA3Y Android 1.0 · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL} · ABI ${Build.SUPPORTED_ABIS.joinToString()}\n" +
            "status: ${State.status(this).first} ${State.status(this).second}\n\n"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "REFA3Y log").putExtra(Intent.EXTRA_TEXT, head + log), "Share log"))
    }

    private fun leaveFullscreen() {
        val v = customView ?: return
        (window.decorView as FrameLayout).removeView(v)
        customView = null; customCb?.onCustomViewHidden(); customCb = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        hideBars(false)
    }

    @Suppress("DEPRECATION")
    private fun hideBars(hide: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            if (hide) { c.hide(WindowInsets.Type.systemBars()); c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
            else c.show(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = if (hide) (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE) else 0
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            customView != null -> leaveFullscreen()
            tab == 1 && web.canGoBack() -> web.goBack()
            else -> moveTaskToBack(true)
        }
    }

    override fun onResume() { super.onResume(); refreshControl() }
    override fun onDestroy() { pool.shutdownNow(); runCatching { web.destroy() }; super.onDestroy() }
}
