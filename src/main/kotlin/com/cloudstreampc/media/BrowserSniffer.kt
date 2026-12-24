package com.cloudstreampc.media

import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Files
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CompletionStage

/**
 * The "WebView resolver" of CloudStream, for a PC: embed servers (VidLink, VidSrc, 2Embed...) hide their video behind
 * encrypted API calls, WASM and anti-bot scripts. Instead of re-implementing each one, REFA3Y opens the embed page in a
 * hidden copy of Edge / Chrome (driven through the DevTools protocol), presses play like a viewer would, and records the
 * real stream (HLS / MP4) the page asks for. That stream is then played in REFA3Y's own player - no iframe, no ads.
 */
object BrowserSniffer {
    private val log = LoggerFactory.getLogger("sniffer")
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "sniffer").apply { isDaemon = true } }

    class Hit(val url: String, val kind: String, val headers: Map<String, String>, val score: Double, val seconds: Double = 0.0)
    class Result(val media: List<Hit>, val note: String = "")

    // ------------------------------------------------------------ finding a browser
    fun browserPath(): String? {
        System.getenv("CSPC_BROWSER")?.takeIf { File(it).isFile }?.let { return it }
        val os = System.getProperty("os.name").lowercase()
        val cands = ArrayList<String>()
        if (os.contains("win")) {
            val roots = (listOfNotNull(System.getenv("PROGRAMFILES(X86)"), System.getenv("PROGRAMFILES"), System.getenv("LOCALAPPDATA")) +
                listOf("C:\\Program Files (x86)", "C:\\Program Files", System.getProperty("user.home") + "\\AppData\\Local")).distinct()   // fixed folders too: a start without environment variables still finds Edge
            for (r in roots) cands += listOf("Microsoft\\Edge\\Application\\msedge.exe", "Google\\Chrome\\Application\\chrome.exe", "BraveSoftware\\Brave-Browser\\Application\\brave.exe", "Chromium\\Application\\chrome.exe").map { "$r\\$it" }
        } else if (os.contains("mac")) {
            cands += listOf("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge", "/Applications/Chromium.app/Contents/MacOS/Chromium")
        } else {
            val dirs = (System.getenv("PATH") ?: "/usr/bin").split(':')
            for (n in listOf("google-chrome", "google-chrome-stable", "microsoft-edge", "chromium", "chromium-browser", "brave-browser")) for (d in dirs) cands += "$d/$n"
        }
        return cands.firstOrNull { File(it).isFile }
    }
    val available: Boolean get() = browserPath() != null

    // ------------------------------------------------------------ DevTools protocol connection
    private class Cdp(wsUrl: String) {
        private val ids = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
        val listeners = CopyOnWriteArrayList<(JsonObject) -> Unit>()
        @Volatile var closed = false
        private val ws: WebSocket
        init {
            val buf = StringBuilder()
            ws = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI(wsUrl), object : WebSocket.Listener {
                override fun onText(w: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    buf.append(data)
                    if (last) { val m = buf.toString(); buf.setLength(0); handle(m) }
                    w.request(1); return null
                }
                override fun onClose(w: WebSocket, code: Int, reason: String): CompletionStage<*>? { closed = true; pending.values.forEach { it.completeExceptionally(IllegalStateException("browser closed")) }; return null }
                override fun onError(w: WebSocket, error: Throwable) { closed = true; pending.values.forEach { it.completeExceptionally(error) } }
            }).get(10, TimeUnit.SECONDS)
        }
        private fun handle(msg: String) {
            val o = runCatching { Utils.json.parseToJsonElement(msg) as JsonObject }.getOrNull() ?: return
            val id = (o["id"] as? JsonPrimitive)?.intOrNull
            if (id != null) { pending.remove(id)?.complete(o); return }
            listeners.forEach { runCatching { it(o) } }
        }
        fun call(method: String, params: JsonObject = JsonObject(emptyMap()), session: String? = null, timeoutMs: Long = 15_000): JsonObject {
            val id = ids.getAndIncrement(); val f = CompletableFuture<JsonObject>(); pending[id] = f
            ws.sendText(buildJsonObject { put("id", id); put("method", method); put("params", params); if (session != null) put("sessionId", session) }.toString(), true)
            val r = try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (t: TimeoutException) { pending.remove(id); throw IllegalStateException("browser did not answer '$method'") }
            (r["error"] as? JsonObject)?.let { throw IllegalStateException("$method: " + ((it["message"] as? JsonPrimitive)?.contentOrNull ?: "error")) }
            return (r["result"] as? JsonObject) ?: JsonObject(emptyMap())
        }
        fun close() { runCatching { ws.sendClose(1000, "") } }
    }

    private class Browser(val proc: Process, val cdp: Cdp, val dir: File, val ua: String) { @Volatile var lastUsed = System.currentTimeMillis(); val active = AtomicInteger(0) }
    private val browserRef = AtomicReference<Browser?>(null)
    private class AdjSem(private var cur: Int) : Semaphore(cur) {
        fun setCap(n: Int) { val d = n - cur; cur = n; if (d > 0) release(d) else if (d < 0) reducePermits(-d) }
        fun capacity() = cur
    }
    private val gate = AdjSem(2)
    /** How many hidden browser pages may run at once (the control panel sets it: low-end PCs use 1). */
    fun setConcurrency(n: Int) = gate.setCap(n.coerceIn(1, 4))
    fun concurrency() = gate.capacity()
    /** True when every browser page is in use or somebody is already waiting for one. */
    fun busy() = gate.availablePermits() <= 0 || gate.hasQueuedThreads()
    /** True when the hidden browser is already running (the next sniff starts at once). */
    fun warm() = browserRef.get()?.let { it.proc.isAlive && !it.cdp.closed } == true
    /** Starts the hidden browser in the background so the first Play does not wait for a cold start (Edge needs 10-40 s the first time). */
    fun prewarm() { if (available) Thread({ runCatching { ensureBrowser() }.onFailure { log.info("browser pre-start: ${it.message}") } }, "browser-prewarm").apply { isDaemon = true }.start() }

    @Synchronized private fun ensureBrowser(): Browser {
        browserRef.get()?.let { if (it.proc.isAlive && !it.cdp.closed) { it.lastUsed = System.currentTimeMillis(); return it } else killBrowser(it) }
        val exe = browserPath() ?: throw IllegalStateException("No Edge or Chrome was found on this PC")
        val dir = Files.createTempDirectory("refa3y-browser").toFile()
        val args = mutableListOf(exe)
        if (!File(exe).name.contains("headless-shell")) args += "--headless=new"
        args += listOf("--remote-debugging-port=0", "--remote-allow-origins=*", "--user-data-dir=${dir.absolutePath}", "--no-first-run", "--no-default-browser-check",
            "--disable-gpu", "--mute-audio", "--autoplay-policy=no-user-gesture-required", "--disable-blink-features=AutomationControlled",
            "--disable-site-isolation-trials", "--disable-features=IsolateOrigins,site-per-process,Translate", "--disable-extensions", "--disable-background-networking",
            "--no-sandbox", "--window-size=1280,720", "about:blank")
        val pb = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val proc = pb.start()
        val portFile = File(dir, "DevToolsActivePort")
        val t0 = System.currentTimeMillis()
        while (!portFile.isFile && System.currentTimeMillis() - t0 < 45_000 && proc.isAlive) Thread.sleep(150)
        if (!portFile.isFile) { proc.destroyForcibly(); throw IllegalStateException("the browser did not start") }
        Thread.sleep(150)
        val lines = portFile.readLines()
        val cdp = Cdp("ws://127.0.0.1:${lines[0].trim()}${lines[1].trim()}")
        var ua = cdp.call("Browser.getVersion")["userAgent"]?.jsonPrimitive?.contentOrNull ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        ua = ua.replace("HeadlessChrome", "Chrome")
        cdp.call("Target.setDiscoverTargets", buildJsonObject { put("discover", true) })
        val b = Browser(proc, cdp, dir, ua)
        browserRef.set(b)
        log.info("browser started: ${File(exe).name}")
        pool.submit { while (true) {   // close the hidden browser a few minutes after the last use
            Thread.sleep(30_000)
            val cur = browserRef.get() ?: break
            if (cur !== b) break
            val keepMs = if (com.cloudstreampc.server.Admin.flag("warmUp", true)) 30 * 60_000L else 4 * 60_000L   // a closed browser costs 10-40 s at the next Play
            if (b.active.get() == 0 && System.currentTimeMillis() - b.lastUsed > keepMs) { killBrowser(b); break }
        } }
        return b
    }
    private fun killBrowser(b: Browser) {
        browserRef.compareAndSet(b, null)
        runCatching { b.cdp.close() }; runCatching { b.proc.destroyForcibly() }
        runCatching { Thread.sleep(300); b.dir.deleteRecursively() }
    }
    fun shutdown() { browserRef.get()?.let { killBrowser(it) } }

    // ------------------------------------------------------------ the sniffing itself
    class Opts(val minSeconds: Double = 1200.0, val timeoutMs: Long = 50_000, val wrapperUrl: String)

    private val BLOCKED = listOf("*.png", "*.png?*", "*.jpg", "*.jpg?*", "*.jpeg", "*.jpeg?*", "*.gif", "*.gif?*", "*.svg", "*.svg?*", "*.webp", "*.webp?*", "*.woff", "*.woff2", "*.ttf", "*.ico",
        "*disable-devtool*", "*doubleclick*", "*googlesyndication*", "*googletagmanager*", "*histats*", "*popads*", "*adsterra*", "*propeller*", "*exoclick*", "*popcash*", "*juicyads*")
    private val DEBUG = System.getenv("CSPC_SNIFF_DEBUG") != null
    private val STEALTH = "Object.defineProperty(navigator,'webdriver',{get:()=>undefined});window.open=function(){return null};"

    private fun jstr(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull

    private class Cand(val url: String, val headers: Map<String, String>)

    fun sniff(pageUrl: String, opts: Opts): Result {
        gate.acquire()
        val b = try { ensureBrowser() } catch (t: Throwable) { gate.release(); throw t }
        b.active.incrementAndGet()
        val cdp = b.cdp
        var ctxId: String? = null; var targetId: String? = null
        val hits = CopyOnWriteArrayList<Hit>()
        val seen = ConcurrentHashMap.newKeySet<String>()
        val t0 = System.currentTimeMillis()
        try {
            ctxId = cdp.call("Target.createBrowserContext", timeoutMs = 40_000)["browserContextId"]!!.jsonPrimitive.content
            targetId = cdp.call("Target.createTarget", buildJsonObject { put("url", "about:blank"); put("browserContextId", ctxId) })["targetId"]!!.jsonPrimitive.content
            val sid = cdp.call("Target.attachToTarget", buildJsonObject { put("targetId", targetId); put("flatten", true) })["sessionId"]!!.jsonPrimitive.content
            val reqHeaders = ConcurrentHashMap<String, Map<String, String>>()
            val myTarget = targetId; val myCtx = ctxId
            val listener: (JsonObject) -> Unit = l@{ ev ->
                val m = jstr(ev, "method") ?: return@l
                val p = ev["params"] as? JsonObject ?: return@l
                if (m == "Target.targetCreated") {   // pop-up ads: close them at once
                    val ti = p["targetInfo"] as? JsonObject ?: return@l
                    if (jstr(ti, "type") == "page" && jstr(ti, "targetId") != myTarget && jstr(ti, "browserContextId") == myCtx)
                        pool.submit { runCatching { cdp.call("Target.closeTarget", buildJsonObject { put("targetId", jstr(ti, "targetId")!!) }, null, 5000) } }
                    return@l
                }
                if (jstr(ev, "sessionId") != sid) return@l
                when (m) {
                    "Network.loadingFailed" -> if (DEBUG) log.info("failed ${jstr(p, "errorText")} ${jstr(p, "blockedReason")}")
                    "Network.requestWillBeSent" -> {
                        val id = jstr(p, "requestId") ?: return@l
                        val r = p["request"] as? JsonObject ?: return@l
                        reqHeaders[id] = (r["headers"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.contentOrNull ?: "" } ?: emptyMap()
                    }
                    "Network.responseReceived" -> {
                        val id = jstr(p, "requestId") ?: return@l
                        val r = p["response"] as? JsonObject ?: return@l
                        val url = jstr(r, "url") ?: return@l
                        val mime = (jstr(r, "mimeType") ?: "").lowercase()
                        val path = url.substringBefore('#').substringBefore('?').lowercase()
                        val status = (r["status"] as? JsonPrimitive)?.intOrNull ?: 0
                        if (DEBUG) log.info("resp $status $mime ${url.take(110)}")
                        if (status !in 200..299) return@l
                        val hdrs = (r["headers"] as? JsonObject)?.entries?.associate { it.key.lowercase() to (it.value.jsonPrimitive.contentOrNull ?: "") } ?: emptyMap()
                        val isM3u8 = mime.contains("mpegurl") || path.endsWith(".m3u8")
                        val isMp4 = mime.startsWith("video/") && !mime.contains("mp2t") || path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm")
                        if (!isM3u8 && !isMp4) return@l
                        if (!seen.add(url)) return@l
                        val sent = reqHeaders[id] ?: emptyMap()
                        val keep = sent.filterKeys { it.lowercase() in setOf("referer", "origin", "user-agent") }.mapKeys { it.key.split('-').joinToString("-") { w -> w.replaceFirstChar { c -> c.uppercase() } } }
                        if (isM3u8) pool.submit { runCatching { analyzeHls(cdp, sid, id, url, keep, opts, hits, b.ua) }.onFailure { log.debug("hls analysis: ${it.message}") } }
                        else {
                            val total = hdrs["content-range"]?.substringAfter('/')?.toLongOrNull() ?: hdrs["content-length"]?.toLongOrNull() ?: 0L
                            log.info("media response ${status} ${mime} total=$total ${url.take(100)}")
                            if (total >= 40_000_000L) { hits += Hit(url, "mp4", keep, total / 1e6); log.info("sniffed mp4 ${total / 1_000_000} MB: ${url.take(90)}") }
                        }
                    }
                }
            }
            cdp.listeners += listener
            try {
                cdp.call("Page.enable", session = sid); cdp.call("Network.enable", session = sid)
                cdp.call("Network.setBlockedURLs", buildJsonObject { put("urls", buildJsonArray { BLOCKED.forEach { add(it) } }) }, sid)
                cdp.call("Emulation.setUserAgentOverride", buildJsonObject { put("userAgent", b.ua) }, sid)
                cdp.call("Emulation.setDeviceMetricsOverride", buildJsonObject { put("width", 1280); put("height", 720); put("deviceScaleFactor", 1); put("mobile", false) }, sid)
                cdp.call("Page.addScriptToEvaluateOnNewDocument", buildJsonObject { put("source", STEALTH) }, sid)
                cdp.call("Page.navigate", buildJsonObject { put("url", opts.wrapperUrl) }, sid, 30_000)
                var lastClick = -1
                val clickAt = longArrayOf(1400, 3800, 6500, 10000, 14000, 19000, 25000, 33000)
                var bestAt = 0L
                while (System.currentTimeMillis() - t0 < opts.timeoutMs && !cdp.closed) {
                    Thread.sleep(150)
                    val el = System.currentTimeMillis() - t0
                    if (hits.isNotEmpty() && bestAt == 0L) bestAt = System.currentTimeMillis()
                    // a master playlist of a real film is the best there is: stop at once; a lone media playlist may still be followed by a better one
                    if (bestAt != 0L && System.currentTimeMillis() - bestAt > (if (hits.any { it.score >= 1e9 }) 500 else 1800)) break
                    val ci = clickAt.indexOfLast { el >= it }
                    if (ci > lastClick && hits.none { it.score >= 0 }) { lastClick = ci; runCatching { click(cdp, sid) } }
                }
            } finally { cdp.listeners.remove(listener) }
        } finally {
            runCatching { if (targetId != null) cdp.call("Target.closeTarget", buildJsonObject { put("targetId", targetId) }, null, 5000) }
            runCatching { if (ctxId != null) cdp.call("Target.disposeBrowserContext", buildJsonObject { put("browserContextId", ctxId) }, null, 5000) }
            b.lastUsed = System.currentTimeMillis(); b.active.decrementAndGet(); gate.release()
        }
        val sorted = hits.sortedByDescending { it.score }
        log.info("sniff ${pageUrl.take(70)}: ${sorted.size} stream(s) in ${System.currentTimeMillis() - t0} ms")
        return Result(sorted, if (sorted.isEmpty()) "no stream appeared" else "")
    }

    private fun click(cdp: Cdp, sid: String) {
        fun ev(type: String) = cdp.call("Input.dispatchMouseEvent", buildJsonObject { put("type", type); put("x", 640); put("y", 360); put("button", "left"); put("clickCount", 1) }, sid, 5000)
        ev("mouseMoved"); ev("mousePressed"); ev("mouseReleased")
        runCatching { cdp.call("Runtime.evaluate", buildJsonObject { put("expression",
            "document.querySelectorAll('video').forEach(function(v){v.muted=true;v.play().catch(function(){})});var b=document.querySelector('.playbtnx,#bigPlay,.jw-bigplay,.play-button,.vjs-big-play-button,#player-button,.fp-play,.plyr__control--overlaid');b&&b.click()") }, sid, 5000) }
    }

    private val extinf = Regex("""#EXTINF:([\d.]+)""")
    private fun analyzeHls(cdp: Cdp, sid: String, requestId: String, url: String, headers: Map<String, String>, opts: Opts, hits: MutableList<Hit>, ua: String) {
        Thread.sleep(60)
        var body: String? = null
        repeat(8) { if (body == null) { body = runCatching { val r = cdp.call("Network.getResponseBody", buildJsonObject { put("requestId", requestId) }, sid, 8000)
            val t = r["body"]!!.jsonPrimitive.content; if (r["base64Encoded"]?.jsonPrimitive?.booleanOrNull == true) String(java.util.Base64.getDecoder().decode(t)) else t }.getOrNull(); if (body == null) Thread.sleep(250) } }
        val text = body?.trim() ?: return
        if (!text.startsWith("#EXTM3U")) return
        val h = if (headers.keys.none { it.equals("user-agent", true) }) headers + ("User-Agent" to ua) else headers
        if (text.contains("#EXT-X-STREAM-INF")) {
            val bw = Regex("""BANDWIDTH=(\d+)""").findAll(text).maxOfOrNull { it.groupValues[1].toDouble() } ?: 0.0
            // an advert is also served as a master playlist: check how long the first variant really is
            val variant = text.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            var seconds = 0.0
            if (variant != null) runCatching {
                val vUrl = URI(url).resolve(variant.trim()).toString()
                val vt = String(Net.getBytes(vUrl, 20_000, h))
                seconds = extinf.findAll(vt).sumOf { it.groupValues[1].toDouble() }
            }
            if (seconds in 1.0..opts.minSeconds) { log.info("ignoring short stream (${seconds.toInt()} s): ${url.take(80)}"); return }
            hits += Hit(url, "hls", h, 1e9 + bw / 1000, seconds); log.info("sniffed HLS master (${seconds.toInt()} s, ${(bw / 1e6)} Mbit): ${url.take(90)}")
        } else {
            val seconds = extinf.findAll(text).sumOf { it.groupValues[1].toDouble() }
            if (seconds >= opts.minSeconds) { hits += Hit(url, "hls", h, seconds, seconds); log.info("sniffed HLS playlist (${seconds.toInt()} s): ${url.take(90)}") }
        }
    }
}
