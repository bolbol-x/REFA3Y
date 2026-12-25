package com.cloudstreampc.media

import com.cloudstreampc.db.Db
import com.cloudstreampc.net.BROWSER_UA
import com.cloudstreampc.net.Net
import com.cloudstreampc.server.Proxy
import com.cloudstreampc.server.ServerInfo
import com.cloudstreampc.util.Utils
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps a copy of the videos you play. While a video streams through the proxy the bytes are also written to disk;
 * when you stop, the rest is downloaded in the background (only while nothing else is streaming). The next time the same
 * file is requested - even from a different link or provider - it is served from the disk instantly.
 * Files are identified by file name + size, because many hosts put one-time tokens into the URL.
 */
object MediaCache {
    private val log = LoggerFactory.getLogger("cache")
    private const val GB = 1024L * 1024 * 1024
    private const val MIN_SIZE = 3L * 1024 * 1024
    val LIMITS_GB = listOf(5, 10, 25, 50, 0)   // 0 = no limit
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(1)

    /** Number of video responses being streamed to a player right now (background downloads wait while this is > 0). */
    val busy = AtomicInteger(0)

    class Entry(val key: String, name0: String, val total: Long, val type: String) {
        @Volatile var name: String = name0
        @Volatile var written = 0L
        @Volatile var complete = false
        @Volatile var lastUsed = System.currentTimeMillis()
        @Volatile var created = lastUsed
        @Volatile var deleted = false
        @Volatile var downloading = false
        @Volatile var error: String? = null
        val writer = AtomicBoolean(false)
        val readers = AtomicInteger(0)
        /** What it is (title, year, poster, season, episode...), when it was played from a title page. */
        @Volatile var meta: JsonObject? = null
        @Volatile var kind = "file"   // "file" = copy of a progressive video, "hls" = a streamed video saved as one mp4
        fun title(): String? = meta?.get("title")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        /** A file name the library can sort by title/season/episode ("Loki S01E02.mp4"). */
        fun fileName(): String {
            val t = title() ?: return name
            val ext = name.substringAfterLast('.', "mp4").takeIf { it.length in 2..4 } ?: "mp4"
            val se = meta?.get("season")?.jsonPrimitive?.intOrNull ?: 0; val ep = meta?.get("episode")?.jsonPrimitive?.intOrNull ?: 0
            val yr = meta?.get("year")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val safe = t.replace(Regex("""[\\/:*?"<>|]"""), " ").replace(Regex("\\s+"), " ").trim()
            return if (meta?.get("type")?.jsonPrimitive?.contentOrNull == "tv" && se > 0 && ep > 0) "$safe S%02dE%02d.$ext".format(se, ep) else "$safe" + (if (yr != null) " ($yr)" else "") + ".$ext"
        }
    }

    // ---- what the player told us about the video (so the Watched page can show a title and a poster)
    private val notes = ConcurrentHashMap<String, JsonObject>()
    fun note(meta: JsonObject): String {
        val t = Utils.sha256(meta.toString()).take(12)
        notes[t] = meta; if (notes.size > 400) notes.keys.firstOrNull()?.let { notes.remove(it) }
        return t
    }
    private fun attach(e: Entry, cn: String?) {
        val m = cn?.let { notes[it] } ?: return
        if (e.meta == m) return
        e.meta = m; saveMeta(e)
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    @Volatile private var loadedDir: String? = null

    // ---- settings
    val enabled: Boolean get() = Db.getSetting("cacheEnabled") != "false"
    val limitGb: Int get() = Db.getSetting("cacheLimitGb")?.toIntOrNull()?.takeIf { it in LIMITS_GB } ?: 10   // default 10 GB; an old value that is no longer allowed falls back to it
    val defaultDir: File get() = File(Utils.dataDir, "cache")
    val dir: File get() = File(Db.getSetting("cacheDir")?.takeIf { it.isNotBlank() } ?: defaultDir.path)
    private val limitBytes: Long get() = limitGb * GB

    fun setEnabled(v: Boolean) = Db.setSetting("cacheEnabled", v.toString())
    /** Sets the limit and, when it is lower, removes the least recently played videos at once. Returns how many were removed. */
    fun setLimit(gb: Int): Int {
        require(gb in LIMITS_GB) { "Choose 5, 10, 25, 50 GB or no limit" }
        Db.setSetting("cacheLimitGb", gb.toString())
        return trimToLimit()
    }
    /** Removes the least recently played saved videos until the total fits the limit. Never removes one that is playing or downloading. */
    fun trimToLimit(): Int {
        if (limitGb == 0) return 0
        ensureLoaded()
        var removed = 0
        while (used() > limitBytes) {
            val victim = entries.values.filter { !it.writer.get() && it.readers.get() == 0 && !it.downloading }.minByOrNull { it.lastUsed } ?: break
            log.info("cache over the limit - removing '${victim.name}'")
            remove(victim); removed++
        }
        if (removed > 0) runCatching { Library.scan() }
        return removed
    }
    /** Uses the new folder at once. Videos saved in the old folder stay there and are no longer counted. */
    fun setDir(path: String) {
        if (path.isBlank()) { Db.removeSetting("cacheDir") }
        else {
            val f = File(path)
            f.mkdirs()
            require(f.isDirectory) { "That folder does not exist and could not be created" }
            val probe = File(f, ".write-test")
            require(runCatching { probe.writeText("x"); probe.delete() }.getOrDefault(false)) { "REFA3Y cannot write into that folder" }
            Db.setSetting("cacheDir", f.absolutePath)
        }
        // the next list or play reads the new folder
        synchronized(this) { loadedDir = null; entries.clear() }
    }

    private fun ensureLoaded() {
        val d = dir
        if (loadedDir == d.absolutePath) return
        synchronized(this) {
            if (loadedDir == d.absolutePath) return
            entries.clear(); d.mkdirs()
            d.listFiles { f -> f.name.endsWith(".json") }?.forEach { jf ->
                runCatching {
                    val o = Utils.json.parseToJsonElement(jf.readText()) as JsonObject
                    val key = jf.name.removeSuffix(".json")
                    val e = Entry(key, o["name"]!!.jsonPrimitive.content, o["total"]!!.jsonPrimitive.long, o["type"]?.jsonPrimitive?.contentOrNull ?: "video/mp4")
                    e.meta = o["meta"] as? JsonObject; e.kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: "file"
                    e.created = o["created"]?.jsonPrimitive?.longOrNull ?: e.created; e.lastUsed = o["lastUsed"]?.jsonPrimitive?.longOrNull ?: e.lastUsed
                    val bin = File(d, "$key.bin"); val part = File(d, "$key.part")
                    if (bin.isFile && bin.length() == e.total) { e.complete = true; e.written = e.total }
                    else if (part.isFile) e.written = minOf(part.length(), e.total)
                    else return@runCatching
                    entries[key] = e
                }
            }
            loadedDir = d.absolutePath
        }
    }

    private fun bin(e: Entry) = File(dir, "${e.key}.bin")
    fun partFile(e: Entry) = File(dir, "${e.key}.part")
    private fun saveMeta(e: Entry) = runCatching {
        File(dir, "${e.key}.json").writeText(buildJsonObject { put("name", e.name); put("total", e.total); put("type", e.type); put("created", e.created); put("lastUsed", e.lastUsed); put("kind", e.kind); e.meta?.let { put("meta", it) } }.toString())
    }

    fun used(): Long { ensureLoaded(); return entries.values.sumOf { it.total } }

    private fun makeRoom(need: Long): Boolean {
        if (limitGb == 0) return true
        if (need > limitBytes) return false
        while (used() + need > limitBytes) {
            val victim = entries.values.filter { !it.writer.get() && it.readers.get() == 0 && !it.downloading }.minByOrNull { it.lastUsed } ?: return false
            log.info("cache full - removing '${victim.name}'")
            remove(victim)
        }
        return true
    }

    private fun remove(e: Entry) {
        e.deleted = true; entries.remove(e.key)
        runCatching { bin(e).delete(); partFile(e).delete(); File(dir, "${e.key}.json").delete() }
    }

    /** The cache entry for a file seen on the proxy (created when there is room), or null when it should not be cached. */
    fun begin(name: String, total: Long, type: String, cn: String? = null): Entry? {
        if (!enabled || total < MIN_SIZE || name.isBlank()) return null
        ensureLoaded()
        val key = Utils.sha256("$name|$total").take(24)
        entries[key]?.let { it.lastUsed = System.currentTimeMillis(); attach(it, cn); return it }
        synchronized(this) {
            entries[key]?.let { return it }
            if (!makeRoom(total)) { log.info("not caching '$name' (${total / 1_000_000} MB): over the cache limit"); return null }
            val e = Entry(key, name, total, type)
            e.meta = cn?.let { notes[it] }
            entries[key] = e; saveMeta(e)
            return e
        }
    }

    /** A finished copy by file name only - used when the original host cannot be reached (offline, link expired). */
    /** Every video that is completely saved, with its data file. */
    fun completed(): List<Pair<Entry, File>> { ensureLoaded(); return entries.values.filter { it.complete && bin(it).isFile }.map { it to bin(it) } }
    fun byName(name: String): Entry? { ensureLoaded(); return entries.values.filter { it.complete && it.name == name }.maxByOrNull { it.lastUsed } }

    /** Serve from disk if the requested range is on disk. Returns true when the request was answered. */
    suspend fun serve(call: io.ktor.server.application.ApplicationCall, e: Entry): Boolean {
        val f = if (e.complete) bin(e) else partFile(e)
        if (!f.isFile) return false
        e.readers.incrementAndGet(); e.lastUsed = System.currentTimeMillis()
        try {
            return com.cloudstreampc.server.FileServe.serve(call, f, ContentType.parse(e.type), e.total, if (e.complete) e.total else e.written)
        } finally { e.readers.decrementAndGet() }
    }

    /** Called when a streamed response that was being copied to disk ends (finished or the player went away). */
    fun after(e: Entry, headers: Map<String, String>, url: String) {
        if (e.deleted) return
        if (e.written >= e.total) finish(e) else schedule(e, headers, url)
    }

    private fun finish(e: Entry) {
        if (e.complete || e.deleted) return
        synchronized(e) {
            if (e.complete || e.deleted) return
            if (partFile(e).renameTo(bin(e))) { e.complete = true; e.written = e.total; saveMeta(e); log.info("cached '${e.name}' (${e.total / 1_000_000} MB)"); runCatching { Library.scan() } }
        }
    }

    private fun schedule(e: Entry, headers: Map<String, String>, url: String) {
        if (e.complete || e.deleted || e.downloading) return
        e.downloading = true
        scope.launch {
            try {
                gate.withPermit {
                    // slow or flaky hosts drop the connection now and then: carry on from where it stopped
                    for (attempt in 1..8) {
                        try { download(e, headers, url) }
                        catch (t: kotlinx.coroutines.CancellationException) { throw t }
                        catch (t: Throwable) { e.error = Utils.friendly(t); log.warn("cache download of '${e.name}' stopped: ${e.error} (try $attempt)") }
                        if (e.complete || e.deleted || e.written >= e.total) break
                        if (e.error?.startsWith("the host answered HTTP 4") == true) break   // link expired: wait for the next time you play it
                        delay(4000L * attempt)
                    }
                }
            } finally { e.downloading = false }
        }
    }

    private suspend fun download(e: Entry, headers: Map<String, String>, url: String) {
        delay(2500)
        while (busy.get() > 0 && !e.deleted) delay(2000)   // never compete with a video you are watching
        if (e.deleted || e.complete) return
        if (!e.writer.compareAndSet(false, true)) return
        try {
            val from = e.written
            Net.streamClient.prepareGet(Utils.safeUrl(url)) {
                headers.forEach { (k, v) -> if (!k.equals("host", true) && !k.equals("range", true)) header(k, v) }
                if (headers.keys.none { it.equals("user-agent", true) }) header(HttpHeaders.UserAgent, BROWSER_UA)
                header(HttpHeaders.Range, "bytes=$from-")
            }.execute { resp ->
                val ok = resp.status.value == 206 || (resp.status.value == 200 && from == 0L)
                if (!ok) { e.error = "the host answered HTTP ${resp.status.value}"; return@execute }
                RandomAccessFile(partFile(e), "rw").use { raf ->
                    raf.seek(from)
                    val ch = resp.bodyAsChannel(); val buf = ByteArray(128 * 1024)
                    var n = from
                    while (!e.deleted) {
                        if (busy.get() > 0) { delay(500); continue }   // pause while something plays
                        val r = ch.readAvailable(buf, 0, buf.size); if (r < 0) break; if (r == 0) continue
                        raf.write(buf, 0, r); n += r; e.written = n
                    }
                }
                e.error = null
            }
        } finally { e.writer.set(false) }
        if (!e.deleted && e.written >= e.total) finish(e)
    }


    // ---- streamed (HLS) videos: saved as one mp4 with ffmpeg once you stop watching
    class HlsJob(val key: String, val meta: JsonObject) {
        @Volatile var url = ""; @Volatile var headers = ""
        @Volatile var state = "waiting"      // waiting -> downloading -> (done | error)
        @Volatile var pct = 0; @Volatile var error: String? = null
        @Volatile var deleted = false; @Volatile var started = false
        @Volatile var proc: Process? = null
        @Volatile var created = System.currentTimeMillis()
        fun title() = meta["title"]?.jsonPrimitive?.contentOrNull ?: "Video"
    }
    private val jobs = ConcurrentHashMap<String, HlsJob>()
    @Volatile private var lastHls = 0L
    /** Called for every playlist and segment that goes through the proxy: while this keeps happening, someone is watching. */
    fun hlsTouch() { lastHls = System.currentTimeMillis() }

    fun hlsSeen(cn: String?, url: String, headersB64: String) {
        if (!enabled || cn == null) return
        val meta = notes[cn] ?: return
        ensureLoaded()
        val g = { k: String -> meta[k]?.jsonPrimitive?.contentOrNull ?: "" }
        val key = Utils.sha256("hls|" + g("title").lowercase() + "|" + g("year") + "|" + g("season") + "|" + g("episode")).take(24)
        entries[key]?.let { if (it.complete) { it.lastUsed = System.currentTimeMillis(); return } }
        val j = jobs.compute(key) { _, old -> if (old != null && old.state != "error" && !old.deleted) old else HlsJob(key, meta) }!!
        j.url = url; j.headers = headersB64   // the newest link carries the newest token
        synchronized(j) { if (j.started) return; j.started = true }
        scope.launch { runHls(j) }
    }

    private suspend fun runHls(j: HlsJob) {
        try {
            if (Ffmpeg.find("ffmpeg") == null) { j.state = "error"; j.error = "The video converter (ffmpeg) is not available yet - this stream cannot be saved"; return }
            gate.withPermit {
                while (!j.deleted && (System.currentTimeMillis() - lastHls < 25_000 || busy.get() > 0)) delay(2000)   // never compete with a video you are watching
                if (j.deleted) return@withPermit
                j.state = "downloading"; j.error = null
                doHls(j)
            }
        } catch (t: kotlinx.coroutines.CancellationException) { throw t }
        catch (t: Throwable) { j.state = "error"; j.error = Utils.friendly(t); log.warn("saving '${j.title()}' failed: ${j.error}") }
    }

    /** The links go through the loopback proxy, so segment URLs have no ".ts" ending; ffmpeg must not be picky about that (and about key/playlist file types). */
    private var hlsOpts: List<String>? = null
    private fun hlsInputOptions(ffmpeg: File): List<String> {
        hlsOpts?.let { return it }
        val help = runCatching {
            val p = ProcessBuilder(ffmpeg.absolutePath, "-hide_banner", "-h", "demuxer=hls").redirectErrorStream(true).start()
            val t = p.inputStream.bufferedReader().readText(); p.waitFor(); t
        }.getOrDefault("")
        val o = ArrayList<String>()
        if (help.contains("allowed_extensions")) o += listOf("-allowed_extensions", "ALL")
        if (help.contains("allowed_segment_extensions")) o += listOf("-allowed_segment_extensions", "ALL")
        if (help.contains("extension_picky")) o += listOf("-extension_picky", "0")
        hlsOpts = o; return o
    }

    private suspend fun doHls(j: HlsJob) = withContext(Dispatchers.IO) {
        val ffmpeg = Ffmpeg.find("ffmpeg")!!
        dir.mkdirs()
        val out = File(dir, "${j.key}.part"); out.delete()
        val input = "http://127.0.0.1:${ServerInfo.port}" + Proxy.proxyUrl(j.url, j.headers)
        // The output is given as a plain file name and ffmpeg is started inside the cache folder: a folder path with
        // non-English letters (a Windows user name, say) is mangled on its way to ffmpeg and gives "Invalid argument".
        // Progress comes from ffmpeg's normal status line (no extra "-progress pipe", which some Windows setups refuse).
        // Three tries: copy as is; copy the picture and re-encode the sound (AC3/DTS/Opus... do not fit an mp4 as they are);
        // re-encode everything. "Error opening output files: Invalid argument" is what ffmpeg says when a stream cannot be put into the mp4.
        val maps = listOf("-map", "0:v:0", "-map", "0:a:0?")
        // A synced/network folder (OneDrive, a share) can refuse the way an mp4 is written; the last two tries therefore write into the system temp folder and the file is copied over afterwards.
        val enc = listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k", "-ac", "2")
        val tries = listOf(
            Triple(listOf("-c", "copy"), "copy", false),
            Triple(listOf("-c:v", "copy", "-c:a", "aac", "-b:a", "192k", "-ac", "2"), "re-encoding the sound", false),
            Triple(listOf("-c", "copy"), "copy, writing to the temp folder", true),
            Triple(listOf("-c:v", "copy", "-c:a", "aac", "-b:a", "192k", "-ac", "2"), "re-encoding the sound, temp folder", true),
            Triple(enc, "re-encoding the video", true))
        val tmpDir = File(System.getProperty("java.io.tmpdir") ?: ".")
        var outFile = out
        log.info("saving '${j.title()}' (streamed video) with ffmpeg")
        var duration = 0.0; var lastProgress = System.currentTimeMillis(); val tail = ArrayDeque<String>()
        var code = -1
        var proc: Process? = null
        val watchdog = launch {
            while (true) {
                delay(5000)
                val p = proc ?: continue
                if (!p.isAlive) continue
                if (j.deleted || System.currentTimeMillis() - lastProgress > 180_000) { if (!j.deleted) j.error = "the host stopped sending data"; p.destroy() }
            }
        }
        try {
            for ((n, t) in tries.withIndex()) {
                out.delete(); outFile.delete(); tail.clear(); lastProgress = System.currentTimeMillis(); j.error = null
                outFile = if (t.third) File(tmpDir, "cspc-${j.key}.part") else out
                val cmd = listOf(ffmpeg.absolutePath, "-hide_banner", "-nostdin", "-y", "-loglevel", "info", "-stats") + hlsInputOptions(ffmpeg) + listOf("-i", input, "-sn", "-dn") + maps + t.first + listOf("-f", "mp4", outFile.name)
                if (n > 0) log.info("saving '${j.title()}': trying again, ${t.second}")
                val pr = ProcessBuilder(cmd).directory(outFile.parentFile).redirectErrorStream(true).start(); proc = pr; j.proc = pr
                pr.inputStream.bufferedReader().forEachLine { line ->
                    Regex("""Duration: (\d+):(\d+):(\d+(?:\.\d+)?)""").find(line)?.let { m -> if (duration == 0.0) duration = m.groupValues[1].toDouble() * 3600 + m.groupValues[2].toDouble() * 60 + m.groupValues[3].toDouble() }
                    val tm = Regex("""time=(\d+):(\d+):(\d+(?:\.\d+)?)""").find(line)
                    if (tm != null) {
                        lastProgress = System.currentTimeMillis()
                        val sec = tm.groupValues[1].toDouble() * 3600 + tm.groupValues[2].toDouble() * 60 + tm.groupValues[3].toDouble()
                        if (duration > 0 && sec > 0) j.pct = (sec * 100 / duration).toInt().coerceIn(0, 99)
                    } else if (line.isNotBlank()) { tail.addLast(line.take(220)); if (tail.size > 12) tail.removeFirst() }
                }
                code = pr.waitFor()
                if (j.deleted) { out.delete(); outFile.delete(); return@withContext }
                if (code == 0 && outFile.length() >= 200_000) {
                    if (outFile != out) { try { outFile.copyTo(out, overwrite = true); outFile.delete() } catch (x: Throwable) { log.warn("could not copy the saved video into the cache folder: ${x.message}"); j.error = "Could not write into the cache folder (" + (x.message ?: "unknown") + ")"; outFile.delete() } }
                    if (j.error == null) break
                }
                log.warn("ffmpeg (${t.second}) failed, exit $code: " + tail.joinToString(" | "))
                if (j.error != null) break   // the host stopped sending data: another try will not help
            }
            if (code != 0 || out.length() < 200_000) {
                out.delete(); j.state = "error"
                j.error = j.error ?: tail.filter { it.contains("rror") || it.contains("HTTP") || it.contains("denied") || it.contains("Could not") || it.contains("not currently") || it.contains("Unable") }.takeLast(2).joinToString(" / ").ifBlank { null } ?: "ffmpeg could not read the stream (exit $code)"
                log.warn("saving '${j.title()}' failed: ${j.error}"); return@withContext
            }
            if (limitGb != 0 && out.length() > limitBytes) { out.delete(); j.state = "error"; j.error = "This video is larger than your cache limit (${limitGb} GB)"; return@withContext }
            val e = Entry(j.key, j.title().replace(Regex("""[\\/:*?"<>|]"""), " ") + ".mp4", out.length(), "video/mp4")
            e.meta = j.meta; e.kind = "hls"; e.complete = true; e.written = e.total
            // make room first (the oldest copies go), then move the finished file in
            if (!makeRoom(e.total)) { out.delete(); j.state = "error"; j.error = "The cache is full"; return@withContext }
            if (!out.renameTo(bin(e))) { out.delete(); j.state = "error"; j.error = "Could not write into the cache folder"; return@withContext }
            e.name = e.fileName()
            entries[e.key] = e; saveMeta(e); jobs.remove(j.key); j.state = "done"; j.pct = 100
            log.info("saved '${j.title()}' (${e.total / 1_000_000} MB)")
            runCatching { Library.scan() }
        } finally { watchdog.cancel(); runCatching { proc?.destroy() }; runCatching { outFile.takeIf { it != out }?.delete() }; j.proc = null }
    }

    private fun dropJob(key: String) { jobs.remove(key)?.let { it.deleted = true; runCatching { it.proc?.destroy() }; runCatching { File(dir, "${it.key}.part").delete() } } }

    // ---- management API
    fun list(): JsonArray { ensureLoaded(); return buildJsonArray {
        fun metaFields(b: JsonObjectBuilder, m: JsonObject?) { m?.forEach { (k, v) -> if (k in setOf("title", "year", "poster", "type", "season", "episode", "epTitle", "imdb")) b.put(k, v) } }
        jobs.values.filter { !it.deleted }.sortedByDescending { it.created }.forEach { j ->
            add(buildJsonObject { put("key", j.key); put("name", j.title()); put("total", 0); put("written", 0); put("complete", false); put("kind", "hls")
                put("active", j.state == "downloading"); put("state", j.state); put("pct", j.pct); put("lastUsed", j.created); j.error?.let { put("error", it) }; metaFields(this, j.meta) })
        }
        entries.values.sortedByDescending { it.lastUsed }.forEach { e ->
            add(buildJsonObject { put("key", e.key); put("name", e.name); put("total", e.total); put("written", e.written); put("complete", e.complete); put("kind", e.kind)
                put("pct", if (e.total > 0) (e.written * 100 / e.total).toInt() else 0)
                put("active", e.downloading || e.writer.get()); put("lastUsed", e.lastUsed); e.error?.let { put("error", it) }; metaFields(this, e.meta) })
        }
    } }
    fun file(key: String): Pair<Entry, File>? { ensureLoaded(); val e = entries[key] ?: return null; return if (e.complete && bin(e).isFile) e to bin(e) else null }
    fun delete(key: String) { ensureLoaded(); dropJob(key); entries[key]?.let { remove(it) } }
    fun clear() { ensureLoaded(); jobs.keys.toList().forEach { dropJob(it) }; entries.values.toList().forEach { remove(it) } }
    fun freeSpace(): Long = runCatching { dir.apply { mkdirs() }.usableSpace }.getOrDefault(0L)
    fun count(): Int { ensureLoaded(); return entries.size }
}
