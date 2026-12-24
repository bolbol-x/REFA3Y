package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.media.BrowserSniffer
import com.cloudstreampc.media.Ffmpeg
import com.cloudstreampc.repo.RepositoryManager
import com.cloudstreampc.sources.Embeds
import com.cloudstreampc.sources.Stremio
import com.cloudstreampc.util.Utils
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The REFA3Y control panel (web/admin.html, opened by REFA3Y.exe): sources on/off, what is playing, the PC's specs and limits,
 * and a list of devices that can be blocked. Everything under /admin/api answers only the PC that runs REFA3Y itself.
 */
object Admin {
    private val log = LoggerFactory.getLogger("admin")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var onQuit: (() -> Unit)? = null
    private val started = System.currentTimeMillis()

    // ------------------------------------------------------------------------------------------ small settings
    private val prefs = ConcurrentHashMap<String, String>()
    fun pref(k: String, def: String): String = prefs[k] ?: (runCatching { Db.getSetting("adm.$k") }.getOrNull() ?: def).also { prefs[k] = it }
    fun flag(k: String, def: Boolean) = pref(k, def.toString()) == "true"
    private fun setPref(k: String, v: String) { prefs[k] = v; Db.setSetting("adm.$k", v) }

    /** Applies the saved limits (browser count...) - called at start and after every change. */
    fun applyPrefs() {
        val n = pref("browsers", "2").toIntOrNull() ?: 2
        BrowserSniffer.setConcurrency(n)
    }

    // ------------------------------------------------------------------------------------------ devices + block list
    class Device(val key: String) {
        @Volatile var ip = ""; @Volatile var name = ""; @Volatile var client = ""; @Volatile var deviceId = ""
        val first = System.currentTimeMillis(); @Volatile var last = first
        val requests = AtomicLong(); val blockedHits = AtomicLong()
    }
    private val devices = ConcurrentHashMap<String, Device>()
    private class Blocked(val ip: String, val deviceId: String, val label: String, val at: Long)
    @Volatile private var blocked: List<Blocked> = emptyList()
    @Volatile private var blockedLoaded = false

    private fun loadBlocked() {
        if (blockedLoaded) return
        blockedLoaded = true
        blocked = runCatching {
            (Utils.json.parseToJsonElement(Db.getSetting("adm.blocked") ?: "[]") as JsonArray).map { e ->
                val o = e as JsonObject
                Blocked(o.s("ip"), o.s("id"), o.s("label"), (o["at"] as? JsonPrimitive)?.longOrNull ?: 0)
            }
        }.getOrDefault(emptyList())
    }
    private fun saveBlocked() = Db.setSetting("adm.blocked", JsonArray(blocked.map { b -> buildJsonObject { put("ip", b.ip); put("id", b.deviceId); put("label", b.label); put("at", b.at) } }).toString())
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun cleanIp(a: String) = a.removePrefix("::ffff:").substringBefore('%')
    private fun isOwn(ip: String) = ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip == ServerInfo.ip || ip == "localhost"
    private fun ApplicationCall.clientIp() = cleanIp(request.local.remoteAddress)
    private fun ApplicationCall.isOwnPc() = isOwn(clientIp())

    private val kv = Regex("""(\w+)="([^"]*)"""")
    private fun friendlyAgent(ua: String): String {
        val u = ua.lowercase()
        return when {
            "web0s" in u || "webos" in u -> "LG TV"
            "tizen" in u -> "Samsung TV"
            "android" in u && "okhttp" in u -> "Android app"
            "iphone" in u -> "iPhone"; "ipad" in u -> "iPad"
            "android" in u -> "Android phone / tablet"
            "okhttp" in u || "exoplayer" in u -> "Android app"
            "python" in u || "curl" in u -> "Script / tool"
            "edg/" in u -> "Edge browser"; "firefox" in u -> "Firefox browser"; "chrome" in u -> "Chrome browser"; "safari" in u -> "Safari browser"
            ua.isBlank() -> "Unknown device" else -> ua.take(40)
        }
    }

    /** (device name, client name, device id) as far as the request tells. */
    private fun identity(call: ApplicationCall): Triple<String, String, String> {
        val h = call.request.headers["X-Emby-Authorization"] ?: call.request.headers["Authorization"] ?: ""
        val m = if (h.contains("=")) kv.findAll(h).associate { it.groupValues[1].lowercase() to it.groupValues[2] } else emptyMap()
        val id = m["deviceid"] ?: call.request.headers["X-Emby-Device-Id"] ?: call.request.queryParameters["deviceId"] ?: call.request.queryParameters["DeviceId"] ?: ""
        val dev = m["device"] ?: call.request.headers["X-Emby-Device-Name"] ?: ""
        val cli = listOfNotNull(m["client"], m["version"]).joinToString(" ")
        return Triple(dev, cli, id)
    }

    fun isBlocked(ip: String, deviceId: String): Boolean {
        loadBlocked()
        if (blocked.isEmpty() || isOwn(ip)) return false
        return blocked.any { (it.ip.isNotEmpty() && it.ip == ip) || (it.deviceId.isNotEmpty() && it.deviceId == deviceId) }
    }

    private fun track(call: ApplicationCall): Pair<Device, Boolean> {
        val ip = call.clientIp()
        val (dev, cli, id) = identity(call)
        val d = devices.getOrPut(ip) { Device(ip).also { it.ip = ip } }
        d.last = System.currentTimeMillis(); d.requests.incrementAndGet()
        if (id.isNotEmpty()) d.deviceId = id
        if (cli.isNotEmpty()) d.client = cli
        if (dev.isNotEmpty()) d.name = dev
        else if (d.name.isEmpty()) d.name = friendlyAgent(call.request.headers["User-Agent"].orEmpty())
        if (devices.size > 300) devices.values.minByOrNull { it.last }?.let { devices.remove(it.key) }
        return d to isBlocked(ip, d.deviceId.ifEmpty { id })
    }

    // ------------------------------------------------------------------------------------------ what is playing
    class Play(val id: String, val kind: String) {
        @Volatile var ip = ""; @Volatile var device = ""; @Volatile var deviceId = ""; @Volatile var title = ""; @Volatile var source = ""
        @Volatile var posMs = 0L; @Volatile var durMs = 0L; @Volatile var paused = false; val started = System.currentTimeMillis(); @Volatile var updated = started
    }
    private val plays = ConcurrentHashMap<String, Play>()

    /** A Jellyfin app reported playback (start / progress / stop). */
    fun reportJellyfin(call: ApplicationCall, phase: String, itemId: String, titleFn: suspend () -> String?, sourceFn: () -> String?, posTicks: Long?, runTicks: Long?, paused: Boolean?) {
        val ip = call.clientIp(); val (dev, _, id) = identity(call)
        val key = "jf:" + id.ifEmpty { ip }
        if (phase == "Playing/Stopped") { plays.remove(key); return }
        val p = plays.getOrPut(key) { Play(key, "Jellyfin") }
        val newItem = p.title.isEmpty() || p.id.isEmpty() || phase == "Playing"
        p.ip = ip; p.deviceId = id; p.device = dev.ifEmpty { devices[ip]?.name ?: "Jellyfin app" }
        posTicks?.let { p.posMs = it / 10_000 }; runTicks?.takeIf { it > 0 }?.let { p.durMs = it / 10_000 }
        paused?.let { p.paused = it }
        p.updated = System.currentTimeMillis()
        sourceFn()?.let { p.source = it }
        if (newItem) scope.launch { runCatching { withTimeout(8_000) { titleFn() } }.getOrNull()?.let { p.title = it } }
    }

    /** The REFA3Y web player (browser on a phone / PC) reported progress. */
    fun reportWeb(call: ApplicationCall, title: String, epName: String?, ext: String, state: String, posMs: Long, durMs: Long) {
        val ip = call.clientIp()
        val key = "web:" + ip + ":" + Utils.sha256(call.request.headers["User-Agent"].orEmpty()).take(6)
        val p = plays.getOrPut(key) { Play(key, "REFA3Y player") }
        p.ip = ip; p.device = devices[ip]?.name ?: "Browser"; p.title = title + (epName?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        p.source = ext; p.posMs = posMs; p.durMs = durMs; p.paused = state.equals("paused", true); p.updated = System.currentTimeMillis()
    }

    // ---- open streams through this PC (the proxy) and Jellyfin WebSockets
    class StreamTok(val ip: String, val host: String, val job: Job?, val at: Long = System.currentTimeMillis())
    private val streams = ConcurrentHashMap.newKeySet<StreamTok>()
    fun streamOpen(call: ApplicationCall, job: Job?, host: String): StreamTok = StreamTok(call.clientIp(), host, job).also { streams.add(it) }
    fun streamClose(t: StreamTok) { streams.remove(t) }
    private fun killStreams(ip: String): Int = streams.filter { it.ip == ip }.onEach { it.job?.cancel() }.size

    private class Sock(val s: DefaultWebSocketServerSession, val ip: String, val deviceId: String)
    private val sockets = ConcurrentHashMap.newKeySet<Sock>()
    fun socketOpen(s: DefaultWebSocketServerSession): Any = Sock(s, cleanIp(s.call.request.local.remoteAddress), s.call.request.queryParameters["deviceId"] ?: s.call.request.queryParameters["DeviceId"] ?: "").also { sockets.add(it) }
    fun socketClose(t: Any) { sockets.remove(t as Sock) }
    private fun tell(ip: String, deviceId: String, json: String): Int {
        val to = sockets.filter { (deviceId.isNotEmpty() && it.deviceId == deviceId) || it.ip == ip }
        to.forEach { s -> scope.launch { runCatching { s.s.send(Frame.Text(json)) } } }
        return to.size
    }
    private fun playstate(cmd: String) = """{"MessageType":"Playstate","Data":{"Command":"$cmd"}}"""

    private fun control(id: String, cmd: String): String {
        val p = plays[id] ?: return "That playback has already ended."
        return when (cmd) {
            "stop" -> { val n = tell(p.ip, p.deviceId, playstate("Stop")); val k = killStreams(p.ip); plays.remove(id); "Stop sent to ${p.device}" + (if (n == 0 && k == 0) " (it was not connected - it will stop by itself)" else "") }
            "pause" -> { tell(p.ip, p.deviceId, playstate("Pause")); p.paused = true; "Paused" }
            "resume" -> { tell(p.ip, p.deviceId, playstate("Unpause")); p.paused = false; "Resumed" }
            else -> "Unknown command"
        }
    }

    // ------------------------------------------------------------------------------------------ the PC
    private val os get() = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
    private val cpuName: String by lazy {
        runCatching {
            if (!System.getProperty("os.name").lowercase().contains("win")) return@runCatching System.getenv("PROCESSOR_IDENTIFIER") ?: ""
            val p = ProcessBuilder("reg", "query", "HKLM\\HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0", "/v", "ProcessorNameString").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText(); p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
            out.lineSequence().firstOrNull { "ProcessorNameString" in it }?.substringAfter("REG_SZ")?.trim().orEmpty()
        }.getOrDefault("").ifBlank { System.getenv("PROCESSOR_IDENTIFIER") ?: "Unknown CPU" }
    }
    private fun cfgFile(): File? = System.getProperty("jpackage.app-path")?.let { File(it) }?.let { File(it.parentFile, "app/" + it.nameWithoutExtension + ".cfg") }?.takeIf { it.isFile }
    private fun cfgXmx(): Int? = cfgFile()?.readText()?.let { Regex("-Xmx(\\d+)([mMgG])").find(it) }?.let { m -> m.groupValues[1].toInt() * (if (m.groupValues[2].lowercase() == "g") 1024 else 1) }
    private fun setCfgXmx(mb: Int): Boolean {
        val f = cfgFile() ?: return false
        var t = f.readText()
        t = if (Regex("-Xmx\\d+[mMgG]").containsMatchIn(t)) t.replace(Regex("-Xmx\\d+[mMgG]"), "-Xmx${mb}m")
            else if (t.contains("[JavaOptions]")) t.replace("[JavaOptions]", "[JavaOptions]\njava-options=-Xmx${mb}m") else "$t\n[JavaOptions]\njava-options=-Xmx${mb}m\n"
        f.writeText(t); return true
    }

    private fun mb(b: Long) = b / (1024 * 1024)
    private fun pcJson(): JsonObject = buildJsonObject {
        val o = os; val rt = Runtime.getRuntime()
        val total = o?.totalMemorySize ?: 0L; val free = o?.freeMemorySize ?: 0L
        put("cpu", cpuName); put("cores", rt.availableProcessors())
        put("cpuLoad", ((o?.cpuLoad ?: -1.0).let { if (it < 0) -1 else (it * 100).toInt() }))
        put("appCpu", ((o?.processCpuLoad ?: -1.0).let { if (it < 0) -1 else (it * 100).toInt() }))
        put("ramTotalMb", mb(total)); put("ramFreeMb", mb(free))
        put("heapUsedMb", mb(rt.totalMemory() - rt.freeMemory())); put("heapMaxMb", mb(rt.maxMemory()))
        put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " (" + System.getProperty("os.arch") + ")")
        put("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"))
        put("computer", com.cloudstreampc.net.Net.hostName())
        val dd = Utils.dataDir; put("dataDir", dd.absolutePath); put("diskFreeGb", dd.usableSpace / 1_073_741_824L); put("diskTotalGb", dd.totalSpace / 1_073_741_824L)
        put("uptimeMin", (System.currentTimeMillis() - started) / 60_000)
        put("threads", ManagementFactory.getThreadMXBean().threadCount)
        put("ffmpeg", Ffmpeg.available); put("browser", BrowserSniffer.browserPath().orEmpty())
        put("lan", ServerInfo.lanUrl); put("local", ServerInfo.localUrl); put("jellyfinPort", Jellyfin.port)
        put("jellyfin", JsonArray(runCatching { Jellyfin.lanAddresses().map { JsonPrimitive("http://" + it.substringBefore('|') + ":" + Jellyfin.port) } }.getOrDefault(emptyList())))
        put("xmxConfigMb", cfgXmx() ?: 0); put("canEditMemory", cfgFile() != null); put("canRestart", System.getProperty("jpackage.app-path") != null)
        put("settings", buildJsonObject {
            put("profile", pref("profile", "balanced")); put("browsers", pref("browsers", "2").toIntOrNull() ?: 2)
            put("warmUp", flag("warmUp", true)); put("prefetch", flag("prefetch", true)); put("panelOnStart", Db.getSetting("panelOnStart") != "off")
        })
    }

    // ------------------------------------------------------------------------------------------ http
    private suspend fun ApplicationCall.json(e: JsonElement, st: HttpStatusCode = HttpStatusCode.OK) { response.header("Cache-Control", "no-store"); respondText(e.toString(), ContentType.Application.Json, st) }
    private suspend fun ApplicationCall.ok(block: JsonObjectBuilder.() -> Unit = {}) = json(buildJsonObject { put("ok", true); block() })
    private suspend fun ApplicationCall.bad(msg: String, st: HttpStatusCode = HttpStatusCode.BadRequest) = json(buildJsonObject { put("ok", false); put("error", msg) }, st)
    private suspend fun ApplicationCall.body(): JsonObject = runCatching { (Utils.json.parseToJsonElement(receiveText()) as? JsonObject) }.getOrNull() ?: JsonObject(emptyMap())
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }
    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }

    fun embedEnabled(id: String) = id !in embedsOff()
    private fun embedsOff(): Set<String> = pref("embedsOff", "").split(',').filter { it.isNotBlank() }.toSet()

    fun install(app: Application) {
        app.intercept(ApplicationCallPipeline.Setup) {
            val path = call.request.path()
            val (dev, isBlk) = track(call)
            if (isBlk && !path.startsWith("/admin")) {
                dev.blockedHits.incrementAndGet()
                call.respondText("This device has been blocked on this REFA3Y server.", ContentType.Text.Plain, HttpStatusCode.Forbidden); finish()
            }
        }
        app.routing {
            get("/admin") { call.respondRedirect("/admin.html") }
            route("/admin/api") {
                intercept(ApplicationCallPipeline.Plugins) {
                    if (!call.isOwnPc()) { call.bad("The control panel only works on the PC that runs REFA3Y.", HttpStatusCode.Forbidden); finish() }
                }
                get("/state") { call.json(stateJson()) }
                // ---- sources
                get("/sources") { call.json(sourcesJson()) }
                post("/sources/toggle") {
                    val b = call.body(); val en = b.bool("enabled") ?: return@post call.bad("enabled is required")
                    val ids = (b["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: listOfNotNull(b.str("id"))
                    when (b.str("kind")) {
                        "ext" -> withContext(Dispatchers.IO) { ids.mapNotNull { it.toIntOrNull() }.forEach { id ->
                            val e = Db.extension(id) ?: return@forEach; if (!e.runnable) return@forEach
                            Db.setExtensionEnabled(id, en); ExtensionManager.drop(id); if (en) ExtensionManager.warmUp(id) } }
                        "embed" -> { val off = embedsOff().toMutableSet(); ids.forEach { if (en) off.remove(it) else off.add(it) }; setPref("embedsOff", off.joinToString(",")) }
                        "addon" -> withContext(Dispatchers.IO) { ids.forEach { Stremio.setEnabled(it, en) } }
                        "repo" -> withContext(Dispatchers.IO) { ids.mapNotNull { it.toIntOrNull() }.forEach { RepositoryManager.toggle(it, en) } }
                        else -> return@post call.bad("unknown kind")
                    }
                    call.ok()
                }
                post("/sources/refresh") { val r = withContext(Dispatchers.IO) { RepositoryManager.refreshAll() }; call.ok { put("repos", r.size); put("okCount", r.count { it.ok }) } }
                post("/sources/reload") { withContext(Dispatchers.IO) { ExtensionManager.dropAll() }; call.ok() }
                // ---- playing
                post("/play/control") {
                    val b = call.body(); val msg = control(b.str("id").orEmpty(), b.str("cmd").orEmpty()); call.ok { put("message", msg) }
                }
                // ---- devices
                post("/devices/block") {
                    val b = call.body(); loadBlocked()
                    val ip = b.str("ip")?.trim().orEmpty(); val id = b.str("deviceId")?.trim().orEmpty()
                    if (ip.isEmpty() && id.isEmpty()) return@post call.bad("Give an IP address or a device id.")
                    if (isOwn(ip)) return@post call.bad("This is the PC that runs REFA3Y - it cannot be blocked.")
                    val label = b.str("label")?.takeIf { it.isNotBlank() } ?: devices[ip]?.name ?: ip
                    blocked = blocked.filterNot { (ip.isNotEmpty() && it.ip == ip) || (id.isNotEmpty() && it.deviceId == id) } + Blocked(ip, id, label, System.currentTimeMillis())
                    saveBlocked()
                    plays.values.filter { (ip.isNotEmpty() && it.ip == ip) || (id.isNotEmpty() && it.deviceId == id) }.forEach { control(it.id, "stop") }
                    if (ip.isNotEmpty()) killStreams(ip)
                    call.ok()
                }
                post("/devices/unblock") {
                    val b = call.body(); loadBlocked(); val ip = b.str("ip").orEmpty(); val id = b.str("deviceId").orEmpty()
                    blocked = blocked.filterNot { (ip.isNotEmpty() && it.ip == ip) || (id.isNotEmpty() && it.deviceId == id) }; saveBlocked(); call.ok()
                }
                // ---- PC settings
                post("/pc/settings") {
                    val b = call.body()
                    b.str("profile")?.let { p ->
                        setPref("profile", p)
                        when (p) {
                            "low" -> { setPref("browsers", "1"); setPref("warmUp", "false"); setPref("prefetch", "false") }
                            "balanced" -> { setPref("browsers", "2"); setPref("warmUp", "true"); setPref("prefetch", "true") }
                            "high" -> { setPref("browsers", "3"); setPref("warmUp", "true"); setPref("prefetch", "true") }
                        }
                    }
                    b.int("browsers")?.let { setPref("browsers", it.coerceIn(1, 4).toString()); if (b.str("profile") == null) setPref("profile", "custom") }
                    b.bool("warmUp")?.let { setPref("warmUp", it.toString()); if (b.str("profile") == null) setPref("profile", "custom") }
                    b.bool("prefetch")?.let { setPref("prefetch", it.toString()); if (b.str("profile") == null) setPref("profile", "custom") }
                    b.bool("panelOnStart")?.let { Db.setSetting("panelOnStart", if (it) "on" else "off") }
                    var note = ""
                    b.int("memoryMb")?.let { m -> note = if (setCfgXmx(m.coerceIn(512, 16384))) "Memory limit saved - restart REFA3Y to use it." else "The memory limit can only be changed in the REFA3Y.exe build." }
                    applyPrefs(); call.ok { put("note", note) }
                }
                post("/pc/restart") {
                    val exe = System.getProperty("jpackage.app-path") ?: return@post call.bad("Restart only works in the REFA3Y.exe build - close and open it by hand.")
                    runCatching { ProcessBuilder("cmd", "/c", "ping -n 9 127.0.0.1 >nul & start \"\" \"$exe\"").start() }
                    call.ok(); scope.launch { delay(600); onQuit?.invoke() }
                }
                post("/pc/quit") { call.ok(); scope.launch { delay(500); onQuit?.invoke() } }
            }
        }
        applyPrefs()
    }

    private fun stateJson(): JsonObject = buildJsonObject {
        loadBlocked()
        val now = System.currentTimeMillis()
        plays.values.filter { now - it.updated > 150_000 }.forEach { plays.remove(it.id) }
        put("ok", true)
        put("pc", pcJson())
        put("playing", JsonArray(plays.values.sortedByDescending { it.updated }.map { p -> buildJsonObject {
            put("id", p.id); put("kind", p.kind); put("device", p.device); put("ip", p.ip); put("title", p.title.ifEmpty { "Starting…" }); put("source", p.source)
            put("posMs", p.posMs); put("durMs", p.durMs); put("paused", p.paused); put("sinceSec", (now - p.started) / 1000); put("agoSec", (now - p.updated) / 1000)
            put("controllable", p.kind == "Jellyfin" && sockets.any { (p.deviceId.isNotEmpty() && it.deviceId == p.deviceId) || it.ip == p.ip })
        } }))
        put("devices", JsonArray(devices.values.sortedByDescending { it.last }.take(60).map { d ->
            val blk = blocked.any { (it.ip.isNotEmpty() && it.ip == d.ip) || (it.deviceId.isNotEmpty() && it.deviceId == d.deviceId) }
            buildJsonObject {
                put("ip", d.ip); put("name", d.name); put("client", d.client); put("deviceId", d.deviceId); put("requests", d.requests.get()); put("blockedHits", d.blockedHits.get())
                put("firstSec", (now - d.first) / 1000); put("agoSec", (now - d.last) / 1000); put("blocked", blk); put("own", isOwn(d.ip))
                put("streams", streams.count { it.ip == d.ip }); put("connected", sockets.any { it.ip == d.ip })
            } }))
        put("blocked", JsonArray(blocked.map { b -> buildJsonObject { put("ip", b.ip); put("deviceId", b.deviceId); put("label", b.label); put("at", b.at) } }))
        put("activity", JsonArray(Jellyfin.recent.toList().take(25).map { r -> buildJsonObject { put("at", r.at); put("from", r.from); put("what", r.what); put("agent", r.agent) } }))
    }

    private fun sourcesJson(): JsonObject = buildJsonObject {
        put("ok", true)
        val repos = Db.repos(); val rn = repos.associate { it.id to it.name }
        put("extensions", JsonArray(Db.extensions().map { e -> buildJsonObject {
            put("id", e.id); put("name", e.name); put("internal", e.internalName); put("repo", e.repoId?.let { rn[it] } ?: "Built-in"); put("lang", e.language)
            put("types", Utils.csv(e.types).joinToString(", ")); put("enabled", e.enabled); put("runnable", e.runnable); put("builtin", e.builtin)
            put("kind", if (e.builtin) "built-in" else if (e.isJs) "JavaScript" else if (e.isDex) "Android plugin" else "unsupported")
        } }))
        val off = embedsOff()
        put("embeds", JsonArray(Embeds.ALL.map { d -> buildJsonObject { put("id", d.id); put("name", d.name); put("enabled", d.id !in off); put("needs", if (d.fast != null) "plain requests (instant)" else "hidden browser") } }))
        put("addons", JsonArray(runCatching { Stremio.list() }.getOrDefault(emptyList()).map { a -> buildJsonObject { put("id", a.id); put("name", a.name); put("enabled", a.enabled); put("url", a.url) } }))
        put("repos", JsonArray(repos.map { r -> buildJsonObject { put("id", r.id); put("name", r.name); put("url", r.url); put("enabled", r.enabled); put("lastUpdated", r.lastUpdated)
            put("count", Db.extensionsOfRepo(r.id).size) } }))
    }
}
