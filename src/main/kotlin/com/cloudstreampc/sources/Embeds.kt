package com.cloudstreampc.sources

import com.cloudstreampc.media.BrowserSniffer
import com.cloudstreampc.net.Net
import com.cloudstreampc.model.RawLink
import com.cloudstreampc.server.ServerInfo
import com.cloudstreampc.util.Utils
import org.slf4j.LoggerFactory
import com.cloudstreampc.db.Db
import kotlinx.serialization.json.*
import java.util.concurrent.*

/** The embed servers (VidLink Pro, VidSrc.sh, MultiEmbed, AutoEmbed, VidSrc.to, 2Embed Streamer) turned into real, playable streams. */
object Embeds {
    private val log = LoggerFactory.getLogger("embeds")
    class Ctx(val tv: Boolean, val imdb: String, val tmdb: String, val season: Int, val episode: Int)
    /** [fast]: a server that is asked with plain HTTP requests (no hidden browser): the stream is known 2-3 seconds later. */
    class Def(val id: String, val name: String, val need: String, val fast: ((Ctx) -> List<RawLink>)? = null, val url: (Ctx) -> String)

    val ALL = listOf(
        Def("buzz", "VidSrc Direct", "any", fast = { c -> buzz(c) }) { c -> "https://vidsrc.buzz/embed/" + (if (c.tv) "tv/${c.tmdb.ifBlank { c.imdb }}/${c.season}/${c.episode}" else "movie/${c.tmdb.ifBlank { c.imdb }}") },
        Def("vidlink", "VidLink Pro", "tmdb") { c -> if (c.tv) "https://vidlink.pro/tv/${c.tmdb}/${c.season}/${c.episode}" else "https://vidlink.pro/movie/${c.tmdb}" },
        Def("vidsrcsh", "VidSrc.sh", "imdb") { c -> if (c.tv) "https://vidsrc.sh/embed/tv/${c.imdb}/${c.season}/${c.episode}" else "https://vidsrc.sh/embed/movie/${c.imdb}" },
        Def("multiembed", "MultiEmbed", "imdb") { c -> "https://multiembed.mov/?video_id=${c.imdb}" + (if (c.tv) "&s=${c.season}&e=${c.episode}" else "") },
        Def("autoembed", "AutoEmbed", "tmdb") { c -> if (c.tv) "https://player.autoembed.cc/embed/tv/${c.tmdb}/${c.season}/${c.episode}" else "https://player.autoembed.cc/embed/movie/${c.tmdb}" },
        Def("vidsrcto", "VidSrc.to", "imdb") { c -> if (c.tv) "https://vidsrc.to/embed/tv/${c.imdb}/${c.season}/${c.episode}" else "https://vidsrc.to/embed/movie/${c.imdb}" },
        Def("2embed", "2Embed Streamer", "imdb") { c -> if (c.tv) "https://www.2embed.cc/embedtv/${c.imdb}&s=${c.season}&e=${c.episode}" else "https://www.2embed.cc/embed/${c.imdb}" }
    )

    private class Cached(val at: Long, val links: List<RawLink>)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val inflight = ConcurrentHashMap<String, CompletableFuture<List<RawLink>>>()
    private const val CACHE_MS = 15 * 60_000L
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "embeds").apply { isDaemon = true } }

    /** Best guess for the order, before any statistics exist (VidLink never answered a headless browser in the tests). */
    val DEFAULT_ORDER = listOf("buzz", "2embed", "vidsrcsh", "vidsrcto", "multiembed", "autoembed", "vidlink")

    // ------------------------------------------------------------------ which server is the best one today?
    /** Recent results of one server: weighted counts (older results fade out) and the average time a success took. */
    private class Stat(var ok: Double = 0.0, var fail: Double = 0.0, var ms: Double = 0.0)
    private val stats: ConcurrentHashMap<String, Stat> by lazy {
        val m = ConcurrentHashMap<String, Stat>()
        runCatching {
            (Utils.json.parseToJsonElement(Db.getSetting("embedStats") ?: "{}") as JsonObject).forEach { (k, v) ->
                val o = v as JsonObject
                m[k] = Stat((o["ok"] as JsonPrimitive).double, (o["fail"] as JsonPrimitive).double, (o["ms"] as JsonPrimitive).double)
            }
        }
        m
    }
    private fun record(id: String, ok: Boolean, ms: Long) {
        val st = stats.getOrPut(id) { Stat() }
        synchronized(st) {
            st.ok *= 0.85; st.fail *= 0.85
            if (ok) { st.ok += 1.0; st.ms = if (st.ms == 0.0) ms.toDouble() else st.ms * 0.6 + ms * 0.4 } else st.fail += 1.0
        }
        runCatching { Db.setSetting("embedStats", buildJsonObject { stats.forEach { (k, v) -> put(k, buildJsonObject { put("ok", v.ok); put("fail", v.fail); put("ms", v.ms) }) } }.toString()) }
    }
    /** Servers that work often and answer fast come first; with no history the built-in order decides. */
    fun ranked(ids: List<String>): List<String> {
        fun score(id: String): Double { val st = stats[id] ?: return 0.5 - DEFAULT_ORDER.indexOf(id) * 0.01
            return (st.ok + 0.6) / (st.ok + st.fail + 1.2) - st.ms / 400_000.0 - DEFAULT_ORDER.indexOf(id) * 0.01 }
        return ids.sortedByDescending { score(it) }
    }

    /** data = "tv|tt1375666|27205|1|2" (type|imdb|tmdb|season|episode) */
    fun parse(data: String): Ctx {
        val p = data.split('|')
        return Ctx(p.getOrNull(0) == "tv", p.getOrNull(1).orEmpty(), p.getOrNull(2).orEmpty(), p.getOrNull(3)?.toIntOrNull() ?: 1, p.getOrNull(4)?.toIntOrNull() ?: 1)
    }

    private fun lacks(d: Def, c: Ctx) = (d.need == "tmdb" && c.tmdb.isBlank()) || (d.need == "imdb" && c.imdb.isBlank()) || (d.need == "any" && c.tmdb.isBlank() && c.imdb.isBlank())

    // ------------------------------------------------------------------ VidSrc Direct: the player page of vidsrc.buzz (the server behind 2Embed) asked without a browser
    private val playerData = Regex("""var Q = (\{.*?\});\s*\n""", RegexOption.DOT_MATCHES_ALL)
    private fun buzz(c: Ctx): List<RawLink> =
        try { buzzOnce(c) } catch (e: InterruptedException) { throw e } catch (e: Throwable) { Thread.sleep(400); buzzOnce(c) }   // their servers answer "unavailable" now and then

    private fun buzzOnce(c: Ctx): List<RawLink> {
        val id = c.tmdb.ifBlank { c.imdb }
        val page = "https://vidsrc.buzz/embed/" + (if (c.tv) "tv/$id/${c.season}/${c.episode}" else "movie/$id")
        val r = Net.httpSync(page, "GET", emptyMap(), null, 15_000)   // no Referer: their firewall answers 403 when one comes with this browser signature
        if (r.code !in 200..299) throw IllegalStateException("VidSrc Direct answered HTTP ${r.code}")
        val q = playerData.find(r.body)?.groupValues?.get(1) ?: throw IllegalStateException("VidSrc Direct has no player for this title")
        val o = Utils.json.parseToJsonElement(q) as JsonObject
        val token = (o["t"] as? JsonPrimitive)?.contentOrNull ?: throw IllegalStateException("VidSrc Direct gave no token")
        val servers = ((o["ssr"] as? JsonObject)?.get("servers") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        // English servers only (tagged en, or untagged); the English ones are all asked at once, the first answer wins
        fun langOf(s: JsonObject) = (s["lang"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim().lowercase()
        val english = servers.filter { s -> langOf(s).let { it.isEmpty() || it == "en" || it.startsWith("en-") || it.startsWith("eng") } }
        LoggerFactory.getLogger("embeds").info("VidSrc Direct languages for ${c.imdb.ifBlank { c.tmdb }}: " + servers.joinToString(", ") { s -> langOf(s).ifEmpty { "(none)" } } + " -> English: ${english.size}")
        if (english.isEmpty()) throw IllegalStateException("VidSrc Direct has this title only in other languages (server languages: " + servers.joinToString(", ") { s -> langOf(s).ifEmpty { "(none)" } } + ")")
        val ours = english.mapNotNull { (it["ref"] as? JsonPrimitive)?.contentOrNull }
        val ecs = ExecutorCompletionService<RawLink?>(pool)
        val fs = ours.map { ref -> ecs.submit(Callable<RawLink?> {
            val a = Net.httpSync("https://vidsrc.buzz/pl/api.php?a=play&ref=${Utils.urlEnc(ref)}&t=${Utils.urlEnc(token)}", "GET", mapOf("Referer" to page), null, 15_000)
            if (a.code !in 200..299) return@Callable null
            val j = runCatching { Utils.json.parseToJsonElement(a.body) as JsonObject }.getOrNull() ?: return@Callable null
            val u = (j["url"] as? JsonPrimitive)?.contentOrNull ?: return@Callable null
            val full = if (u.startsWith("/")) "https://vidsrc.buzz$u" else u
            val hls = ((j["type"] as? JsonPrimitive)?.contentOrNull ?: "hls") == "hls"
            val link = RawLink(url = full, quality = if (hls) "HLS" else "MP4", name = "VidSrc Direct", headers = mapOf("Referer" to "https://vidsrc.buzz/"), proxy = true, hls = hls)
            if (alive(link)) link else null   // some of their servers hand out dead streams: skip those, the next server answers
        }) }
        try {
            repeat(fs.size) { ecs.poll(20, TimeUnit.SECONDS)?.let { f -> runCatching { f.get() }.getOrNull()?.let { return listOf(it) } } }
        } finally { fs.forEach { it.cancel(true) } }
        throw IllegalStateException("VidSrc Direct had no working server for this title")
    }

    /** Servers that can be asked for this title right now (switched on, and the ids they need are known). */
    fun usable(data: String): List<String> {
        val c = parse(data)
        return ranked(DEFAULT_ORDER).filter { id -> val d = ALL.firstOrNull { it.id == id }
            d != null && com.cloudstreampc.server.Admin.embedEnabled(id) && !lacks(d, c) && (d.fast != null || BrowserSniffer.available) }
    }

    fun cached(id: String, data: String): List<RawLink>? = cache["$id|$data"]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS }?.links

    /** Asks one server. Two callers asking for the same title at the same moment (a pre-load and the Play button) share one browser run. */
    fun resolve(id: String, data: String): List<RawLink> {
        val def = ALL.firstOrNull { it.id == id } ?: throw NoSuchElementException("Unknown server '$id'")
        if (!com.cloudstreampc.server.Admin.embedEnabled(id)) throw IllegalStateException("${def.name} is switched off in the control panel")
        val c = parse(data)
        if (lacks(def, c)) throw IllegalStateException("${def.name} needs a ${def.need.uppercase()} id and none is known for this title")
        val key = "$id|$data"
        cached(id, data)?.let { return it }
        repeat(2) {
            val mine = CompletableFuture<List<RawLink>>()
            val other = inflight.putIfAbsent(key, mine)
            if (other != null) {
                try { return other.get(130, TimeUnit.SECONDS) }
                catch (e: ExecutionException) { if (e.cause is InterruptedException) return@repeat; throw e.cause ?: e }   // the first asker was cancelled: ask again ourselves
            } else {
                try { val l = run(def, c, key); mine.complete(l); return l }
                catch (t: Throwable) { mine.completeExceptionally(t); throw t }
                finally { inflight.remove(key, mine) }
            }
        }
        throw IllegalStateException("${def.name} was interrupted")
    }

    private fun run(def: Def, c: Ctx, key: String): List<RawLink> {
        def.fast?.let { fast ->   // no browser: plain requests
            val t0 = System.currentTimeMillis()
            val links = try { fast(c) } catch (t: InterruptedException) { throw t } catch (t: Throwable) { record(def.id, false, 0); throw t }
            cache[key] = Cached(System.currentTimeMillis(), links); record(def.id, true, System.currentTimeMillis() - t0)
            log.info("${def.name}: stream found in ${System.currentTimeMillis() - t0} ms")
            return links
        }
        if (!BrowserSniffer.available) throw IllegalStateException("Edge or Chrome is needed on the PC to extract ${def.name} streams, and none was found")
        val t0 = System.currentTimeMillis()
        val embed = def.url(c)
        val wrapper = "http://127.0.0.1:${ServerInfo.port}/api/sniff/frame?u=" + Utils.urlEnc(embed)
        val r = try { BrowserSniffer.sniff(embed, BrowserSniffer.Opts(minSeconds = if (c.tv) 600.0 else 1500.0, wrapperUrl = wrapper)) }
            catch (t: InterruptedException) { throw t }   // cancelled because another server won: no verdict on this server
            catch (t: Throwable) { record(def.id, false, 0); throw t }
        if (r.media.isEmpty()) { record(def.id, false, 0); throw IllegalStateException("${def.name} did not give a stream this time (${r.note}). It may be blocking automated browsers or has no copy of this title.") }
        val links = r.media.take(3).mapIndexed { i, h ->
            RawLink(url = h.url, quality = if (h.kind == "mp4") "MP4" else "HLS", name = def.name + (if (r.media.size > 1) " #${i + 1}" else ""), headers = h.headers, proxy = true, hls = h.kind == "hls")
        }
        cache[key] = Cached(System.currentTimeMillis(), links)
        record(def.id, true, System.currentTimeMillis() - t0)
        return links
    }

    /** True when the link answers like a stream (a playlist that starts with #EXTM3U, or real bytes for a file). */
    fun alive(l: RawLink): Boolean = runCatching {
        val c = java.net.URL(l.url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 5_000; c.readTimeout = 8_000
        c.setRequestProperty("User-Agent", com.cloudstreampc.net.BROWSER_UA)   // (a Java signature is refused by some hosts)
        l.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (!l.hls) c.setRequestProperty("Range", "bytes=0-1023")
        try {
            val code = c.responseCode; val ct = c.contentType.orEmpty().lowercase()
            if (code !in 200..299) false
            else if (l.hls) c.inputStream.readNBytes(2048).toString(Charsets.ISO_8859_1).contains("#EXTM3U")
            else !ct.contains("text/html") && !ct.contains("json") && c.inputStream.readNBytes(64).size >= 16
        } finally { c.disconnect() }
    }.getOrDefault(false)

    // ------------------------------------------------------------------ several servers at once: the first good stream wins
    class Won(val id: String, val links: List<RawLink>)
    /** What the race is doing right now, for the "Finding the stream…" line of the player: server id -> trying | failed | found. */
    private val progress = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    fun progressOf(data: String): Map<String, String> = progress[data]?.toMap() ?: emptyMap()
    fun nameOf(id: String) = ALL.firstOrNull { it.id == id }?.name ?: id

    /**
     * Asks the best servers at the same time (as many as there are free browser pages), starts the next one as soon as one
     * fails, and returns the first stream that really answers. A stream found earlier (pre-load) is returned at once.
     */
    fun race(data: String, maxTries: Int = 7, maxParallel: Int = BrowserSniffer.concurrency(), budgetMs: Long = 100_000): Won? {
        val order = usable(data).take(maxTries)
        if (progress.size > 40) progress.clear()
        val prog = ConcurrentHashMap<String, String>().also { progress[data] = it }
        for (id in order) cached(id, data)?.let { l -> if (l.isNotEmpty() && alive(l.first())) { prog[id] = "found"; return Won(id, l) } else cache.remove("$id|$data") }
        val t0 = System.currentTimeMillis()
        // servers that need no browser first (a few seconds), then the ones that open the hidden browser
        val fast = order.filter { id -> ALL.first { it.id == id }.fast != null }
        if (fast.isNotEmpty()) phase(data, fast, fast.size, minOf(budgetMs, 25_000L), prog)?.let { return it }
        val slow = order - fast.toSet()
        if (slow.isEmpty()) return null
        return phase(data, slow, maxParallel, budgetMs - (System.currentTimeMillis() - t0), prog)
    }

    private fun phase(data: String, order: List<String>, maxParallel: Int, budgetMs: Long, prog: MutableMap<String, String>): Won? {
        if (order.isEmpty() || budgetMs <= 0) return null
        val done = ExecutorCompletionService<Won?>(pool)
        val running = ArrayList<Future<Won?>>()
        var next = 0
        fun launch() {
            val id = order[next++]; prog[id] = "trying"
            running += done.submit(Callable<Won?> {
                try {
                    val l = resolve(id, data)
                    if (l.isNotEmpty() && alive(l.first())) { prog[id] = "found"; Won(id, l) } else { cache.remove("$id|$data"); prog[id] = "failed"; null }
                } catch (e: InterruptedException) { throw e } catch (t: Throwable) { log.info("$id: ${t.message}"); prog[id] = "failed"; null }
            })
        }
        val t0 = System.currentTimeMillis()
        while (next < order.size && running.size < maxParallel.coerceAtLeast(1)) launch()
        var active = running.size
        try {
            while (active > 0) {
                val left = budgetMs - (System.currentTimeMillis() - t0)
                if (left <= 0) break
                val f = done.poll(left, TimeUnit.MILLISECONDS) ?: break
                active--
                val won = runCatching { f.get() }.getOrNull()
                if (won != null) { log.info("race: ${won.id} won in ${(System.currentTimeMillis() - t0) / 1000.0} s"); return won }
                if (next < order.size) { launch(); active++ }
            }
        } finally { running.forEach { it.cancel(true) } }   // the losers stop at once (their hidden pages are closed)
        return null
    }

    // ------------------------------------------------------------------ start looking before the viewer presses Play
    private val warming = ConcurrentHashMap.newKeySet<String>()
    /** Called when a title page is opened: the browser is started and the best two servers are asked in the background, so Play is (nearly) instant. */
    fun prewarm(data: String) {
        if (!BrowserSniffer.available) return
        if (!com.cloudstreampc.server.Admin.flag("prefetch", true)) return
        BrowserSniffer.prewarm()
        if (usable(data).any { cached(it, data) != null } || !warming.add(data)) return
        pool.submit {
            try {
                if (BrowserSniffer.busy()) return@submit   // the PC is already working for somebody: do not pile up
                race(data, maxTries = 3, maxParallel = minOf(2, BrowserSniffer.concurrency()), budgetMs = 90_000)
            } catch (_: Throwable) { } finally { warming.remove(data) }
        }
    }
}
