package com.cloudstreampc.media

import com.cloudstreampc.net.BROWSER_UA
import com.cloudstreampc.server.Proxy
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * On-the-fly "compatibility mode". We publish a normal VOD HLS playlist (fixed 6 s segments, so the player gets a
 * real duration and can seek anywhere) and cut each segment with its own ffmpeg run: H.264 video + AAC stereo in MPEG-TS.
 * Finished segments are cached on disk, and the next ones are prepared ahead of the player.
 */
object Transcoder {
    private val log = LoggerFactory.getLogger("transcode")
    const val SEG = 6
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(maxOf(2, Runtime.getRuntime().availableProcessors() / 4))
    private val inflight = ConcurrentHashMap<String, CompletableDeferred<File>>()
    private val infos = ConcurrentHashMap<String, Info>()

    class Info(val duration: Double, val vcodec: String, val width: Int, val height: Int, val audioIndex: Int, val acodec: String)

    /** ffmpeg reads the video through this app's own proxy: the JVM handles DNS/TLS/redirects/headers and URL escaping, so odd file names (spaces, [ ], +) work. */
    private fun src(url: String, headers: Map<String, String>): String =
        "http://127.0.0.1:${com.cloudstreampc.server.ServerInfo.port}" + com.cloudstreampc.server.Proxy.proxyUrl(url, if (headers.isEmpty()) "" else com.cloudstreampc.server.Proxy.encodeHeaders(headers))

    private fun inputArgs(headers: Map<String, String>): List<String> {
        val ua = headers.entries.firstOrNull { it.key.equals("user-agent", true) }?.value ?: BROWSER_UA
        val h = headers.filter { !it.key.equals("user-agent", true) && !it.key.equals("host", true) && !it.key.equals("range", true) }
            .entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
        return buildList {
            add("-user_agent"); add(ua)
            if (h.isNotEmpty()) { add("-headers"); add(h) }
            addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "4", "-rw_timeout", "25000000"))
        }
    }

    private fun key(url: String, q: Int) = Utils.sha256("$url|$q").take(20)

    private val durRe = Regex("""Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)""")
    private val streamRe = Regex("""Stream #\d+:\d+(?:\[[^\]]*\])?(?:\((\w*)\))?[^:]*:\s*(Video|Audio):\s*([\w\-]+)(.*)""")
    private val sizeRe = Regex("""(\d{2,5})x(\d{2,5})""")

    /** Reads the stream layout with ffmpeg itself (no separate ffprobe needed): `ffmpeg -i <url>` prints it and exits. */
    suspend fun probe(url: String, headers: Map<String, String>): Info {
        infos[url]?.let { return it }
        val ffmpeg = Ffmpeg.find("ffmpeg") ?: throw IllegalStateException("the video converter (ffmpeg) is not ready yet")
        val text = withContext(Dispatchers.IO) {
            val cmd = listOf(ffmpeg.path, "-hide_banner", "-nostdin", "-analyzeduration", "8000000", "-probesize", "16000000") + inputArgs(emptyMap()) + listOf("-i", src(url, headers))
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val t = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { if (sb.length < 60_000) sb.appendLine(it) } } }.apply { isDaemon = true; start() }
            if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroyForcibly(); throw IllegalStateException("reading the video timed out") }
            t.join(1000)
            sb.toString()
        }
        val m = durRe.find(text) ?: throw IllegalStateException("could not read the video (${text.lineSequence().lastOrNull { it.isNotBlank() && !it.startsWith("At least one output") }?.trim().orEmpty().ifBlank { "unknown error" }})")
        val dur = m.groupValues[1].toInt() * 3600 + m.groupValues[2].toInt() * 60 + m.groupValues[3].toDouble()
        var vcodec = "?"; var w = 0; var hgt = 0
        val audios = ArrayList<Pair<String, String>>()   // language, codec
        for (line in text.lineSequence()) {
            val sm = streamRe.find(line.trim()) ?: continue
            val kind = sm.groupValues[2]; val codec = sm.groupValues[3]
            if (kind == "Video" && vcodec == "?") {
                vcodec = codec
                sizeRe.find(sm.groupValues[4])?.let { w = it.groupValues[1].toInt(); hgt = it.groupValues[2].toInt() }
            } else if (kind == "Audio") audios += sm.groupValues[1].lowercase() to codec
        }
        if (dur <= 0.0) throw IllegalStateException("this stream has no known length, so it cannot be converted")
        val ai = audios.indexOfFirst { it.first.startsWith("en") }.let { if (it >= 0) it else if (audios.isEmpty()) -1 else 0 }
        val info = Info(dur, vcodec, w, hgt, ai, audios.getOrNull(ai)?.second ?: "none")
        log.info("probe ${url.substringBefore('?').takeLast(70)}: ${info.vcodec} ${info.width}x${info.height}, audio ${info.acodec} (track ${info.audioIndex}), ${info.duration.toInt()} s")
        infos[url] = info
        return info
    }

    suspend fun playlist(url: String, headers: Map<String, String>, hParam: String, q: Int, pin: String?): String {
        val info = probe(url, headers)
        val n = Math.ceil(info.duration / SEG).toInt()
        val extra = (if (pin.isNullOrEmpty()) "" else "&pin=" + java.net.URLEncoder.encode(pin, "UTF-8"))
        val base = "url=" + java.net.URLEncoder.encode(url, "UTF-8") + "&h=" + java.net.URLEncoder.encode(hParam, "UTF-8") + "&q=$q" + extra
        return buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$SEG\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            for (i in 0 until n) {
                val d = if (i == n - 1) info.duration - SEG * i else SEG.toDouble()
                append("#EXTINF:${"%.3f".format(java.util.Locale.ROOT, d)},\n/api/transcode/seg?$base&n=$i\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
    }

    /** One segment; concurrent requests for the same segment share one ffmpeg run. */
    suspend fun segment(url: String, headers: Map<String, String>, q: Int, n: Int): File {
        val info = probe(url, headers)
        val k = key(url, q)
        val f = fileFor(k, n)
        if (f.isFile && f.length() > 0) { prefetch(url, headers, q, n + 1, info); return f }
        val res = produce(url, headers, q, n, info)
        prefetch(url, headers, q, n + 1, info); prefetch(url, headers, q, n + 2, info)
        return res
    }

    private fun fileFor(k: String, n: Int) = File(File(Utils.dataDir, "cache/tc/$k").apply { mkdirs() }, "$n.ts")

    private fun prefetch(url: String, headers: Map<String, String>, q: Int, n: Int, info: Info) {
        if (n * SEG >= info.duration) return
        if (fileFor(key(url, q), n).isFile) return
        scope.launch { runCatching { produce(url, headers, q, n, info) } }
    }

    private suspend fun produce(url: String, headers: Map<String, String>, q: Int, n: Int, info: Info): File {
        val k = key(url, q)
        val dest = fileFor(k, n)
        if (dest.isFile && dest.length() > 0) return dest
        val id = "$k/$n"
        val mine = CompletableDeferred<File>()
        val existing = inflight.putIfAbsent(id, mine)
        if (existing != null) return existing.await()
        try {
            val f = gate.withPermit { withContext(Dispatchers.IO) { run(url, headers, q, n, info, dest) } }
            mine.complete(f); return f
        } catch (t: Throwable) { mine.completeExceptionally(t); throw t }
        finally { inflight.remove(id) }
    }

    private fun run(url: String, headers: Map<String, String>, q: Int, n: Int, info: Info, dest: File): File {
        val ffmpeg = Ffmpeg.find("ffmpeg") ?: throw IllegalStateException("ffmpeg not installed")
        val start = n * SEG
        val cap = if (q in listOf(480, 720, 1080)) q else 1080
        val tmp = File(dest.parentFile, "$n.ts.part")
        val cmd = ArrayList<String>().apply {
            addAll(listOf(ffmpeg.path, "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-analyzeduration", "5000000", "-probesize", "10000000"))
            addAll(inputArgs(emptyMap()))
            if (start > 0) addAll(listOf("-ss", start.toString()))
            addAll(listOf("-i", src(url, headers), "-t", SEG.toString(), "-map", "0:v:0"))
            if (info.audioIndex >= 0) addAll(listOf("-map", "0:a:${info.audioIndex}")) else add("-an")
            addAll(listOf("-vf", "scale=-2:'min($cap,ih)',format=yuv420p", "-c:v", "libx264", "-preset", "veryfast", "-profile:v", "high", "-level", "4.1",
                "-crf", if (cap <= 480) "26" else "23", "-maxrate", if (cap <= 480) "2M" else if (cap <= 720) "4M" else "8M", "-bufsize", "16M",
                "-sc_threshold", "0", "-force_key_frames", "0"))
            if (info.audioIndex >= 0) addAll(listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2", "-ar", "48000", "-af", "aresample=async=1:min_hard_comp=0.100"))
            addAll(listOf("-sn", "-dn", "-output_ts_offset", start.toString(), "-muxdelay", "0", "-muxpreload", "0", "-f", "mpegts", tmp.path))
        }
        val t0 = System.currentTimeMillis()
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val err = StringBuilder()
        val drain = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { if (err.length < 2000) err.appendLine(it) } } }.apply { isDaemon = true; start() }
        if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); tmp.delete(); throw IllegalStateException("converting the video took too long (segment $n)") }
        drain.join(500)
        if (p.exitValue() != 0 || !tmp.isFile || tmp.length() == 0L) {
            tmp.delete(); throw IllegalStateException("ffmpeg failed on segment $n: ${err.toString().trim().lineSequence().lastOrNull().orEmpty()}")
        }
        dest.delete(); tmp.renameTo(dest)
        log.info("segment $n ready in ${System.currentTimeMillis() - t0} ms (${dest.length() / 1024} KB)")
        return dest
    }

    /** Old converted segments are only useful for a short while. */
    fun cleanup() {
        runCatching {
            val root = File(Utils.dataDir, "cache/tc")
            val cutoff = System.currentTimeMillis() - 12L * 3600_000
            root.listFiles()?.forEach { d -> if (d.isDirectory && d.lastModified() < cutoff) d.deleteRecursively() }
        }
    }
}
