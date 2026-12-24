package com.cloudstreampc.media

import com.cloudstreampc.sources.Meta
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Your own videos, like a Jellyfin library: add folders, REFA3Y finds the movies and episodes by their file names,
 * looks up posters and details, and serves the files to every device that opens the site.
 */
object Library {
    private val log = LoggerFactory.getLogger("library")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val VIDEO = setOf("mp4", "m4v", "mkv", "webm", "avi", "mov", "ts", "wmv", "flv", "mpg", "mpeg", "m2ts", "ogv")

    @Serializable data class LFile(val id: String, val path: String, val size: Long, val season: Int? = null, val episode: Int? = null, val name: String? = null) {
        /** The real file name (videos saved by the cache live in `<key>.bin` files but keep their original name). */
        val displayName: String get() = name ?: File(path).name
        val isCache: Boolean get() = name != null
    }
    @Serializable data class LItem(
        val id: String, val title: String, val year: Int? = null, val type: String, val files: List<LFile>,
        val imdb: String? = null, val poster: String? = null, val background: String? = null, val tried: Boolean = false
    )
    @Serializable data class Store(val folders: List<String> = emptyList(), val items: List<LItem> = emptyList())

    @Volatile private var store = Store()
    @Volatile private var fileIndex: Map<String, LFile> = emptyMap()
    @Volatile private var loaded = false
    val scanning = AtomicBoolean(false)
    private val storeFile get() = File(Utils.dataDir, "library.json")

    private fun load() {
        if (loaded) return; loaded = true
        runCatching { store = Utils.json.decodeFromString<Store>(storeFile.readText()) }
        reindex()
    }
    private fun reindex() { fileIndex = store.items.flatMap { it.files }.associateBy { it.id } }
    private fun save() { runCatching { storeFile.writeText(Utils.json.encodeToString(store)) } }

    fun folders(): List<String> { load(); return store.folders }
    fun items(): List<LItem> { load(); return store.items }
    fun file(id: String): LFile? { load(); return fileIndex[id] }

    fun addFolder(path: String) {
        load()
        val f = File(path.trim().trim('"'))
        require(f.isDirectory) { "That folder does not exist on this PC" }
        val p = f.absolutePath
        if (store.folders.none { it.equals(p, true) }) { store = store.copy(folders = store.folders + p); save() }
        scan()
    }
    fun removeFolder(path: String) {
        load(); store = store.copy(folders = store.folders.filterNot { it.equals(path, true) }); save(); scan()
    }

    // ---------------------------------------------------------------- reading file names
    private class Parsed(val title: String, val year: Int?, val season: Int?, val episode: Int?)
    private val TAGS = Regex("""(?i)\b(2160p|1080p|1080i|720p|576p|480p|4k|uhd|blu-?ray|brrip|bdrip|web-?rip|web-?dl|hdrip|dvdrip|hdtv|x264|x265|h\.?264|h\.?265|hevc|hdr10?|10bit|remux|amzn|nf|yify|yts|rarbg|extended|unrated|repack|proper|dual|multi|imax)\b""")
    private val EP1 = Regex("""(?i)\bS(\d{1,2})\s?E(\d{1,3})\b""")
    private val EP2 = Regex("""(?i)\b(\d{1,2})x(\d{2,3})\b""")
    private val EP3 = Regex("""\s-\s(\d{2,3})(?:v\d)?(?:\s|$|\[)""")
    private val YEAR = Regex("""\b(19\d{2}|20\d{2})\b""")

    private fun clean(s: String): String = s.replace(Regex("""\[[^\]]*]"""), " ").replace(Regex("""\([^)]*\)"""), " ")
        .replace(Regex("""[._]+"""), " ").replace(Regex("""\s+"""), " ").trim(' ', '-', '–', '(', '[', ',')

    private fun parse(f: File): Parsed {
        val raw = f.nameWithoutExtension
        val base = raw.replace(Regex("""[._]+"""), " ").trim()
        val parent = f.parentFile?.name.orEmpty()
        fun parentShow(): String = clean(parent.replace(Regex("""(?i)\b(season|series|saison)\s*\d+\b|\bS\d{1,2}\b"""), " ")).ifBlank { clean(f.parentFile?.parentFile?.name.orEmpty()) }
        val ep = EP1.find(base) ?: EP2.find(base)
        if (ep != null) {
            val head = clean(base.substring(0, ep.range.first))
            val title = head.ifBlank { parentShow() }
            return Parsed(title.replace(YEAR, " ").replace(Regex("""\s+"""), " ").trim().ifBlank { title }, YEAR.find(head)?.value?.toIntOrNull(), ep.groupValues[1].toInt(), ep.groupValues[2].toInt())
        }
        EP3.find(base)?.let { m ->
            val title = clean(base.substring(0, m.range.first)).ifBlank { parentShow() }
            return Parsed(title, null, 1, m.groupValues[1].toInt())
        }
        val years = YEAR.findAll(base).filter { it.range.first > 0 }.toList()
        val y = years.lastOrNull()
        var title = when {
            y != null -> clean(base.substring(0, y.range.first))
            else -> clean(TAGS.find(base)?.let { base.substring(0, it.range.first) } ?: base)
        }
        var year = y?.value?.toIntOrNull()
        val generic = title.length < 3 || title.lowercase() in setOf("movie", "video", "film", "main", "full movie")
        if (generic || (y == null && YEAR.containsMatchIn(parent))) {
            val pm = YEAR.find(parent)
            val pt = clean(if (pm != null) parent.substring(0, pm.range.first) else (TAGS.find(parent)?.let { parent.substring(0, it.range.first) } ?: parent))
            if (pt.isNotBlank() && (generic || y == null)) { title = pt; year = pm?.value?.toIntOrNull() ?: year }
        }
        return Parsed(title.ifBlank { clean(base) }, year, null, null)
    }

    private fun squash(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ---------------------------------------------------------------- scanning
    fun scan() {
        load()
        if (!scanning.compareAndSet(false, true)) return
        scope.launch {
            try { doScan(); resolveMeta() } catch (t: Throwable) { log.warn("library scan failed: ${Utils.friendly(t)}") } finally { scanning.set(false) }
        }
    }

    private fun doScan() {
        val groups = LinkedHashMap<String, MutableList<Triple<File, Parsed, com.cloudstreampc.media.MediaCache.Entry?>>>()
        val cacheBin = HashMap<String, File>()
        var seen = 0
        for (root in store.folders) {
            val rf = File(root); if (!rf.isDirectory) continue
            rf.walkTopDown().maxDepth(12).onEnter { !it.name.startsWith(".") && !it.name.equals("\$RECYCLE.BIN", true) && !it.name.equals("System Volume Information", true) }.forEach { f ->
                if (seen > 40000 || !f.isFile || f.extension.lowercase() !in VIDEO) return@forEach
                if (f.length() < 25_000_000L && f.name.contains("sample", true)) return@forEach
                seen++
                val p = parse(f)
                val key = (if (p.season != null) "series" else "movie") + "|" + squash(p.title) + (if (p.season == null) "|" + (p.year ?: "") else "")
                groups.getOrPut(key) { mutableListOf() } += Triple(f, p, null)
            }
        }
        // videos the cache has finished saving (Akwam, UHD Movies...) are part of the library too, so other devices and Jellyfin can play them
        val have = groups.values.flatten().map { it.first.name.lowercase() + "|" + it.first.length() }.toHashSet()
        runCatching { MediaCache.completed() }.getOrDefault(emptyList()).forEach { (e, bin) ->
            val vf = File(e.fileName())
            if (vf.extension.lowercase() !in VIDEO || (vf.name.lowercase() + "|" + bin.length()) in have) return@forEach
            val p = parse(vf)
            val key = (if (p.season != null) "series" else "movie") + "|" + squash(p.title) + (if (p.season == null) "|" + (p.year ?: "") else "")
            groups.getOrPut(key) { mutableListOf() } += Triple(bin, p, e)
        }
        val old = store.items.associateBy { it.id }
        val items = groups.map { (key, list) ->
            val id = Utils.sha256(key).take(16)
            val first = list.first().second
            val isSeries = first.season != null
            val files = list.map { (f, p, ce) -> if (ce != null) LFile(Utils.sha256("cache|" + ce.key).take(16), f.absolutePath, f.length(), p.season, p.episode, ce.name) else LFile(Utils.sha256(f.absolutePath).take(16), f.absolutePath, f.length(), p.season, p.episode) }
                .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }, { it.path }))
            val prev = old[id]
            LItem(id, list.map { it.second.title }.maxByOrNull { it.length } ?: first.title, list.firstNotNullOfOrNull { it.second.year }, if (isSeries) "series" else "movie", files,
                prev?.imdb, prev?.poster, prev?.background, prev?.tried ?: false)
        }.sortedBy { it.title.lowercase() }
        store = store.copy(items = items); reindex(); save()
        log.info("library: ${items.size} titles, ${items.sumOf { it.files.size }} files in ${store.folders.size} folder(s)")
    }

    private suspend fun resolveMeta() {
        val todo = store.items.filter { !it.tried && it.imdb == null }
        if (todo.isEmpty()) return
        val sem = Semaphore(3)
        coroutineScope {
            todo.map { it0 -> async {
                sem.withPermit {
                    val hit = runCatching { Meta.search(it0.title) }.getOrNull()
                    val want = squash(it0.title)
                    val objs = hit?.mapNotNull { it as? JsonObject }.orEmpty().filter { (it["type"] as? JsonPrimitive)?.contentOrNull == it0.type }
                    fun s(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
                    val exact = objs.filter { squash(s(it, "name") ?: "") == want }
                    val best = (if (it0.year != null) exact.firstOrNull { o -> s(o, "year")?.toIntOrNull()?.let { kotlin.math.abs(it - it0.year) <= 1 } == true } else null) ?: exact.firstOrNull()
                    val upd = if (best != null) it0.copy(imdb = s(best, "imdb"), poster = s(best, "poster"), background = s(best, "background"), year = it0.year ?: s(best, "year")?.toIntOrNull(), tried = true)
                              else it0.copy(tried = hit != null)
                    synchronized(this@Library) { store = store.copy(items = store.items.map { if (it.id == upd.id) upd else it }) }
                }
            } }.awaitAll()
        }
        save()
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("scanning", scanning.get())
        put("folders", buildJsonArray { folders().forEach { add(it) } })
        put("items", buildJsonArray {
            items().forEach { it0 -> add(buildJsonObject {
                put("id", it0.id); put("title", it0.title); it0.year?.let { y -> put("year", y) }; put("type", it0.type)
                it0.imdb?.let { v -> put("imdb", v) }; it0.poster?.let { v -> put("poster", v) }; it0.background?.let { v -> put("background", v) }
                put("files", buildJsonArray { it0.files.forEach { f -> add(buildJsonObject {
                    put("id", f.id); put("name", f.displayName); if (f.isCache) put("cached", true); put("size", f.size); f.season?.let { v -> put("season", v) }; f.episode?.let { v -> put("episode", v) }
                }) } })
            }) }
        })
    }

    // ---------------------------------------------------------------- folder chooser (used by Add media and the cache folder)
    fun browse(path: String?): JsonObject = buildJsonObject {
        val dirs = ArrayList<Pair<String, String>>()
        var parent: String? = null
        var cur = ""
        if (path.isNullOrBlank()) {
            File.listRoots().forEach { dirs += it.path to it.path }
        } else {
            val f = File(path).absoluteFile
            require(f.isDirectory) { "That folder does not exist" }
            cur = f.path; parent = f.parent ?: ""
            f.listFiles { c -> c.isDirectory && !c.isHidden && !c.name.startsWith(".") && !c.name.startsWith("$") }?.sortedBy { it.name.lowercase() }?.forEach { dirs += it.name to it.path }
        }
        put("path", cur); if (parent != null) put("parent", parent)
        put("dirs", buildJsonArray { dirs.forEach { (n, p) -> add(buildJsonObject { put("name", n); put("path", p) }) } })
        val home = System.getProperty("user.home")
        put("shortcuts", buildJsonArray {
            listOf("Home" to "", "Videos" to "Videos", "Movies" to "Movies", "Downloads" to "Downloads", "Desktop" to "Desktop", "Documents" to "Documents").forEach { (n, sub) ->
                val d = if (sub.isEmpty()) File(home) else File(home, sub)
                if (d.isDirectory) add(buildJsonObject { put("name", n); put("path", d.path) })
            }
        })
    }
}
