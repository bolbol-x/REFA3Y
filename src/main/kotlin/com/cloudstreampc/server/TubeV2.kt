package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.media.Ffmpeg
import com.cloudstreampc.model.RawLink
import com.cloudstreampc.util.Utils
import kotlinx.serialization.json.*
import java.io.File
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Refa3y-tube v2 powered by yt-dlp (tools/yt-dlp.exe, auto-downloaded to the data dir
 *  if missing). Bundled NewPipeExtractor and raw Innertube both failed against current
 *  YouTube on 2026-12-31 (empty catalog, "page needs to be reloaded"); yt-dlp works.
 *  Catalog pages (videos/shorts/playlists/live, 30 at a time, Load more = next range)
 *  cache 6 h, stream info caches 2 h, downloads merge best <=1080p into a permanent
 *  on-disk cache. Playback uses REFA3Y's own player with proxied direct streams. */
object TubeV2 {
    private const val CACHE_KEY = "tube.v2cache"
    private const val CATALOG_TTL = 6L * 60 * 60 * 1000
    private const val STREAM_TTL = 2L * 60 * 60 * 1000
    private const val PAGE_SIZE = 30
    private val lock = Any()

    // ---------- settings cache ----------
    private fun cacheMap(): MutableMap<String, JsonObject> {
        val raw = runCatching { Db.getSetting(CACHE_KEY) }.getOrNull() ?: return mutableMapOf()
        val obj = runCatching { Utils.json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: return mutableMapOf()
        return obj.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.toMap().toMutableMap()
    }

    private fun cached(key: String, ttl: Long, force: Boolean, build: () -> JsonObject): JsonObject {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val hit = cacheMap()[key]
            val at = (hit?.get("at") as? JsonPrimitive)?.longOrNull ?: 0L
            val data = hit?.get("data") as? JsonObject
            if (!force && data != null && now - at < ttl)
                return JsonObject(data + ("cachedAt" to JsonPrimitive(at)) + ("fromCache" to JsonPrimitive(true)))
            return try {
                val fresh = build()
                val map = cacheMap()
                map[key] = buildJsonObject { put("at", now); put("data", fresh) }
                if (map.size > 80) map.entries.sortedBy { (it.value["at"] as? JsonPrimitive)?.longOrNull ?: 0L }
                    .take(map.size - 80).forEach { map.remove(it.key) }
                Db.setSetting(CACHE_KEY, JsonObject(map).toString())
                JsonObject(fresh + ("cachedAt" to JsonPrimitive(now)) + ("fromCache" to JsonPrimitive(false)))
            } catch (e: Exception) {
                if (data != null) JsonObject(data + ("cachedAt" to JsonPrimitive(at)) +
                    ("fromCache" to JsonPrimitive(true)) + ("staleError" to JsonPrimitive(e.message ?: "fetch failed")))
                else throw e
            }
        }
    }

    // ---------- yt-dlp ----------
    @Volatile private var ytDlpPath: String? = null

    private fun ytDlp(): String {
        ytDlpPath?.let { return it }
        val candidates = listOf(
            File("tools/yt-dlp.exe"), File("tools/yt-dlp"),
            File(Utils.dataDir, "yt-dlp.exe"), File(Utils.dataDir, "yt-dlp"),
            File("C:/_Data/NEXUS/CLOUDSTREAM/tools/yt-dlp.exe")
        )
        candidates.firstOrNull { it.isFile }?.let { ytDlpPath = it.absolutePath; return it.absolutePath }
        // self-heal: fetch the official Windows build into the data dir
        val dest = File(Utils.dataDir, "yt-dlp.exe")
        URL("https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe").openStream().use { input ->
            dest.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
        }
        if (!dest.isFile || dest.length() == 0L) throw IllegalStateException("yt-dlp is missing and could not be downloaded")
        ytDlpPath = dest.absolutePath
        return dest.absolutePath
    }

    private fun runYtDlp(args: List<String>, timeoutSec: Long = 180): Pair<Int, String> {
        val cmd = listOf(ytDlp(), "--js-runtimes", "node", "--no-warnings") + args
        val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
        var out = ""; var err = ""
        val tOut = Thread { out = proc.inputStream.readBytes().toString(Charsets.UTF_8) }.apply { start() }
        val tErr = Thread { err = proc.errorStream.readBytes().toString(Charsets.UTF_8) }.apply { start() }
        if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            throw IllegalStateException("yt-dlp timed out")
        }
        tOut.join(5000); tErr.join(5000)
        return proc.exitValue() to if (proc.exitValue() == 0) out else err.ifBlank { out }
    }

    private fun ytJson(args: List<String>): JsonObject {
        val (code, text) = runYtDlp(args)
        if (code != 0) throw IllegalStateException(
            text.lineSequence().firstOrNull { it.contains("ERROR") }?.substringAfter("ERROR:")?.trim()
                ?: "yt-dlp failed")
        val start = text.indexOf('{')
        if (start < 0) throw IllegalStateException("yt-dlp returned no data")
        return Utils.json.parseToJsonElement(text.substring(start)) as? JsonObject
            ?: throw IllegalStateException("yt-dlp returned unexpected data")
    }

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.longOrNull
        ?: (this as? JsonPrimitive)?.doubleOrNull?.toLong()

    private fun thumbOf(e: JsonObject): String =
        e["thumbnails"].arr().orEmpty().mapNotNull { it.obj() }
            .maxByOrNull { (it["width"] as? JsonPrimitive)?.intOrNull ?: 0 }?.get("url").str()
            ?: e["thumbnail"].str().orEmpty()

    private fun entryItem(e: JsonObject, kind: String, channelId: String, channelName: String): JsonObject? {
        val rawId = e["id"].str().orEmpty()
        val url = e["url"].str().orEmpty()
        val id = when (kind) {
            "playlist" -> Regex("""list=([\w-]+)""").find(url)?.groupValues?.get(1) ?: rawId
            else -> Regex("""(?:watch\?v=|youtu\.be/|shorts/)([\w-]{11})""").find(url)?.groupValues?.get(1) ?: rawId
        }
        if (id.isBlank() || e["title"].str().isNullOrBlank()) return null
        return buildJsonObject {
            put("kind", kind); put("id", id); put("title", e["title"].str().orEmpty())
            put("thumb", thumbOf(e).ifBlank { if (kind == "playlist") "" else "https://i.ytimg.com/vi/$id/hqdefault.jpg" })
            e["duration"].long()?.let { put("duration", it) }
            e["view_count"].long()?.let { put("views", it) }
            e["timestamp"].long()?.let { put("publishedAt", it * 1000) }
            e["playlist_count"].long()?.let { put("count", it) }
            put("channelId", channelId)
            put("channel", e["channel"].str() ?: e["uploader"].str() ?: channelName)
            put("live", e["live_status"].str() == "is_live")
        }
    }

    fun catalog(channelId: String, tab: String, page: String?, force: Boolean): JsonObject {
        val start = page?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val end = start + PAGE_SIZE - 1
        val ytTab = if (tab == "live") "streams" else tab
        return cached("cat3|$channelId|$tab|$start", CATALOG_TTL, force) {
            try {
                val root = ytJson(listOf("--flat-playlist", "--playlist-start", "$start", "--playlist-end", "$end",
                    "-J", "https://www.youtube.com/channel/$channelId/$ytTab"))
                val name = root["channel"].str() ?: root["uploader"].str().orEmpty()
                val kind = when (tab) { "playlists" -> "playlist"; "shorts" -> "short"; else -> "video" }
                val items = root["entries"].arr().orEmpty().mapNotNull { it.obj() }
                    .mapNotNull { entryItem(it, kind, channelId, name) }
                buildJsonObject {
                    put("channelId", channelId); put("channel", name); put("tab", tab)
                    put("items", JsonArray(items))
                    if (items.size >= PAGE_SIZE) put("nextPage", "${end + 1}")
                }
            } catch (e: Exception) {
                if ((e.message ?: "").contains("does not have a")) buildJsonObject {
                    put("channelId", channelId); put("channel", ""); put("tab", tab)
                    put("items", JsonArray(emptyList())); put("tabMissing", true)
                } else throw e
            }
        }
    }

    fun playlist(playlistId: String, page: String?, force: Boolean): JsonObject {
        val start = page?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val end = start + PAGE_SIZE - 1
        return cached("pl3|$playlistId|$start", CATALOG_TTL, force) {
            val root = ytJson(listOf("--flat-playlist", "--playlist-start", "$start", "--playlist-end", "$end",
                "-J", "https://www.youtube.com/playlist?list=$playlistId"))
            val channel = root["channel"].str() ?: root["uploader"].str().orEmpty()
            val items = root["entries"].arr().orEmpty().mapNotNull { it.obj() }
                .mapNotNull { entryItem(it, "video", "", channel) }
            buildJsonObject {
                put("playlistId", playlistId)
                put("title", root["title"].str().orEmpty()); put("channel", channel)
                put("items", JsonArray(items))
                if (items.size >= PAGE_SIZE) put("nextPage", "${end + 1}")
            }
        }
    }

    // ---------- streams for the original player ----------
    fun stream(videoId: String, force: Boolean): JsonObject {
        // cached download plays instantly: no yt-dlp extraction at all
        if (!force && downloadFile(videoId).isFile) {
            val title = downloadFileAndName(videoId)?.second?.removeSuffix(".mp4") ?: videoId
            return buildJsonObject {
                put("id", videoId); put("title", title); put("downloaded", true)
                put("links", JsonArray(listOf(buildJsonObject {
                    put("url", "/api/tube/download/file?id=$videoId"); put("direct", "/api/tube/download/file?id=$videoId")
                    put("quality", "1080p"); put("name", "Cached download"); put("type", "video")
                    put("proxied", false); put("headers", buildJsonObject { })
                })))
                put("subtitles", JsonArray(emptyList()))
            }
        }
        val base = streamCached(videoId, force)
        if (!downloadFile(videoId).isFile) return base
        val local = buildJsonObject {
            put("url", "/api/tube/download/file?id=$videoId"); put("direct", "/api/tube/download/file?id=$videoId")
            put("quality", "1080p"); put("name", "Cached download"); put("type", "video")
            put("proxied", false); put("headers", buildJsonObject { })
        }
        val links = listOf(local) + (base["links"].arr().orEmpty())
        return JsonObject(base + ("links" to JsonArray(links)) + ("downloaded" to JsonPrimitive(true)))
    }

    private fun streamCached(videoId: String, force: Boolean): JsonObject =
        cached("stream4|$videoId", STREAM_TTL, force) {
            val root = ytJson(listOf("--extractor-args", "youtube:skip=translated_subs",
                "--socket-timeout", "10", "--retries", "2", "--extractor-retries", "2",
                "-J", "https://www.youtube.com/watch?v=$videoId"))
            val formats = root["formats"].arr().orEmpty().mapNotNull { it.obj() }
                .filter { it["url"].str() != null }
            val links = mutableListOf<JsonObject>()
            fun addLink(url: String, quality: String, name: String, hls: Boolean = false) {
                if (!url.startsWith("http")) return
                val l = Proxy.wrap(RawLink(url = url, quality = quality, name = name, proxy = true, hls = hls), true)
                links.add(buildJsonObject {
                    put("url", l.url); put("direct", l.direct); put("quality", l.quality ?: quality)
                    put("name", l.name ?: name); put("type", l.type); put("proxied", l.proxied)
                    put("headers", buildJsonObject { })
                })
            }
            formats.filter {
                    val v = it["vcodec"].str(); val a = it["acodec"].str()
                    v != null && v != "none" && a != null && a != "none" &&
                        !(it["protocol"].str() ?: "").contains("m3u8")
                }
                .sortedByDescending { (it["height"] as? JsonPrimitive)?.intOrNull ?: 0 }
                .distinctBy { (it["height"] as? JsonPrimitive)?.intOrNull ?: 0 }
                .forEach { f ->
                    val h = (f["height"] as? JsonPrimitive)?.intOrNull ?: 0
                    addLink(f["url"].str()!!, if (h > 0) "${h}p" else f["format_note"].str().orEmpty(), "YouTube ${h}p")
                }
            // HLS last: YouTube's DVR manifest starts at the live edge in hls.js (plays ~1s, no audio);
            // the muxed progressive stream starts instantly with audio. HD stays available in Sources.
            formats.filter { (it["protocol"].str() ?: "").contains("m3u8") }
                .maxByOrNull { (it["height"] as? JsonPrimitive)?.intOrNull ?: 0 }
                ?.let { addLink(it["url"].str()!!, "Auto", "YouTube HD (HLS)", true) }
            if (links.isEmpty()) throw IllegalStateException("No playable stream found for this video")
            val subs = mutableListOf<JsonObject>()
            for (source in listOf("subtitles", "automatic_captions")) {
                val byLang = root[source].obj() ?: continue
                for (lang in listOf("en", "ar")) {
                    val tracks = byLang[lang].arr().orEmpty().mapNotNull { it.obj() }
                    val vtt = tracks.firstOrNull { it["ext"].str() == "vtt" } ?: tracks.firstOrNull()
                    val u = vtt?.get("url").str() ?: continue
                    if (subs.none { it["lang"].str() == lang })
                        subs.add(buildJsonObject { put("lang", lang); put("url", u) })
                }
            }
            buildJsonObject {
                put("id", videoId)
                put("title", root["title"].str().orEmpty())
                put("duration", root["duration"].long() ?: 0)
                put("channel", root["channel"].str() ?: root["uploader"].str().orEmpty())
                put("links", JsonArray(links))
                put("subtitles", JsonArray(subs))
                put("downloaded", downloadFile(videoId).isFile)
            }
        }

    // ---------- downloads (permanent cache) ----------
    private val dlDir: File get() = File(Utils.dataDir, "tube-downloads").apply { mkdirs() }
    private fun downloadFile(videoId: String) = File(dlDir, "$videoId.mp4")
    private fun metaFile(videoId: String) = File(dlDir, "$videoId.json")
    private val dlExec = Executors.newSingleThreadExecutor { r -> Thread(r, "tube-download").apply { isDaemon = true } }
    private val dlState = ConcurrentHashMap<String, JsonObject>()

    private fun setState(id: String, state: String, title: String = "", error: String = "", percent: Int = -1) {
        dlState[id] = buildJsonObject {
            put("id", id); put("state", state); put("title", title)
            if (error.isNotBlank()) put("error", error)
            if (percent >= 0) put("percent", percent)
            val f = downloadFile(id)
            if (f.isFile) put("size", f.length())
        }
    }

    fun downloads(): JsonObject = buildJsonObject {
        put("downloads", JsonArray(dlDir.listFiles { f -> f.name.endsWith(".mp4") && !f.name.endsWith(".part.mp4") }
            ?.map { f -> buildJsonObject { put("id", f.name.removeSuffix(".mp4")); put("size", f.length()) } }
            ?: emptyList()))
    }

    fun downloadStatus(videoId: String): JsonObject {
        if (downloadFile(videoId).isFile) setState(videoId, "done")
        return dlState[videoId] ?: buildJsonObject { put("id", videoId); put("state", "none") }
    }

    fun startDownload(videoId: String, titleHint: String): JsonObject {
        if (downloadFile(videoId).isFile) { setState(videoId, "done", titleHint); return downloadStatus(videoId) }
        val cur = (dlState[videoId]?.get("state") as? JsonPrimitive)?.contentOrNull
        if (cur == "downloading" || cur == "queued") return downloadStatus(videoId)
        setState(videoId, "queued", titleHint)
        dlExec.execute {
            try {
                setState(videoId, "downloading", titleHint, percent = 0)
                val title = runCatching { stream(videoId, false)["title"].str() }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: titleHint
                dlDir.listFiles { f -> f.name.startsWith("$videoId.part.") }?.forEach { it.delete() }
                val args = mutableListOf(
                    ytDlp(), "--js-runtimes", "node", "--no-warnings", "--no-playlist",
                    "-f", "bv*[height<=1080][vcodec^=avc1]+ba[acodec^=mp4a]/bv*[height<=1080]+ba/b[height<=1080]/b",
                    "--merge-output-format", "mp4",
                    "-o", File(dlDir, "$videoId.part.%(ext)s").absolutePath
                )
                Ffmpeg.find("ffmpeg")?.parentFile?.let { args.addAll(listOf("--ffmpeg-location", it.absolutePath)) }
                args.add("https://www.youtube.com/watch?v=$videoId")
                val proc = ProcessBuilder(args).redirectErrorStream(true).start()
                var lastLine = ""
                proc.inputStream.bufferedReader().forEachLine { line ->
                    lastLine = line
                    Regex("""\[download\]\s+([\d.]+)%""").find(line)?.groupValues?.get(1)
                        ?.toDoubleOrNull()?.let { setState(videoId, "downloading", title, percent = it.toInt()) }
                }
                val code = proc.waitFor()
                val produced = dlDir.listFiles { f -> f.name.startsWith("$videoId.part.") && !f.name.endsWith(".part") }
                    ?.maxByOrNull { it.length() }
                if (code != 0 || produced == null || produced.length() == 0L)
                    throw IllegalStateException(lastLine.substringAfter("ERROR:").trim().ifBlank { "Download failed" })
                val dest = downloadFile(videoId); dest.delete()
                if (!produced.renameTo(dest)) { produced.copyTo(dest, overwrite = true); produced.delete() }
                metaFile(videoId).writeText(buildJsonObject {
                    put("id", videoId); put("title", title)
                    put("downloadedAt", System.currentTimeMillis())
                }.toString())
                setState(videoId, "done", title, percent = 100)
            } catch (e: Exception) {
                setState(videoId, "error", titleHint, e.message ?: "Download failed")
            }
        }
        return downloadStatus(videoId)
    }

    fun downloadFileAndName(videoId: String): Pair<File, String>? {
        val f = downloadFile(videoId)
        if (!f.isFile) return null
        val title = runCatching {
            val o = Utils.json.parseToJsonElement(metaFile(videoId).readText()) as JsonObject
            (o["title"] as? JsonPrimitive)?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: videoId
        val safe = title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(120).trim().ifBlank { videoId }
        return f to "$safe.mp4"
    }
}
