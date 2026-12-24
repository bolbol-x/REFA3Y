package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.media.Ffmpeg
import com.cloudstreampc.media.Library
import com.cloudstreampc.media.Transcoder
import com.cloudstreampc.net.Net
import com.cloudstreampc.sources.Embeds
import com.cloudstreampc.sources.Meta
import com.cloudstreampc.sources.Stremio
import kotlinx.coroutines.cancel
import com.cloudstreampc.util.Utils
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import io.ktor.util.pipeline.PipelineInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.ConcurrentHashMap

/**
 * Jellyfin look-alike: the Jellyfin apps (LG webOS, Android TV, Fire TV, Roku, phones...) can connect to REFA3Y as if it
 * were a Jellyfin server. It shows "My Library" (your own files) and REFA3Y's catalogue (movies and shows, streamed
 * through the servers/embeds REFA3Y already knows).
 */
object Jellyfin {
    private val log = LoggerFactory.getLogger("jellyfin")
    const val VERSION = "10.10.7"
    @Volatile var port: Int = 8096
    @Volatile var discoveryOn = false

    val serverId: String by lazy {
        Db.getSetting("jfServerId")?.takeIf { it.length == 32 } ?: Utils.sha256("refa3y-" + System.nanoTime() + Utils.dataDir.absolutePath).take(32).also { Db.setSetting("jfServerId", it) }
    }
    val userId = "a3f0c0de00000000000000000000a3f1"
    fun serverName() = "REFA3Y (" + ServerInfo.activeName + ")"

    // ------------------------------------------------------------------ ids (32 hex GUIDs) <-> internal descriptors
    private val reg = ConcurrentHashMap<String, String>()
    @Volatile private var regDirty = false
    private val regFile get() = File(Utils.dataDir, "jf-ids.json")
    init {
        runCatching { (Utils.json.parseToJsonElement(regFile.readText()) as JsonObject).forEach { (k, v) -> reg[k] = (v as JsonPrimitive).content } }
        Thread({ while (true) { Thread.sleep(4000); if (regDirty) { regDirty = false; runCatching { regFile.writeText(JsonObject(reg.mapValues { JsonPrimitive(it.value) }).toString()) } } } }, "jf-ids").apply { isDaemon = true }.start()
    }
    /** What Jellyfin apps asked for lately (shown in Settings so you can see whether the TV reaches this PC at all). */
    class Req(val at: Long, val from: String, val what: String, val agent: String)
    val recent = java.util.concurrent.ConcurrentLinkedDeque<Req>()
    @Volatile var listenError: String? = null
    private val JF_AREAS = setOf("items", "users", "system", "branding", "quickconnect", "displaypreferences", "sessions", "shows", "genres", "persons", "studios", "artists", "library", "playback", "videos", "audio", "movies", "search", "localization", "syncplay", "plugins", "scheduledtasks", "auth", "notifications", "collections", "playlists", "channels", "livetv", "mediasegments", "trickplay", "userviews", "useritems", "userplayeditems", "userfavoriteitems", "musicgenres", "packages", "repositories", "devices", "environment", "startup", "mediainfo", "liveStreams".lowercase(), "clientlog", "trailers", "years", "sync", "suggestions")
    fun lanAddresses(): List<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>().filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }.map { it.hostAddress + "|" + ni.displayName } }
    }.getOrDefault(emptyList())
    /** The address of this PC on the network the asker is on (the best-guess address can be a VPN or virtual adapter). */
    fun ipToward(remote: java.net.InetAddress): String = runCatching {
        for (ni in java.net.NetworkInterface.getNetworkInterfaces()) for (ia in ni.interfaceAddresses) {
            val a = ia.address as? java.net.Inet4Address ?: continue
            val bits = ia.networkPrefixLength.toInt(); if (remote !is java.net.Inet4Address) continue
            val m = if (bits == 0) 0 else (-1 shl (32 - bits))
            fun v(b: ByteArray) = ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
            if ((v(a.address) and m) == (v(remote.address) and m)) return@runCatching a.hostAddress
        }
        ServerInfo.ip
    }.getOrDefault(ServerInfo.ip)
    fun idOf(desc: String): String { val id = Utils.sha256(desc).take(32); if (reg.put(id, desc) == null) regDirty = true; return id }
    /** "<item>_<server>" is how a version (source) is named; clients may use it wherever they use an item id. */
    fun baseId(raw: String) = raw.lowercase().substringBefore('_').replace("-", "")
    fun descOf(id: String): String? = reg[baseId(id)]

    // ------------------------------------------------------------------ watch state
    private class State(var pos: Long = 0, var run: Long = 0, var played: Boolean = false, var at: Long = 0)
    private val states = ConcurrentHashMap<String, State>()
    private val stateFile get() = File(Utils.dataDir, "jf-state.json")
    @Volatile private var stateDirty = false
    init {
        runCatching { (Utils.json.parseToJsonElement(stateFile.readText()) as JsonObject).forEach { (k, v) -> val a = v as JsonArray; states[k] = State(a[0].jsonPrimitive.long, a[1].jsonPrimitive.long, a[2].jsonPrimitive.boolean, a[3].jsonPrimitive.long) } }
        Thread({ while (true) { Thread.sleep(5000); if (stateDirty) { stateDirty = false; runCatching { stateFile.writeText(JsonObject(states.mapValues { val s = it.value; JsonArray(listOf(JsonPrimitive(s.pos), JsonPrimitive(s.run), JsonPrimitive(s.played), JsonPrimitive(s.at))) }).toString()) } } } }, "jf-state").apply { isDaemon = true }.start()
    }
    private fun saveState(id: String, pos: Long?, run: Long?, played: Boolean?) {
        val s = states.getOrPut(id) { State() }
        if (pos != null) s.pos = pos; if (run != null && run > 0) s.run = run
        if (played != null) { s.played = played; if (played) s.pos = 0 }
        else if (s.run > 0 && s.pos > s.run * 0.92) { s.played = true; s.pos = 0 }
        s.at = System.currentTimeMillis(); stateDirty = true
    }

    // ---- one watch history for REFA3Y and Jellyfin: positions / "watched" are shared through REFA3Y's own database
    private val knownRun = ConcurrentHashMap<String, Long>()
    private val favs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().also { f ->
        runCatching { (Utils.json.parseToJsonElement(File(Utils.dataDir, "jf-fav.json").readText()) as JsonArray).forEach { f += it.jsonPrimitive.content } }
    }
    private fun saveFavs() { runCatching { File(Utils.dataDir, "jf-fav.json").writeText(JsonArray(favs.map { JsonPrimitive(it) }).toString()) } }

    /** The key REFA3Y's player uses for this title or episode (see title.js: `<imdb>|movie` / `<imdb>|S1E2`). */
    private fun refaKey(desc: String): Pair<String, String>? {
        val p = desc.split(':')
        return when (p[0]) {
            "rm" -> p.getOrNull(1)?.let { "title" to "$it|movie" }
            "re" -> if (p.size >= 4) "title" to "${p[1]}|S${p[2]}E${p[3]}" else null
            "lm" -> Library.items().firstOrNull { it.id == p.getOrNull(1) }?.let { li -> li.imdb?.let { "title" to "$it|movie" } ?: li.files.maxByOrNull { it.size }?.let { "library" to it.id } }
            "le" -> Library.items().firstOrNull { li -> li.files.any { it.id == p.getOrNull(1) } }?.let { li ->
                val f = li.files.first { it.id == p[1] }
                if (li.imdb != null) "title" to "${li.imdb}|S${f.season ?: 1}E${f.episode ?: 1}" else "library" to f.id
            }
            else -> null
        }
    }
    private val RE_MOVIE = Regex("^(tt\\d+)\\|movie$"); private val RE_EP = Regex("^(tt\\d+)\\|S(\\d+)E(\\d+)$")
    private fun descFromRefa(data: String): String? = RE_MOVIE.find(data)?.let { "rm:" + it.groupValues[1] } ?: RE_EP.find(data)?.let { "re:${it.groupValues[1]}:${it.groupValues[2]}:${it.groupValues[3]}" }

    /** Where you stopped: whichever of Jellyfin or REFA3Y heard of it last. */
    private fun stateOf(id: String): State? {
        val js = states[id]
        val d = descOf(id) ?: return js
        val r = runCatching { refaKey(d)?.let { k -> Db.epProgress(k.first, k.second) } }.getOrNull() ?: return js
        if (js != null && js.at >= r.at) return js
        return State(if (r.finished) 0 else r.positionMs * 10_000, r.durationMs * 10_000, r.finished, r.at)
    }

    /** After a Jellyfin app reported progress: write it where REFA3Y's own player and "Continue watching" row look. */
    private suspend fun mirrorToRefa(id: String) = runCatching {
        val d = descOf(id) ?: return@runCatching; val k = refaKey(d) ?: return@runCatching; val s = states[id] ?: return@runCatching
        val posMs = s.pos / 10_000; val durMs = s.run / 10_000
        withContext(Dispatchers.IO) { Db.saveEpProgress(k.first, k.second, if (s.played) durMs else posMs, durMs, s.played) }
        val rowKey = Utils.sha256("jf|$id").take(32)
        if (s.played || posMs < 5_000) { withContext(Dispatchers.IO) { Db.deleteProgress(rowKey) }; return@runCatching }
        val it = describe(d, false) ?: return@runCatching
        val tv = it.type == "Episode"; val title = if (tv) (it.seriesName ?: it.name) else it.name
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        val goto = "#/title?q=${enc(title)}&year=${it.year ?: ""}&t=${if (tv) "tv" else "movie"}&imdb=${enc(it.imdb ?: "")}"
        val st = buildJsonObject { put("goto", goto); put("title", title) }.toString()
        val poster = (it.poster ?: it.thumb)?.takeIf { u -> u.startsWith("http") && u.length < 3000 }
        withContext(Dispatchers.IO) { Db.saveProgress(com.cloudstreampc.db.ProgressRow(rowKey, "jellyfin", goto, title, if (tv) it.name else null, poster, id, st, posMs, durMs, System.currentTimeMillis())) }
    }

    // ------------------------------------------------------------------ items
    class JItem(
        val id: String, val desc: String, val type: String, val name: String, val year: Int? = null, val overview: String? = null, val rating: String? = null,
        val genres: List<String> = emptyList(), val runMin: Int? = null, val parent: String? = null, val seriesId: String? = null, val seriesName: String? = null,
        val season: Int? = null, val ep: Int? = null, val released: String? = null, val children: Int? = null, val imdb: String? = null, val poster: String? = null,
        val thumb: String? = null, val cast: List<String> = emptyList(), val director: List<String> = emptyList(), val collection: String? = null, val size: Long? = null
    ) { val isFolder get() = type == "Series" || type == "Season" || type == "CollectionFolder" || type == "BoxSet"; val isVideo get() = type == "Movie" || type == "Episode" }

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun JsonObject.list(k: String) = (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
    private fun minutes(s: String?): Int? {
        s ?: return null
        val h = Regex("(\\d+)\\s*h").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = Regex("(\\d+)\\s*m").find(s)?.groupValues?.get(1)?.toIntOrNull()
        return if (m != null || h > 0) h * 60 + (m ?: 0) else Regex("\\d+").find(s)?.value?.toIntOrNull()
    }

    private val VIEWS = listOf("view:libm" to "My Library · Movies", "view:libs" to "My Library · Shows", "view:refm" to "REFA3Y Movies", "view:refs" to "REFA3Y TV Shows") +
        JfCollections.BRANDS.map { "view:col:${it.first}" to it.second }
    private fun viewItem(desc: String): JItem? = VIEWS.firstOrNull { it.first == desc }?.let {
        // Marvel / DC / Disney / Cartoons mix films and shows, so they are plain folders (no collection type) that hold franchise boxes
        JItem(idOf(desc), desc, "CollectionFolder", it.second, collection = if (desc.startsWith("view:col:")) "" else if (desc.endsWith("m")) "movies" else "tvshows")
    }
    private fun franchiseItem(fr: JfCollections.Fr) = JItem(idOf("cf:${fr.col}:${fr.idx}"), "cf:${fr.col}:${fr.idx}", "BoxSet", fr.name, fr.items.mapNotNull { it.year }.minOrNull(),
        overview = "${fr.items.size} ${if (fr.items.size == 1) "title" else "titles"} · ${JfCollections.name(fr.col)}", children = fr.items.size, poster = fr.items.firstOrNull { it.poster != null }?.poster, parent = idOf("view:col:${fr.col}"))
    private suspend fun franchiseTitles(fr: JfCollections.Fr): List<JItem> = JfCollections.resolveAll(fr.items).distinctBy { it.s("imdb") }.mapNotNull { refFromMeta(it) }
    private fun views(): List<JItem> {
        val lib = Library.items()
        return VIEWS.filter { (d, _) -> !d.startsWith("view:lib") || lib.any { (it.type == "movie") == d.endsWith("m") } }.mapNotNull { viewItem(it.first) }
    }

    private fun libMovie(li: Library.LItem) = JItem(idOf("lm:" + li.id), "lm:" + li.id, "Movie", li.title, li.year, imdb = li.imdb, poster = li.poster, parent = idOf("view:libm"), size = li.files.maxOfOrNull { it.size })
    private fun libSeries(li: Library.LItem) = JItem(idOf("ls:" + li.id), "ls:" + li.id, "Series", li.title, li.year, imdb = li.imdb, poster = li.poster, parent = idOf("view:libs"),
        children = li.files.mapNotNull { it.season ?: 1 }.distinct().size)
    private fun libSeason(li: Library.LItem, s: Int) = JItem(idOf("lsn:${li.id}:$s"), "lsn:${li.id}:$s", "Season", if (s == 0) "Specials" else "Season $s", li.year, imdb = li.imdb, poster = li.poster,
        parent = idOf("ls:" + li.id), seriesId = idOf("ls:" + li.id), seriesName = li.title, season = s, children = li.files.count { (it.season ?: 1) == s })
    private fun libEp(li: Library.LItem, f: Library.LFile, vids: List<JsonObject>): JItem {
        val s = f.season ?: 1; val e = f.episode ?: 1
        val v = vids.firstOrNull { (it["season"] as? JsonPrimitive)?.intOrNull == s && (it["episode"] as? JsonPrimitive)?.intOrNull == e }
        return JItem(idOf("le:" + f.id), "le:" + f.id, "Episode", v?.s("title") ?: "Episode $e", li.year, overview = v?.s("overview"), imdb = li.imdb, parent = idOf("lsn:${li.id}:$s"),
            seriesId = idOf("ls:" + li.id), seriesName = li.title, season = s, ep = e, thumb = v?.s("thumb"), poster = li.poster, released = v?.s("released"), size = f.size)
    }
    private fun refFromMeta(o: JsonObject): JItem? {
        val imdb = o.s("imdb") ?: return null; val tv = o.s("type") == "series"
        val d = (if (tv) "rs:" else "rm:") + imdb
        return JItem(idOf(d), d, if (tv) "Series" else "Movie", o.s("name") ?: return null, (o["year"] as? JsonPrimitive)?.intOrNull, o.s("description"), o.s("rating"), o.list("genres"), minutes(o.s("runtime")),
            parent = idOf(if (tv) "view:refs" else "view:refm"), imdb = imdb, released = o.s("released"), cast = o.list("cast"), director = o.list("director"))
    }
    private fun videosOf(m: JsonObject?) = (m?.get("videos") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    private fun seasonsOf(vids: List<JsonObject>) = vids.mapNotNull { (it["season"] as? JsonPrimitive)?.intOrNull }.distinct().sorted()

    /** One item by internal descriptor. [detail] adds the Cinemeta description, cast and so on (one network call, cached). */
    private suspend fun describe(desc: String, detail: Boolean): JItem? {
        val p = desc.split(':')
        when (p[0]) {
            "view" -> return viewItem(desc)
            "cf" -> return JfCollections.franchise(p[1], p.getOrNull(2)?.toIntOrNull() ?: -1)?.let { franchiseItem(it) }
            "lm", "ls" -> {
                val li = Library.items().firstOrNull { it.id == p[1] } ?: return null
                val base = if (p[0] == "lm") libMovie(li) else libSeries(li)
                if (!detail || li.imdb == null) return base
                val m = Meta.meta(if (p[0] == "lm") "movie" else "series", li.imdb) ?: return base
                return refFromMeta(m)?.let { JItem(base.id, base.desc, base.type, base.name, base.year ?: it.year, it.overview, it.rating, it.genres, it.runMin, base.parent, null, null, null, null, it.released, base.children, li.imdb, li.poster, null, it.cast, it.director, size = base.size) } ?: base
            }
            "lsn" -> { val li = Library.items().firstOrNull { it.id == p[1] } ?: return null; return libSeason(li, p[2].toIntOrNull() ?: 1) }
            "le" -> {
                val li = Library.items().firstOrNull { l -> l.files.any { it.id == p[1] } } ?: return null
                val f = li.files.first { it.id == p[1] }
                return libEp(li, f, if (li.imdb != null) videosOf(Meta.meta("series", li.imdb)) else emptyList())
            }
            "rm", "rs" -> {
                val m = Meta.meta(if (p[0] == "rm") "movie" else "series", p[1]) ?: return null
                val it = refFromMeta(m) ?: return null
                return if (p[0] == "rs") JItem(it.id, it.desc, it.type, it.name, it.year, it.overview, it.rating, it.genres, it.runMin, it.parent, imdb = it.imdb, released = it.released, cast = it.cast, director = it.director, children = seasonsOf(videosOf(m)).size) else it
            }
            "rsn" -> {
                val m = Meta.meta("series", p[1]); val sr = refFromMeta(m ?: return null) ?: return null; val s = p[2].toIntOrNull() ?: 1
                return JItem(idOf(desc), desc, "Season", if (s == 0) "Specials" else "Season $s", sr.year, imdb = sr.imdb, parent = sr.id, seriesId = sr.id, seriesName = sr.name, season = s, children = videosOf(m).count { (it["season"] as? JsonPrimitive)?.intOrNull == s })
            }
            "re" -> {
                val m = Meta.meta("series", p[1]); val sr = refFromMeta(m ?: return null) ?: return null; val s = p[2].toIntOrNull() ?: 1; val e = p[3].toIntOrNull() ?: 1
                val v = videosOf(m).firstOrNull { (it["season"] as? JsonPrimitive)?.intOrNull == s && (it["episode"] as? JsonPrimitive)?.intOrNull == e }
                return JItem(idOf(desc), desc, "Episode", v?.s("title") ?: "Episode $e", sr.year, v?.s("overview"), imdb = sr.imdb, parent = idOf("rsn:${p[1]}:$s"), seriesId = sr.id, seriesName = sr.name, season = s, ep = e,
                    thumb = v?.s("thumb"), released = v?.s("released"), runMin = null)
            }
        }
        return null
    }

    private fun ticks(min: Int?) = (min ?: 0) * 60L * 10_000_000L
    private fun userData(id: String, folder: Boolean = false) = buildJsonObject {
        val s = stateOf(id)
        put("PlaybackPositionTicks", s?.pos ?: 0L); put("PlayCount", if (s?.played == true) 1 else 0); put("IsFavorite", id in favs); put("Played", s?.played == true); put("Key", id)
        put("ItemId", id)
        if (folder) put("UnplayedItemCount", 0)
    }
    private fun mediaStreams(subs: List<JfSubs.Sub> = emptyList(), itemId: String = "", msId: String = ""): JsonArray = JsonArray(listOf(
        buildJsonObject { put("Index", 0); put("Type", "Video"); put("Codec", "h264"); put("IsDefault", true); put("Width", 1920); put("Height", 1080); put("DisplayTitle", "1080p H264"); put("IsExternal", false); put("IsInterlaced", false); put("AspectRatio", "16:9"); put("Profile", "High"); put("Level", 41); put("BitDepth", 8) },
        buildJsonObject { put("Index", 1); put("Type", "Audio"); put("Codec", "aac"); put("IsDefault", true); put("Language", "eng"); put("Channels", 2); put("DisplayTitle", "AAC stereo"); put("IsExternal", false) }) + subs.mapIndexed { n, sb -> buildJsonObject {
        put("Index", 2 + n); put("Type", "Subtitle"); put("Codec", "webvtt"); put("Language", JfSubs.iso3(sb.lang)); put("Title", sb.label); put("DisplayTitle", sb.label)
        put("IsDefault", false); put("IsForced", false); put("IsExternal", true); put("IsTextSubtitleStream", true); put("SupportsExternalStream", true)
        put("DeliveryMethod", "External"); put("DeliveryUrl", "/Videos/$itemId/$msId/Subtitles/${2 + n}/0/Stream.vtt?api_key=${token()}")
    } })
    private fun mediaSource(i: JItem, direct: Boolean = false, container: String = "mp4", transcodeUrl: String? = null, run: Long? = null, msId: String = i.id, msName: String = i.name, subs: List<JfSubs.Sub> = emptyList()) = buildJsonObject {
        put("Id", msId); put("Path", "/Videos/${i.id}/stream"); put("Name", msName); put("Protocol", "Http"); put("Type", "Default"); put("Container", container); put("IsRemote", false)
        put("RunTimeTicks", run ?: ticks(i.runMin)); i.size?.let { put("Size", it) }
        put("SupportsDirectPlay", direct); put("SupportsDirectStream", direct); put("SupportsTranscoding", !direct)
        put("SupportsProbing", false); put("VideoType", "VideoFile"); put("ReadAtNativeFramerate", false); put("IgnoreDeadlines", false)
        put("RequiresOpening", false); put("RequiresClosing", false); put("RequiresLooping", false)
        put("MediaStreams", mediaStreams(subs, i.id, msId)); put("MediaAttachments", JsonArray(emptyList())); put("Formats", JsonArray(emptyList()))
        put("RequiredHttpHeaders", JsonObject(emptyMap())); put("DefaultAudioStreamIndex", 1)
        if (transcodeUrl != null) { put("TranscodingUrl", transcodeUrl); put("TranscodingSubProtocol", "hls"); put("TranscodingContainer", "ts") }
    }

    private fun dto(i: JItem, detail: Boolean = false, srcs: List<JfSources.Src>? = null, subs: List<JfSubs.Sub> = emptyList()): JsonObject = buildJsonObject {
        put("Name", i.name); put("ServerId", serverId); put("Id", i.id); put("Type", i.type); put("IsFolder", i.isFolder)
        put("CanDelete", false); put("CanDownload", false); put("LocationType", "FileSystem")
        put("SortName", i.name.lowercase()); put("ForcedSortName", i.name.lowercase())
        i.year?.let { put("ProductionYear", it) }
        i.overview?.let { put("Overview", it) }
        i.rating?.toDoubleOrNull()?.let { put("CommunityRating", it) }
        put("Genres", JsonArray(i.genres.map { JsonPrimitive(it) }))
        put("GenreItems", JsonArray(i.genres.map { g -> buildJsonObject { put("Name", g); put("Id", Utils.sha256("genre:" + g).take(32)) } }))
        put("Taglines", JsonArray(emptyList())); put("RemoteTrailers", JsonArray(emptyList())); put("ProviderIds", buildJsonObject { i.imdb?.let { put("Imdb", it) } })
        i.runMin?.let { put("RunTimeTicks", ticks(it)) }
        i.released?.takeIf { it.length >= 10 }?.let { put("PremiereDate", it.take(10) + "T00:00:00.0000000Z") }
        i.parent?.let { put("ParentId", it) }
        i.children?.let { put("ChildCount", it) }
        if (i.type == "CollectionFolder") { if (i.collection != "") put("CollectionType", i.collection ?: "movies"); put("PrimaryImageAspectRatio", 1.7778) }
        else put("PrimaryImageAspectRatio", if (i.type == "Episode") 1.7778 else 0.6667)
        put("ImageTags", buildJsonObject { put("Primary", "p"); if (i.type == "Series" || i.type == "Movie") put("Logo", "l"); if (i.type == "Episode" && i.thumb != null) put("Thumb", "t") })
        put("BackdropImageTags", if (i.type == "Movie" || i.type == "Series" || i.type == "CollectionFolder") JsonArray(listOf(JsonPrimitive("b"))) else JsonArray(emptyList()))
        put("ImageBlurHashes", JsonObject(emptyMap()))
        put("UserData", userData(i.id, i.isFolder))
        if (i.isVideo) { put("MediaType", "Video"); put("VideoType", "VideoFile"); put("Container", "mp4"); put("HasSubtitles", false); put("IsHD", true) }
        if (i.type == "Episode") {
            i.seriesName?.let { put("SeriesName", it) }; i.seriesId?.let { put("SeriesId", it); put("SeriesPrimaryImageTag", "p") }
            i.season?.let { put("ParentIndexNumber", it) }; i.ep?.let { put("IndexNumber", it) }
            i.parent?.let { put("SeasonId", it) }
        }
        if (i.type == "Season") { i.season?.let { put("IndexNumber", it) }; i.seriesName?.let { put("SeriesName", it) }; i.seriesId?.let { put("SeriesId", it) }; put("SeriesPrimaryImageTag", "p") }
        if (i.type == "Series") { put("Status", "Continuing"); put("RecursiveItemCount", i.children ?: 0) }
        if (detail || i.isVideo) {
            if (i.isVideo) put("MediaSources", JsonArray(if (srcs != null && srcs.size > 1) srcs.map { mediaSource(i, msId = if (it.key == JfSources.AUTO) i.id else i.id + "_" + it.key, msName = it.label, subs = subs) } else listOf(mediaSource(i, subs = subs))))
            if (i.isVideo) put("MediaStreams", mediaStreams())
            put("People", JsonArray(i.director.map { n -> buildJsonObject { put("Name", n); put("Id", Utils.sha256("p:$n").take(32)); put("Type", "Director") } } +
                i.cast.map { n -> buildJsonObject { put("Name", n); put("Id", Utils.sha256("p:$n").take(32)); put("Role", ""); put("Type", "Actor") } }))
            put("Studios", JsonArray(emptyList())); put("Chapters", JsonArray(emptyList()))
        }
    }

    private fun list(items: List<JsonObject>, start: Int = 0, total: Int = items.size) = buildJsonObject { put("Items", JsonArray(items)); put("TotalRecordCount", total); put("StartIndex", start) }

    // ------------------------------------------------------------------ listing
    private fun ApplicationCall.q(name: String): String? = request.queryParameters.entries().firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()?.takeIf { it.isNotEmpty() }

    /** "Next up": the episode after the last one you finished (works for your library and for catalogue shows). */
    private suspend fun nextUp(limit: Int): List<JItem> {
        val recent = states.entries.filter { it.value.played || it.value.pos > 0 }.sortedByDescending { it.value.at }.map { it.key }.take(30)
        val out = LinkedHashMap<String, JItem>()
        for (id in recent) {
            if (out.size >= limit) break
            val d = descOf(id) ?: continue
            if (!(d.startsWith("le:") || d.startsWith("re:"))) continue
            val sd = describe(d, false)?.seriesId?.let { descOf(it) } ?: continue
            if (sd in out) continue
            val eps = runCatching { children(sd, 0, 200, null).first.flatMap { children(it.desc, 0, 500, null).first } }.getOrNull().orEmpty().filter { it.type == "Episode" }
            val idx = eps.indexOfFirst { it.id == id }
            if (idx < 0 || stateOf(id)?.played != true) continue
            eps.drop(idx + 1).firstOrNull { stateOf(it.id)?.played != true }?.let { out[sd] = it }
        }
        return out.values.toList()
    }

    private suspend fun children(desc: String, startIndex: Int, limit: Int, genre: String?): Pair<List<JItem>, Int> {
        val p = desc.split(':')
        when (p[0]) {
            "view" -> {
                val lib = Library.items()
                when (p[1]) {
                    "col" -> { val l = JfCollections.franchises(p[2]); return l.drop(startIndex).take(limit).map { franchiseItem(it) } to l.size }
                    "libm" -> { val l = lib.filter { it.type == "movie" }.sortedBy { it.title.lowercase() }; return l.drop(startIndex).take(limit).map { libMovie(it) } to l.size }
                    "libs" -> { val l = lib.filter { it.type != "movie" }.sortedBy { it.title.lowercase() }; return l.drop(startIndex).take(limit).map { libSeries(it) } to l.size }
                    else -> {
                        val tv = p[1] == "refs"; val page = startIndex / 100
                        val metas = Meta.catalog(if (tv) "series" else "movie", page * 100, genre)
                        val out = metas.drop(startIndex % 100).take(limit).mapNotNull { refFromMeta(it) }
                        return out to minOf(500, page * 100 + metas.size + (if (metas.size >= 100) 100 else 0))
                    }
                }
            }
            "cf" -> { val fr = JfCollections.franchise(p[1], p[2].toIntOrNull() ?: -1) ?: return emptyList<JItem>() to 0; val l = franchiseTitles(fr); return l.drop(startIndex).take(limit) to l.size }
            "ls" -> { val li = Library.items().firstOrNull { it.id == p[1] } ?: return emptyList<JItem>() to 0; val ss = li.files.map { it.season ?: 1 }.distinct().sorted(); return ss.map { libSeason(li, it) } to ss.size }
            "lsn" -> {
                val li = Library.items().firstOrNull { it.id == p[1] } ?: return emptyList<JItem>() to 0; val s = p[2].toIntOrNull() ?: 1
                val vids = if (li.imdb != null) videosOf(Meta.meta("series", li.imdb)) else emptyList()
                val fs = li.files.filter { (it.season ?: 1) == s }.sortedBy { it.episode ?: 0 }
                return fs.map { libEp(li, it, vids) } to fs.size
            }
            "rs" -> {
                val m = Meta.meta("series", p[1]) ?: return emptyList<JItem>() to 0
                val ss = seasonsOf(videosOf(m)).ifEmpty { listOf(1) }
                return ss.mapNotNull { describe("rsn:${p[1]}:$it", false) } to ss.size
            }
            "rsn" -> {
                val m = Meta.meta("series", p[1]) ?: return emptyList<JItem>() to 0; val s = p[2].toIntOrNull() ?: 1
                val eps = videosOf(m).filter { (it["season"] as? JsonPrimitive)?.intOrNull == s }.sortedBy { (it["episode"] as? JsonPrimitive)?.intOrNull ?: 0 }
                return eps.mapNotNull { describe("re:${p[1]}:$s:${(it["episode"] as JsonPrimitive).int}", false) } to eps.size
            }
        }
        return emptyList<JItem>() to 0
    }

    private suspend fun search(term: String, types: List<String>): List<JItem> {
        val t = term.lowercase()
        val out = ArrayList<JItem>()
        for (li in Library.items()) if (li.title.lowercase().contains(t)) out += if (li.type == "movie") libMovie(li) else libSeries(li)
        for (e in Meta.search(term)) refFromMeta(e as? JsonObject ?: continue)?.let { out += it }
        return out.filter { types.isEmpty() || it.type in types }
    }

    private fun resumeItems(): List<String> {
        val ours = states.entries.map { it.key to it.value.at }
        val refa = runCatching { Db.progressList(40) }.getOrDefault(emptyList()).filter { it.ext == "title" && it.positionMs > 0 }
            .mapNotNull { r -> descFromRefa(r.data)?.let { idOf(it) to r.updatedAt } }
        return (ours + refa).sortedByDescending { it.second }.map { it.first }.distinct().filter { id -> stateOf(id)?.let { it.pos > 0 && !it.played } == true }
    }

    // ------------------------------------------------------------------ finding the real stream for a title
    class Resolved(val kind: String, val url: String, val file: File?, val name: String, val at: Long = System.currentTimeMillis(), val subs: List<JfSubs.Sub> = emptyList(), val orig: String = "")
    private val resolved = ConcurrentHashMap<String, Resolved>()
    private val inflight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Resolved?>>()
    @Volatile private var lastGood: String? = null
    private val ORDER = listOf("buzz", "2embed", "vidsrcsh", "vidsrcto", "multiembed", "autoembed", "vidlink")   // VidLink never answered a headless browser in the tests: last

    private fun libFile(f: Library.LFile) = Resolved("file", "http://127.0.0.1:${ServerInfo.port}/api/library/file?id=${f.id}", File(f.path), f.displayName)

    /** My Library first (if you own it), then the servers/embeds. */
    /** Title, year and kind of a catalogue item (for searching the extensions). */
    private suspend fun titleOf(desc: String): Triple<String, Int?, Boolean>? {
        val p = desc.split(':'); val tv = p[0] == "re"; val imdb = p.getOrNull(1) ?: return null
        val m = Meta.meta(if (tv) "series" else "movie", imdb) ?: return null
        val name = (m["name"] as? JsonPrimitive)?.contentOrNull ?: return null
        return Triple(name, (m["year"] as? JsonPrimitive)?.intOrNull, tv)
    }
    /** Subtitles of a movie/episode: the same OpenSubtitles search as the REFA3Y player. Starts in the background; waits only [waitMs]. */
    private suspend fun subsFor(desc: String, waitMs: Long = 4_000): List<JfSubs.Sub> {
        if (!(desc.startsWith("rm:") || desc.startsWith("re:"))) return emptyList()
        val (name, year, _) = titleOf(desc) ?: return emptyList()
        return JfSubs.list(desc, name, year, waitMs)
    }
    /** Subtitle list for one version (files the chosen source brought + OpenSubtitles). Index order is the same everywhere. */
    private suspend fun subtitleList(desc: String, key: String): List<JfSubs.Sub> {
        val own = if (key == JfSources.AUTO) resolved[desc]?.subs.orEmpty() else resolved["$desc|$key"]?.subs.orEmpty()
        return own + subsFor(desc, 1_000)
    }
    private val srcJobs = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<JfSources.Src>>>()
    /** The version list for the details page: waits only a moment. The probe keeps running in the background and the next
     *  request (or the version picker) gets the full list - a slow details page makes TV apps time out. */
    private suspend fun sourcesQuick(desc: String, item: JItem, budgetMs: Long): List<JfSources.Src>? {
        val job = srcJobs[desc] ?: kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async { runCatching { sourcesFor(desc, item) }.getOrDefault(emptyList()) }.also { j ->
            srcJobs[desc] = j; j.invokeOnCompletion { srcJobs.remove(desc) } }
        return kotlinx.coroutines.withTimeoutOrNull(budgetMs) { job.await() }
    }
    private suspend fun sourcesFor(desc: String, item: JItem): List<JfSources.Src> {
        val (name, year, tv) = titleOf(desc) ?: return emptyList()
        return JfSources.list(name, year, tv, desc.split(':')[1])
    }
    /** A MediaSourceId is "<itemId>_<serverKey>" (or just the item id = automatic). */
    /** The server key from a MediaSourceId ("<item>_<key>") or from an id that is itself a version id; Auto otherwise. */
    private fun sourceKey(rawItemId: String, msId: String?): String {
        val base = baseId(rawItemId)
        for (cand in listOf(msId.orEmpty(), rawItemId)) {
            val raw = cand.lowercase(); val us = raw.indexOf('_')
            if (us < 0) continue
            val key = raw.substring(us + 1)
            if (raw.substring(0, us).replace("-", "") == base && key.isNotEmpty()) return key
        }
        return JfSources.AUTO
    }

    private suspend fun resolveStream(desc: String, key: String = JfSources.AUTO): Resolved? {
        if (key != JfSources.AUTO) return resolveVia(desc, key)
        resolved[desc]?.let { if (System.currentTimeMillis() - it.at < 15 * 60_000) return it }
        val p = desc.split(':')
        when (p[0]) {
            "lm" -> Library.items().firstOrNull { it.id == p[1] }?.files?.maxByOrNull { it.size }?.let { return libFile(it).also { r -> resolved[desc] = r } }
            "le" -> Library.items().firstNotNullOfOrNull { l -> l.files.firstOrNull { it.id == p[1] } }?.let { return libFile(it).also { r -> resolved[desc] = r } }
        }
        val tv = p[0] == "re"
        val imdb = p.getOrNull(1) ?: return null
        val s = if (tv) p[2].toIntOrNull() ?: 1 else 1; val e = if (tv) p[3].toIntOrNull() ?: 1 else 1
        Library.items().firstOrNull { it.imdb == imdb && (it.type == "movie") != tv }?.let { li ->
            val f = if (tv) li.files.firstOrNull { (it.season ?: 1) == s && it.episode == e } else li.files.maxByOrNull { it.size }
            if (f != null) return libFile(f).also { resolved[desc] = it }
        }
        // many players asking for one title at the same time share one search; embeds, extensions and addons are tried AT THE SAME TIME
        val job = inflight.getOrPut(desc) { kotlinx.coroutines.CoroutineScope(Dispatchers.IO).let { sc -> sc.async<Resolved?> {
            try { raceAuto(desc, tv, imdb, s, e)?.also { resolved[desc] = it } } finally { inflight.remove(desc) } } } }
        return job.await()
    }

    // ------------------------------------------------------------------ finding a stream fast and checking it before it is handed out
    /** Links that failed while playing: skipped for a while. */
    private val badUrls = ConcurrentHashMap<String, Long>()

    /** True when the link really delivers video: a playlist that starts with #EXTM3U, or bytes that are not a web page / JSON error. */
    private suspend fun verify(r: Resolved): Boolean = withContext(Dispatchers.IO) {
        if (r.kind == "file") return@withContext true
        if (r.url.isBlank()) return@withContext false
        badUrls[r.url]?.let { if (System.currentTimeMillis() - it < 20 * 60_000) return@withContext false }
        val t0 = System.currentTimeMillis()
        val ok = runCatching {
            val c = java.net.URL(r.url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 9_000
            if (r.kind != "hls") c.setRequestProperty("Range", "bytes=0-2047")
            try {
                val code = c.responseCode; val ct = c.contentType.orEmpty().lowercase()
                if (code !in 200..299) false
                else if (r.kind == "hls") c.inputStream.readNBytes(4096).toString(Charsets.ISO_8859_1).contains("#EXTM3U")
                else !ct.contains("text/html") && !ct.contains("json") && c.inputStream.readNBytes(256).size >= 16
            } finally { c.disconnect() }
        }.getOrDefault(false)
        log.info("jellyfin: check ${if (ok) "OK" else "FAILED"} (${r.name}, ${r.kind}) in ${System.currentTimeMillis() - t0} ms")
        ok
    }

    /** Runs all [tasks] at once and returns the first non-null answer; the others are cancelled. */
    private suspend fun <T : Any> firstOf(tasks: List<suspend () -> T?>): T? {
        if (tasks.isEmpty()) return null
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        val ch = kotlinx.coroutines.channels.Channel<T?>(tasks.size)
        try {
            tasks.forEach { t -> scope.launch { ch.send(try { t() } catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (_: Throwable) { null }) } }
            repeat(tasks.size) { ch.receive()?.let { return it } }
            return null
        } finally { scope.cancel() }
    }

    private suspend fun raceAuto(desc: String, tv: Boolean, imdb: String, s: Int, e: Int): Resolved? {
        val t0 = System.currentTimeMillis()
        val r = kotlinx.coroutines.withTimeoutOrNull(75_000) {
            firstOf(listOf<suspend () -> Resolved?>(
                // the hidden browser starts 0.7 s later (it is already running): when an extension has the title within that time, it never has to be used
                { kotlinx.coroutines.delay(700); viaEmbeds(desc, tv, imdb, s, e) },
                { viaExtensions(desc, tv, s, e) },
                { viaAddons(tv, imdb, s, e) }))
        }
        log.info("jellyfin: $desc " + (if (r != null) "-> ${r.name} (${r.kind}) in ${(System.currentTimeMillis() - t0) / 1000.0} s" else "-> no working stream after ${(System.currentTimeMillis() - t0) / 1000} s"))
        return r
    }

    /** Extensions that have the title: every hit is tried as soon as the search finds it (no waiting for the slowest extension). */
    private suspend fun viaExtensions(desc: String, tv: Boolean, s: Int, e: Int): Resolved? {
        val ti = titleOf(desc) ?: return null
        val probe = JfSources.startProbe(ti.first, ti.second, ti.third)
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        val ch = kotlinx.coroutines.channels.Channel<Resolved?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val seen = HashSet<String>(); var started = 0; var got = 0
        try {
            while (true) {
                val finished = probe.done.isCompleted
                for (h in probe.hits.toList()) if (seen.add(h.ext)) {
                    started++
                    scope.launch { ch.send(runCatching { JfSources.viaExtension(h, tv, s, e) { l -> verify(wrapResolved(l, h.label)) }?.let { wrapResolved(it, h.label) } }.getOrNull()) }
                }
                while (true) { val rr = ch.tryReceive(); if (!rr.isSuccess) break; got++; rr.getOrNull()?.let { return it } }
                if (finished && got >= started) return null
                kotlinx.coroutines.delay(150)
            }
        } finally { scope.cancel() }
    }

    private suspend fun viaAddons(tv: Boolean, imdb: String, s: Int, e: Int): Resolved? {
        val addons = runCatching { Stremio.list() }.getOrDefault(emptyList()).filter { it.enabled }
        return firstOf(addons.map { a -> suspend { JfSources.viaAddon(JfSources.safe(a.id), tv, imdb, s, e)?.let { l -> wrapResolved(l, "Stremio").takeIf { verify(it) } } } })
    }

    private fun wrapResolved(l: com.cloudstreampc.model.RawLink, label: String): Resolved {
        val w = Proxy.wrap(l, false)
        return Resolved(if (l.hls || w.type == "hls") "hls" else "mp4", "http://127.0.0.1:${ServerInfo.port}${w.url}", null, label, subs = JfSubs.ownSubs(JfSources.subsOf(l.url)), orig = l.url)
    }

    /** One specific server chosen in the Version picker. */
    private suspend fun resolveVia(desc: String, key: String): Resolved? {
        val ck = "$desc|$key"
        resolved[ck]?.let { if (System.currentTimeMillis() - it.at < 15 * 60_000) return it }
        val p = desc.split(':'); val tv = p[0] == "re"; val imdb = p.getOrNull(1) ?: return null
        val s = if (tv) p[2].toIntOrNull() ?: 1 else 1; val e = if (tv) p[3].toIntOrNull() ?: 1 else 1
        val job = inflight.getOrPut(ck) { kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async<Resolved?> {
            try {
                val t0 = System.currentTimeMillis()
                val r: Resolved? = when {
                    key.startsWith("e-") -> viaEmbeds(ck, tv, imdb, s, e, key.removePrefix("e-"))
                    key.startsWith("a-") -> JfSources.viaAddon(key.removePrefix("a-"), tv, imdb, s, e)?.let { l -> wrapResolved(l, "Stremio") }
                    key.startsWith("x-") -> {
                        val ti = titleOf(desc)
                        val hit = ti?.let { t -> JfSources.hits(t.first, t.second, t.third).firstOrNull { JfSources.safe(it.ext).equals(key.removePrefix("x-"), true) } }
                        if (hit == null) log.info("jellyfin: no '${key}' hit for $desc (title=${ti?.first})")
                        hit?.let { h -> JfSources.viaExtension(h, tv, s, e)?.let { l -> wrapResolved(l, h.label) } }
                    }
                    else -> null
                }
                if (r == null) log.info("jellyfin: $desc via $key found nothing")
                if (r != null) { resolved[ck] = r; log.info("jellyfin: $desc via $key (${r.kind}) in ${(System.currentTimeMillis() - t0) / 1000} s") }
                r
            } finally { inflight.remove(ck) }
        } }
        return job.await()
    }

    /** Start finding the stream as soon as a title's page is opened, so Play is instant (finding it can take 10-60 s). */
    private val nextPrefetched: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
    private val prefetchGate = java.util.concurrent.Semaphore(2)
    private fun prefetch(desc: String) {
        if (!Admin.flag("prefetch", true)) return
        if (desc.startsWith("rm:") || desc.startsWith("re:") || desc.startsWith("lm:") || desc.startsWith("le:")) {
            val fresh = resolved[desc]?.let { System.currentTimeMillis() - it.at < 15 * 60_000 } == true
            if (!fresh && !inflight.containsKey(desc) && prefetchGate.tryAcquire()) kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { try { runCatching { resolveStream(desc) } } finally { prefetchGate.release() } }
        }
    }
    private suspend fun viaEmbeds(desc: String, tv: Boolean, imdb: String, s: Int, e: Int, only: String? = null): Resolved? {
        val tmdb = Meta.meta(if (tv) "series" else "movie", imdb)?.s("tmdb").orEmpty()
        val data = listOf(if (tv) "tv" else "movie", imdb, tmdb, s, e).joinToString("|")
        val t0 = System.currentTimeMillis()
        if (only == null) {   // automatic: the best servers are asked at the same time, ranked by how well they worked lately; the first stream that answers wins
            val won = try { kotlinx.coroutines.runInterruptible(Dispatchers.IO) { Embeds.race(data, budgetMs = 110_000) } }
                catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (_: Throwable) { null }
            val l = won?.links?.firstOrNull() ?: return null
            val wrapped = Proxy.wrap(l, false)
            val r = Resolved(if (l.hls) "hls" else "mp4", "http://127.0.0.1:${ServerInfo.port}${wrapped.url}", null, Embeds.nameOf(won.id), orig = l.url)
            log.info("jellyfin: $desc via ${r.name} (${r.kind}) in ${(System.currentTimeMillis() - t0) / 1000} s")
            return r
        }
        val order = (if (only != null) listOf(only) else (listOfNotNull(lastGood) + ORDER.filter { it != lastGood })).filter { id -> val def = Embeds.ALL.firstOrNull { it.id == id }; def != null && Admin.embedEnabled(id) && !(def.need == "tmdb" && tmdb.isBlank()) }
        suspend fun attempt(id: String): Pair<String, com.cloudstreampc.model.RawLink>? {
            val l = runCatching { kotlinx.coroutines.runInterruptible(Dispatchers.IO) { Embeds.resolve(id, data) } }.onFailure { log.info("$id: ${it.message}") }.getOrNull()?.firstOrNull() ?: return null
            if (only == null) {   // automatic: a link that does not answer is skipped, the next server is tried (a server picked by hand is used as is)
                val w = Proxy.wrap(l, false)
                if (!verify(Resolved(if (l.hls) "hls" else "mp4", "http://127.0.0.1:${ServerInfo.port}${w.url}", null, id))) return null
            }
            return id to l
        }
        // the two most likely servers are tried at the same time (the first good answer wins), the rest one after another:
        // TV apps give up after ~30 s, so waiting for one slow server after another is too slow
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
        var found: Pair<String, com.cloudstreampc.model.RawLink>? = null
        val pending = order.take(2).map { id -> scope.async { attempt(id) } }.toMutableList()
        try {   // when this whole search is cancelled (another source won) the hidden-browser runs must stop too, or they pile up
            while (pending.isNotEmpty() && found == null) {
                val done = kotlinx.coroutines.selects.select<kotlinx.coroutines.Deferred<Pair<String, com.cloudstreampc.model.RawLink>?>> { pending.forEach { j -> j.onAwait { j } } }
                pending.remove(done); found = done.await()
            }
        } finally { pending.forEach { it.cancel() }; scope.cancel() }
        if (found == null) for (id in order.drop(2)) {
            if (System.currentTimeMillis() - t0 > 130_000) break
            found = attempt(id); if (found != null) break
        }
        found?.let { (id, l) ->
            val def = Embeds.ALL.first { it.id == id }
            val wrapped = Proxy.wrap(l, false)
            if (only == null) lastGood = id
            val r = Resolved(if (l.hls) "hls" else "mp4", "http://127.0.0.1:${ServerInfo.port}${wrapped.url}", null, def.name, orig = l.url)
            log.info("jellyfin: $desc via ${def.name} (${r.kind}) in ${(System.currentTimeMillis() - t0) / 1000} s")
            return r
        }
        return null
    }

    /** Token handed to the Jellyfin app; with a PIN set it is derived from the PIN and also opens the video segment URLs. */
    fun token(): String { val h = Db.getSetting("pin")?.takeIf { it.isNotBlank() }; return if (h == null) "refa3y" else Utils.sha256("jf|$h").take(32) }
    fun tokenOk(t: String?): Boolean = Db.getSetting("pin").isNullOrBlank() || t == token()

    private fun ApplicationCall.tokenGiven(): String? {
        request.queryParameters.entries().firstOrNull { it.key.equals("api_key", true) || it.key.equals("ApiKey", true) || it.key.equals("jft", true) }?.value?.firstOrNull()?.let { return it }
        listOf("X-Emby-Token", "X-MediaBrowser-Token").forEach { request.headers[it]?.let { v -> return v } }
        val auth = request.headers["X-Emby-Authorization"] ?: request.headers[HttpHeaders.Authorization] ?: return null
        if (auth.startsWith("Bearer ", true)) return auth.substring(7).trim()
        return Regex("Token=\"([^\"]*)\"").find(auth)?.groupValues?.get(1)
    }
    private fun host(call: ApplicationCall) = call.request.host() + ":" + call.request.port()
    /** The address a phone should use to come back: the IP of this PC on the asker's network (a typed PC name or ".local" often cannot be resolved by Android). */
    private fun localAddr(call: ApplicationCall): String {
        val h = call.request.host()
        if (Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(h) && h != "127.0.0.1") return "http://" + host(call)
        val remote = runCatching { java.net.InetAddress.getByName(call.request.local.remoteHost) }.getOrNull()
        val ip = if (h == "localhost" || h == "127.0.0.1" || remote == null || remote.isLoopbackAddress) return "http://" + host(call) else ipToward(remote)
        return "http://$ip:${call.request.port()}"
    }

    // ------------------------------------------------------------------ discovery (UDP 7359): "who is JellyfinServer?"
    fun startDiscovery() {
        Thread({
            try {
                val sock = DatagramSocket(null).apply { reuseAddress = true; bind(java.net.InetSocketAddress(7359)) }
                discoveryOn = true
                val buf = ByteArray(512)
                while (true) {
                    val pk = DatagramPacket(buf, buf.size); sock.receive(pk)
                    if (!String(pk.data, 0, pk.length).contains("who is JellyfinServer", true)) continue
                    val body = buildJsonObject { put("Address", "http://${ipToward(pk.address)}:$port"); put("Id", serverId); put("Name", serverName()); put("EndpointAddress", JsonNull) }.toString().toByteArray()
                    sock.send(DatagramPacket(body, body.size, pk.address, pk.port))
                }
            } catch (t: Throwable) { discoveryOn = false; log.info("Jellyfin discovery is off: ${t.message}") }
        }, "jf-discovery").apply { isDaemon = true }.start()
    }

    fun info() = buildJsonObject {
        put("port", port); put("address", "http://${ServerInfo.ip}:$port"); put("addressOnMainPort", ServerInfo.lanUrl); put("name", serverName()); put("serverId", serverId)
        put("discovery", discoveryOn); put("listenError", listenError ?: ""); put("lan", JsonArray(lanAddresses().map { JsonPrimitive(it) }))
        put("recent", JsonArray(recent.toList().map { r -> buildJsonObject { put("at", r.at); put("from", r.from); put("what", r.what); put("agent", r.agent) } })); put("pinRequired", !Db.getSetting("pin").isNullOrBlank()); put("version", VERSION); put("user", "REFA3Y")
    }

    // ------------------------------------------------------------------ routes
    private suspend fun ApplicationCall.json(e: JsonElement, status: HttpStatusCode = HttpStatusCode.OK) = respondText(e.toString(), ContentType.Application.Json, status)
    private val EMPTY_LIST get() = list(emptyList())

    private fun userDto() = buildJsonObject {
        put("Name", "REFA3Y"); put("ServerId", serverId); put("Id", userId); put("HasPassword", !Db.getSetting("pin").isNullOrBlank()); put("HasConfiguredPassword", !Db.getSetting("pin").isNullOrBlank())
        put("HasConfiguredEasyPassword", false); put("EnableAutoLogin", false)
        put("Configuration", buildJsonObject { put("PlayDefaultAudioTrack", true); put("SubtitleLanguagePreference", ""); put("DisplayMissingEpisodes", false); put("SubtitleMode", "Default"); put("EnableLocalPassword", false); put("HidePlayedInLatest", true); put("RememberAudioSelections", true); put("RememberSubtitleSelections", true); put("EnableNextEpisodeAutoPlay", true); put("OrderedViews", JsonArray(emptyList())); put("LatestItemsExcludes", JsonArray(emptyList())); put("MyMediaExcludes", JsonArray(emptyList())) })
        put("Policy", buildJsonObject {
            put("IsAdministrator", false); put("IsHidden", false); put("IsDisabled", false); put("EnableUserPreferenceAccess", true); put("EnableRemoteControlOfOtherUsers", false); put("EnableSharedDeviceControl", false)
            put("EnableRemoteAccess", true); put("EnableLiveTvManagement", false); put("EnableLiveTvAccess", false); put("EnableMediaPlayback", true); put("EnableAudioPlaybackTranscoding", true); put("EnableVideoPlaybackTranscoding", true)
            put("EnablePlaybackRemuxing", true); put("EnableContentDeletion", false); put("EnableContentDownloading", false); put("EnableAllFolders", true); put("EnableAllChannels", true); put("EnableAllDevices", true)
            put("EnabledFolders", JsonArray(emptyList())); put("BlockedTags", JsonArray(emptyList())); put("AuthenticationProviderId", "Jellyfin.Server.Implementations.Users.DefaultAuthenticationProvider"); put("PasswordResetProviderId", "Jellyfin.Server.Implementations.Users.DefaultPasswordResetProvider")
        })
    }
    private fun sessionDto(call: ApplicationCall) = buildJsonObject {
        put("PlayState", buildJsonObject { put("CanSeek", true); put("IsPaused", false); put("IsMuted", false); put("RepeatMode", "RepeatNone") })
        put("AdditionalUsers", JsonArray(emptyList())); put("Capabilities", buildJsonObject { put("PlayableMediaTypes", JsonArray(listOf(JsonPrimitive("Video")))); put("SupportedCommands", JsonArray(emptyList())); put("SupportsMediaControl", false); put("SupportsPersistentIdentifier", true) })
        put("RemoteEndPoint", call.request.local.remoteAddress); put("PlayableMediaTypes", JsonArray(listOf(JsonPrimitive("Video")))); put("Id", Utils.sha256("session" + call.request.local.remoteAddress).take(32))
        put("UserId", userId); put("UserName", "REFA3Y"); put("Client", "Jellyfin"); put("LastActivityDate", java.time.Instant.now().toString()); put("DeviceName", "Device"); put("DeviceId", "device"); put("ApplicationVersion", VERSION)
        put("IsActive", true); put("SupportsMediaControl", false); put("SupportsRemoteControl", false); put("NowPlayingQueue", JsonArray(emptyList())); put("HasCustomDeviceName", false); put("ServerId", serverId); put("SupportedCommands", JsonArray(emptyList()))
    }

    private val PUBLIC = listOf("/system/info/public", "/system/ping", "/users/public", "/users/authenticatebyname", "/branding", "/quickconnect", "/startup", "/items/", "/socket", "/system/endpoint", "/localization")

    // Jellyfin treats paths case-insensitively and its web client really mixes cases ("Users/authenticatebyname", "system/info/public"),
    // so every fixed word of a route matches in any letter case.
    private class CiSegment(val word: String) : RouteSelector() {
        override fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
            if (segmentIndex < context.segments.size && context.segments[segmentIndex].equals(word, ignoreCase = true)) RouteSelectorEvaluation.ConstantPath else RouteSelectorEvaluation.FailedPath
        override fun toString() = word
    }
    private fun Route.ci(path: String): Route {
        var r: Route = this
        for (seg in path.trim('/').split('/')) r = if (seg.startsWith("{")) r.createRouteFromPath("/$seg") else r.createChild(CiSegment(seg))
        return r
    }
    private fun Route.jget(path: String, body: PipelineInterceptor<Unit, ApplicationCall>) { ci(path).method(HttpMethod.Get) { handle(body) } }
    private fun Route.jpost(path: String, body: PipelineInterceptor<Unit, ApplicationCall>) { ci(path).method(HttpMethod.Post) { handle(body) } }
    private fun Route.jdelete(path: String, body: PipelineInterceptor<Unit, ApplicationCall>) { ci(path).method(HttpMethod.Delete) { handle(body) } }
    private fun Route.jhead(path: String, body: PipelineInterceptor<Unit, ApplicationCall>) { ci(path).method(HttpMethod.Head) { handle(body) } }

    /** Called for every 404. Jellyfin apps treat a 404 on an endpoint we do not implement as "this is not a Jellyfin server", so
     *  Jellyfin-looking requests get an empty answer instead; every 404 is also listed in Settings. Returns true when answered here. */
    suspend fun unmatched(call: ApplicationCall): Boolean {
        val pth = call.request.path()
        if (pth.startsWith("/api/") || pth.startsWith("/js/") || pth.startsWith("/css/")) return false
        val seg = pth.trim('/').split('/')
        val first = seg.firstOrNull()?.lowercase().orEmpty(); val last = seg.lastOrNull()?.lowercase().orEmpty()
        val single = (first == "items" && seg.size == 2) || (first == "users" && seg.size == 4 && seg[2].equals("items", true))
        val jf = first in JF_AREAS && !single && !pth.contains("/Images/", true) && !pth.contains("/Videos/", true)
        recent.addFirst(Req(System.currentTimeMillis(), call.request.local.remoteAddress, (if (jf) "not implemented, answered empty: " else "NOT FOUND (404): ") + call.request.httpMethod.value + " " + pth, call.request.headers["User-Agent"]?.take(90) ?: "?")); while (recent.size > 40) recent.pollLast()
        log.warn("jellyfin: no route for ${call.request.httpMethod.value} $pth" + if (jf) " (answered empty)" else "")
        if (!jf) return false
        if (call.request.httpMethod == HttpMethod.Get || call.request.httpMethod == HttpMethod.Head) {
            val body = when {
                last in setOf("programs", "recommended", "recordings", "timers", "seriestimers", "upcoming", "thumbnails", "nextup", "resume", "suggestions", "tracks", "lyrics") -> """{"Items":[],"TotalRecordCount":0,"StartIndex":0}"""
                last == "hints" -> """{"SearchHints":[],"TotalRecordCount":0}"""
                last in setOf("cultures", "countries", "parentalratings", "latest", "images") -> "[]"
                last in setOf("genres", "persons", "studios", "artists", "musicgenres", "collections", "playlists", "channels", "albumartists", "hints", "boxsets") -> """{"Items":[],"TotalRecordCount":0,"StartIndex":0}"""
                last in setOf("ancestors", "similar", "intros", "localtrailers", "specialfeatures", "themesongs", "themevideos", "additionalparts", "recommendations", "plugins", "scheduledtasks", "filters", "virtualfolders", "mediafolders", "keys", "packages", "repositories", "activitylog", "devices") -> "[]"
                else -> "{}"
            }
            call.respondText(body, ContentType.Application.Json)
        } else call.respond(HttpStatusCode.NoContent)
        return true
    }

    // ------------------------------------------------------------------ the Jellyfin web client (the LG webOS / Samsung / browser apps open <server>/web/)
    private const val WEB_VERSION = "12.4"
    private val webDir get() = File(Utils.dataDir, "jellyfin-web")
    @Volatile var webReady = false
    /** Unpacks the bundled jellyfin-web once (about 60 MB) into the data folder. */
    fun prepareWeb() {
        Thread({
            try {
                val mark = File(webDir, ".version-$WEB_VERSION")
                if (mark.exists()) { webReady = true; return@Thread }
                val res = Jellyfin::class.java.getResourceAsStream("/jellyfin-web.zip") ?: run { log.warn("jellyfin-web.zip is missing from this build"); return@Thread }
                webDir.deleteRecursively(); webDir.mkdirs()
                val root = webDir.canonicalFile
                java.util.zip.ZipInputStream(res.buffered()).use { z ->
                    while (true) {
                        val e = z.nextEntry ?: break
                        val out = File(root, e.name).canonicalFile
                        if (!out.path.startsWith(root.path + File.separator)) continue
                        if (e.isDirectory) out.mkdirs() else { out.parentFile.mkdirs(); out.outputStream().use { o -> z.copyTo(o) } }
                    }
                }
                mark.writeText("ok"); webReady = true; log.info("Jellyfin web client $WEB_VERSION ready in ${webDir.path}")
            } catch (t: Throwable) { log.warn("could not unpack the Jellyfin web client: ${t.message}") }
        }, "jf-web-unpack").apply { isDaemon = true }.start()
    }
    private fun webType(name: String): ContentType = when (name.substringAfterLast('.', "").lowercase()) {
        "html" -> ContentType.parse("text/html; charset=utf-8"); "js", "mjs" -> ContentType.parse("text/javascript; charset=utf-8"); "css" -> ContentType.parse("text/css; charset=utf-8")
        "json", "map" -> ContentType.Application.Json; "webmanifest" -> ContentType.parse("application/manifest+json"); "svg" -> ContentType.parse("image/svg+xml")
        "png" -> ContentType.Image.PNG; "jpg", "jpeg" -> ContentType.Image.JPEG; "gif" -> ContentType.Image.GIF; "ico" -> ContentType.parse("image/x-icon"); "webp" -> ContentType.parse("image/webp")
        "woff" -> ContentType.parse("font/woff"); "woff2" -> ContentType.parse("font/woff2"); "ttf" -> ContentType.parse("font/ttf"); "txt" -> ContentType.Text.Plain
        "wasm" -> ContentType.parse("application/wasm"); "mp3" -> ContentType.parse("audio/mpeg"); "xml" -> ContentType.Application.Xml
        else -> ContentType.Application.OctetStream
    }
    private suspend fun serveWeb(call: ApplicationCall) {
        if (!webReady) return call.respondText("The Jellyfin web client is still being unpacked (about a minute on first start). Reload in a moment.", status = HttpStatusCode.ServiceUnavailable)
        val tail = call.parameters.getAll("tail").orEmpty().joinToString("/").ifEmpty { "index.html" }
        val root = webDir.canonicalFile; var f = File(root, tail).canonicalFile
        if (!f.path.startsWith(root.path) || !f.isFile) {
            // single-page app: unknown page paths fall back to index.html, but missing assets stay 404
            if (tail.substringAfterLast('/').contains('.')) return call.respondText("Not found", status = HttpStatusCode.NotFound)
            f = File(root, "index.html")
        }
        val hashed = Regex(".*\\.[0-9a-f]{16,}\\.(js|css|woff2?|png|svg)$").matches(f.name)
        call.response.header(HttpHeaders.CacheControl, if (hashed) "public, max-age=604800, immutable" else "no-cache")
        FileServe.serve(call, f, webType(f.name))
    }

    fun install(app: Application) {
        // warm the franchise boxes (Marvel, DC...) so the first open in a TV app is not a 5-7 s wait
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            kotlinx.coroutines.delay(15_000)
            for ((col, _) in JfCollections.BRANDS) runCatching { JfCollections.franchises(col).forEach { franchiseTitles(it) } }
        }
        // The TV apps are web pages loaded from somewhere else (file://, app://...): without CORS headers the browser engine
        // refuses every answer ("unable to reach server"). Answer the pre-flight check and allow everything.
        app.intercept(ApplicationCallPipeline.Setup) {
            if (call.request.headers["Origin"] != null || call.request.httpMethod == HttpMethod.Options) {
                call.response.header("Access-Control-Allow-Origin", "*")
                call.response.header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, HEAD, OPTIONS")
                call.response.header("Access-Control-Allow-Headers", call.request.headers["Access-Control-Request-Headers"] ?: "*")
                call.response.header("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
                call.response.header("Access-Control-Allow-Private-Network", "true")
                call.response.header("Access-Control-Max-Age", "86400")
            }
            // Some apps add a trailing slash ("/System/Info/Public/") or a base path ("/jellyfin", "/emby") when the typed address ends with "/":
            run {
                val raw = call.request.local.uri; val q = raw.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
                var pth0 = raw.substringBefore('?'); val orig = pth0
                val low = pth0.lowercase()
                if (!low.startsWith("/api/") && !low.startsWith("/js/") && !low.startsWith("/css/") && !low.startsWith("/web")) {
                    for (pre in listOf("/jellyfin", "/emby")) if (low == pre || low.startsWith("$pre/")) { pth0 = pth0.substring(pre.length).ifEmpty { "/" }; break }
                    while (pth0.length > 1 && pth0.endsWith("/")) pth0 = pth0.dropLast(1)
                    while (pth0.contains("//")) pth0 = pth0.replace("//", "/")
                }
                if (pth0 != orig) { runCatching { call.mutableOriginConnectionPoint.uri = pth0 + q } }
            }
            run { val pth = call.request.path(); if ((!pth.startsWith("/web/") || pth == "/web/" || pth.endsWith("/index.html") || pth.endsWith("/manifest.json")) && !pth.startsWith("/api/") && !pth.startsWith("/js/") && !pth.startsWith("/css/") && pth != "/" && !pth.contains("/Images/") && !pth.contains("/seg"))
                { log.info("jellyfin request: ${call.request.httpMethod.value} $pth (${call.request.headers["User-Agent"]?.take(60) ?: "?"})")
                  recent.addFirst(Req(System.currentTimeMillis(), call.request.local.remoteAddress, call.request.httpMethod.value + " " + pth, call.request.headers["User-Agent"]?.take(90) ?: "?")); while (recent.size > 40) recent.pollLast() } }
            if (call.request.httpMethod == HttpMethod.Options) { call.respond(HttpStatusCode.NoContent); finish() }
        }
        app.intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path().lowercase()
            val jf = path.startsWith("/users") || path.startsWith("/items") || path.startsWith("/userviews") || path.startsWith("/shows") || path.startsWith("/videos") || path.startsWith("/sessions") ||
                path.startsWith("/displaypreferences") || path.startsWith("/system/info") || path.startsWith("/genres") || path.startsWith("/persons") || path.startsWith("/useritems") ||
                path.startsWith("/userplayeditems") || path.startsWith("/userfavoriteitems") || path.startsWith("/search") || path.startsWith("/livetv") || path.startsWith("/playlists") || path.startsWith("/collections") ||
                path.startsWith("/studios") || path.startsWith("/artists") || path.startsWith("/musicgenres") || path.startsWith("/clientlog")
            if (!jf || Db.getSetting("pin").isNullOrBlank()) return@intercept
            val pub = PUBLIC.any { path.startsWith(it) && !(it == "/items/" && !path.contains("/images/")) }
            if (pub || tokenOk(call.tokenGiven())) return@intercept
            call.respondText("{\"error\":\"Unauthorized\"}", ContentType.Application.Json, HttpStatusCode.Unauthorized); finish()
        }
        app.routing {
            // ---- server + login
            val pubInfo: suspend (ApplicationCall) -> Unit = { c -> c.json(buildJsonObject {
                put("LocalAddress", localAddr(c)); put("ServerName", serverName()); put("Version", VERSION); put("ProductName", "Jellyfin Server"); put("OperatingSystem", "Windows"); put("Id", serverId); put("StartupWizardCompleted", true) }) }
            jget("/System/Info/Public") { pubInfo(call) }
            jget("/System/Info") { call.json(buildJsonObject {
                put("LocalAddress", localAddr(call)); put("ServerName", serverName()); put("Version", VERSION); put("ProductName", "Jellyfin Server"); put("OperatingSystem", "Windows"); put("Id", serverId); put("StartupWizardCompleted", true)
                put("SupportsLibraryMonitor", false); put("WebSocketPortNumber", port); put("CanSelfRestart", false); put("CanLaunchWebBrowser", false); put("HasPendingRestart", false); put("IsShuttingDown", false); put("HasUpdateAvailable", false) }) }
            get("/web") { call.respondRedirect("/web/") }
            get("/web/{tail...}") { serveWeb(call) }
            head("/web/{tail...}") { serveWeb(call) }
            // Jellyfin apps keep a WebSocket open for server messages; we only answer keep-alives so they stay quiet
            webSocket("/socket") {
                val reg = Admin.socketOpen(this)
                try {
                    send(Frame.Text("{\"MessageType\":\"ForceKeepAlive\",\"Data\":60}"))
                    for (f in incoming) { if (f is Frame.Text) { val t = f.readText(); if (t.contains("KeepAlive")) send(Frame.Text("{\"MessageType\":\"KeepAlive\"}")) } }
                } finally { Admin.socketClose(reg) }
            }
            jget("/System/Ping") { call.respondText("Jellyfin Server") }
            jpost("/System/Ping") { call.respondText("Jellyfin Server") }
            jget("/System/Endpoint") { call.json(buildJsonObject { put("IsLocal", true); put("IsInNetwork", true) }) }
            jget("/Branding/Configuration") { call.json(buildJsonObject { put("LoginDisclaimer", ""); put("CustomCss", ""); put("SplashscreenEnabled", false) }) }
            jget("/Branding/Css") { call.respondText("", ContentType.parse("text/css")) }
            jget("/Branding/Css.css") { call.respondText("", ContentType.parse("text/css")) }
            jget("/QuickConnect/Enabled") { call.respondText("false", ContentType.Application.Json) }
            jget("/Localization/Options") { call.json(JsonArray(listOf(buildJsonObject { put("Name", "English"); put("Value", "en-US") }))) }
            jget("/Users/Public") { call.json(JsonArray(listOf(userDto().let { u -> buildJsonObject { put("Name", "REFA3Y"); put("ServerId", serverId); put("Id", userId); put("HasPassword", !Db.getSetting("pin").isNullOrBlank()); put("HasConfiguredPassword", !Db.getSetting("pin").isNullOrBlank()) } }))) }
            jpost("/Users/AuthenticateByName") {
                val body = runCatching { Utils.json.parseToJsonElement(call.receiveText()) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
                val pw = body.s("Pw") ?: body.s("Password") ?: ""
                val hash = Db.getSetting("pin")?.takeIf { it.isNotBlank() }
                if (hash != null && Utils.sha256(pw) != hash) return@jpost call.json(buildJsonObject { put("error", "Wrong PIN") }, HttpStatusCode.Unauthorized)
                call.json(buildJsonObject { put("User", userDto()); put("SessionInfo", sessionDto(call)); put("AccessToken", token()); put("ServerId", serverId) })
            }
            jget("/Users/Me") { call.json(userDto()) }
            jget("/Users/{userId}") { call.json(userDto()) }
            jget("/Sessions") { call.json(JsonArray(emptyList())) }
            jpost("/Sessions/Capabilities/Full") { call.respond(HttpStatusCode.NoContent) }
            jpost("/Sessions/Capabilities") { call.respond(HttpStatusCode.NoContent) }
            jpost("/Sessions/Logout") { call.respond(HttpStatusCode.NoContent) }
            jget("/DisplayPreferences/{id}") { call.json(buildJsonObject { put("Id", call.parameters["id"] ?: "usersettings"); put("SortBy", "SortName"); put("RememberIndexing", false); put("PrimaryImageHeight", 250); put("PrimaryImageWidth", 250); put("CustomPrefs", JsonObject(emptyMap())); put("ScrollDirection", "Horizontal"); put("ShowBackdrop", true); put("RememberSorting", false); put("SortOrder", "Ascending"); put("ShowSidebar", false); put("Client", "emby") }) }
            jpost("/DisplayPreferences/{id}") { call.respond(HttpStatusCode.NoContent) }

            // ---- libraries
            val viewsH: suspend (ApplicationCall) -> Unit = { c -> c.json(list(views().map { dto(it) })) }
            jget("/UserViews") { viewsH(call) }
            jget("/Users/{userId}/Views") { viewsH(call) }
            jget("/Users/{userId}/GroupingOptions") { call.json(JsonArray(emptyList())) }

            val itemsH: suspend (ApplicationCall) -> Unit = items@{ c ->
                val start = c.q("StartIndex")?.toIntOrNull() ?: 0; val limit = (c.q("Limit")?.toIntOrNull() ?: 100).coerceIn(1, 200)
                val types = c.q("IncludeItemTypes")?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
                val ids = c.q("Ids")?.split(',')?.filter { it.isNotBlank() }
                val filters = c.q("Filters") ?: ""
                val mediaTypes = c.q("MediaTypes")?.split(',')?.filter { it.isNotBlank() }
                if (mediaTypes != null && "Video" !in mediaTypes) return@items c.json(EMPTY_LIST)   // e.g. "Continue listening" asks for Audio
                val parent = c.q("ParentId")?.let { descOf(it) }
                val search = c.q("SearchTerm")
                when {
                    ids != null -> c.json(list(ids.mapNotNull { id -> descOf(id)?.let { describe(it, false) } }.map { dto(it) }))
                    filters.contains("IsFavorite") -> c.json(list(favs.toList().mapNotNull { id -> descOf(id)?.let { describe(it, false) } }.filter { types.isEmpty() || it.type in types }.take(limit).map { dto(it) }))
                    filters.contains("IsResumable") -> c.json(list(resumeItems().mapNotNull { id -> descOf(id)?.let { describe(it, false) } }.filter { types.isEmpty() || it.type in types }.take(limit).map { dto(it) }))
                    search != null -> { val r = search(search, types); c.json(list(r.drop(start).take(limit).map { dto(it) }, start, r.size)) }
                    parent != null && parent.startsWith("view:col:") && c.q("Recursive")?.equals("true", true) == true && types.any { it == "Movie" || it == "Series" } -> {
                        val all = JfCollections.franchises(parent.removePrefix("view:col:")).flatMap { franchiseTitles(it) }.distinctBy { it.id }.filter { types.isEmpty() || it.type in types }
                        c.json(list(all.drop(start).take(limit).map { dto(it) }, start, all.size))
                    }
                    parent != null -> {
                        val (items, total) = children(parent, start, limit, c.q("Genres")?.substringBefore('|'))
                        val f = if (types.isEmpty() || parent.startsWith("view:col:") || parent.startsWith("cf:")) items else items.filter { it.type in types }   // franchise boxes are asked for as "Folder"
                        val sorted = if ((c.q("SortBy") ?: "").startsWith("SortName") && parent.startsWith("view:lib")) f else f
                        c.json(list(sorted.map { dto(it) }, start, total))
                    }
                    else -> {   // everything of a type, without a folder: your own library
                        val all = Library.items().map { if (it.type == "movie") libMovie(it) else libSeries(it) }.filter { types.isEmpty() || it.type in types }.sortedBy { it.name.lowercase() }
                        c.json(list(all.drop(start).take(limit).map { dto(it) }, start, all.size))
                    }
                }
            }
            jget("/Items") { itemsH(call) }
            jget("/Users/{userId}/Items") { itemsH(call) }
            val resumeH: suspend (ApplicationCall) -> Unit = rh@{ c -> if (c.q("MediaTypes")?.contains("Video") == false) return@rh c.json(EMPTY_LIST); c.json(list(resumeItems().mapNotNull { id -> descOf(id)?.let { describe(it, false) } }.take(20).map { dto(it) })) }
            jget("/Items/Resume") { resumeH(call) }
            jget("/UserItems/Resume") { resumeH(call) }
            jget("/Users/{userId}/Items/Resume") { resumeH(call) }
            val latestH: suspend (ApplicationCall) -> Unit = { c ->
                val parent = c.q("ParentId")?.let { descOf(it) }
                val items = if (parent != null) children(parent, 0, minOf(30, c.q("Limit")?.toIntOrNull() ?: 20), null).first else emptyList()
                c.json(JsonArray(items.map { dto(it) }))
            }
            jget("/Items/Latest") { latestH(call) }
            jget("/Users/{userId}/Items/Latest") { latestH(call) }
            jget("/SyncPlay/List") { call.json(JsonArray(emptyList())) }
            jget("/Playback/BitrateTest") { val n = (call.q("Size")?.toIntOrNull() ?: 500_000).coerceIn(1, 10_000_000); call.respondBytes(ByteArray(n), ContentType.Application.OctetStream) }
            jget("/Shows/NextUp") { val lim = call.q("Limit")?.toIntOrNull() ?: 20; call.json(list(nextUp(lim).map { dto(it) })) }
            val seasonsH: suspend (ApplicationCall) -> Unit = { c -> val d = descOf(c.parameters["id"].orEmpty()); if (d == null) c.json(EMPTY_LIST) else c.json(children(d, 0, 500, null).first.let { l -> list(l.map { dto(it) }) }) }
            jget("/Shows/{id}/Seasons") { seasonsH(call) }
            jget("/Shows/{id}/Episodes") {
                val sid = call.q("SeasonId"); val series = descOf(call.parameters["id"].orEmpty())
                val d = sid?.let { descOf(it) }
                if (d != null) call.json(children(d, 0, 500, null).first.let { l -> list(l.map { dto(it) }) })
                else if (series != null) {
                    val eps = children(series, 0, 500, null).first.flatMap { s -> children(s.desc, 0, 500, null).first }
                    call.json(list(eps.map { dto(it) }))
                } else call.json(EMPTY_LIST)
            }
            val itemH: suspend (ApplicationCall) -> Unit = { c ->
                val d = descOf(c.parameters["itemId"] ?: c.parameters["id"] ?: "")
                val it = d?.let { describe(it, true) }
                if (it == null) c.json(buildJsonObject { put("error", "not found") }, HttpStatusCode.NotFound) else {
                    if (it.isVideo) prefetch(d)
                    val srcs = if (it.isVideo && (d.startsWith("rm:") || d.startsWith("re:"))) sourcesQuick(d, it, 2_500) else null
                    val subs = if (it.isVideo) runCatching { subsFor(d, 1_500) }.getOrDefault(emptyList()) else emptyList()
                    val obj = dto(it, true, srcs, subs)
                    val asked = c.parameters["itemId"] ?: c.parameters["id"] ?: ""
                    if (asked.contains('_')) {   // a version picked in the Version list is asked for like an item of its own
                        val ms = (obj["MediaSources"] as? JsonArray)?.filter { m -> ((m as? JsonObject)?.get("Id") as? JsonPrimitive)?.contentOrNull.equals(asked, true) } .orEmpty()
                        c.json(JsonObject(obj + mapOf("Id" to JsonPrimitive(asked), "MediaSources" to JsonArray(ms.ifEmpty { (obj["MediaSources"] as? JsonArray).orEmpty() }.take(1)))))
                    } else c.json(obj)
                }
            }
            jget("/Items/{id}") { itemH(call) }
            jget("/Users/{userId}/Items/{itemId}") { itemH(call) }
            jget("/Items/{id}/Ancestors") { call.json(JsonArray(emptyList())) }   // the details page does .find() on this: it must be an array
            jget("/Items/{id}/ThemeMedia") {
                val id = call.parameters["id"].orEmpty()
                fun r() = buildJsonObject { put("Items", JsonArray(emptyList())); put("TotalRecordCount", 0); put("OwnerId", id) }
                call.json(buildJsonObject { put("ThemeVideosResult", r()); put("ThemeSongsResult", r()); put("SoundtrackSongsResult", r()) })
            }
            for (p in listOf("/Items/{id}/Similar", "/Users/{userId}/Items/{itemId}/Intros", "/Users/{userId}/Items/{itemId}/SpecialFeatures", "/Items/{id}/SpecialFeatures", "/Items/{id}/LocalTrailers", "/Users/{userId}/Items/{itemId}/LocalTrailers", "/Shows/{id}/Similar", "/Movies/Recommendations"))
                jget(p) { call.json(if (p.contains("Intros") || p.contains("Similar")) EMPTY_LIST else JsonArray(emptyList())) }
            for (p in listOf("/Genres", "/Studios", "/Persons", "/Artists", "/MusicGenres", "/Items/Thumbnails", "/Shows/Upcoming", "/LiveTv/Programs", "/LiveTv/Programs/Recommended", "/LiveTv/Recordings", "/LiveTv/Timers", "/LiveTv/SeriesTimers", "/LiveTv/Channels", "/Artists/AlbumArtists", "/Playlists", "/Collections", "/Users/{userId}/Suggestions", "/Items/Suggestions"))
                jget(p) { call.json(EMPTY_LIST) }

            // filters for the "filter" menu of the library pages (genres of the REFA3Y catalogue, years back to 1980)
            val genreNames = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Music", "Mystery", "Romance", "Science Fiction", "Thriller", "War", "Western")
            jget("/Items/Filters") { call.json(buildJsonObject {
                put("Genres", JsonArray(genreNames.map { JsonPrimitive(it) })); put("Tags", JsonArray(emptyList()))
                put("OfficialRatings", JsonArray(emptyList())); put("Years", JsonArray((java.time.Year.now().value downTo 1980).map { JsonPrimitive(it) })) }) }
            jget("/Items/Filters2") { call.json(buildJsonObject {
                put("Genres", JsonArray(genreNames.map { g -> buildJsonObject { put("Name", g); put("Id", Utils.sha256("genre:$g").take(32)) } })); put("Tags", JsonArray(emptyList()))
                put("AudioLanguages", JsonArray(emptyList())); put("SubtitleLanguages", JsonArray(emptyList())) }) }
            jget("/Search/Hints") {
                val c = call
                val term = c.q("searchTerm") ?: c.q("SearchTerm") ?: ""
                val types = c.q("IncludeItemTypes")?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
                val limit = (c.q("Limit")?.toIntOrNull() ?: 20).coerceIn(1, 50)
                val hits = if (term.length < 2) emptyList() else runCatching { search(term, types) }.getOrDefault(emptyList()).take(limit)
                c.json(buildJsonObject {
                    put("SearchHints", JsonArray(hits.map { i -> buildJsonObject {
                        put("ItemId", i.id); put("Id", i.id); put("Name", i.name); put("Type", i.type); put("MatchedTerm", term); put("IsFolder", i.isFolder)
                        put("PrimaryImageTag", "p"); put("PrimaryImageAspectRatio", 0.6667)
                        i.year?.let { put("ProductionYear", it) }; if (i.isVideo) put("MediaType", "Video"); i.seriesName?.let { put("Series", it) } } }))
                    put("TotalRecordCount", hits.size) }) }
            jget("/Localization/Cultures") { call.json(JsonArray(listOf("en" to "eng", "ar" to "ara", "fr" to "fra", "de" to "deu", "es" to "spa", "it" to "ita", "pt" to "por", "ru" to "rus", "tr" to "tur", "ja" to "jpn", "ko" to "kor", "zh" to "zho", "hi" to "hin", "nl" to "nld", "pl" to "pol", "sv" to "swe")
                .map { (two, three) -> val n = java.util.Locale.forLanguageTag(two).getDisplayLanguage(java.util.Locale.ENGLISH); buildJsonObject {
                    put("Name", n); put("DisplayName", n); put("TwoLetterISOLanguageName", two); put("ThreeLetterISOLanguageName", three); put("ThreeLetterISOLanguageNames", JsonArray(listOf(JsonPrimitive(three)))) } })) }
            jget("/Localization/Countries") { call.json(JsonArray(listOf("US" to "USA", "GB" to "GBR", "EG" to "EGY", "SA" to "SAU", "AE" to "ARE", "FR" to "FRA", "DE" to "DEU", "CA" to "CAN")
                .map { (two, three) -> val n = java.util.Locale("", two).getDisplayCountry(java.util.Locale.ENGLISH); buildJsonObject {
                    put("Name", two); put("DisplayName", n); put("TwoLetterISORegionName", two); put("ThreeLetterISORegionName", three) } })) }
            jget("/Localization/ParentalRatings") { call.json(JsonArray(emptyList())) }
            jget("/Items/{id}/Intros") { call.json(EMPTY_LIST) }
            jget("/Items/{id}/Images") { call.json(JsonArray(emptyList())) }
            jget("/Videos/{id}/AdditionalParts") { call.json(EMPTY_LIST) }
            jpost("/LiveTv/Programs") { call.json(EMPTY_LIST) }
            jpost("/ClientLog/Document") { call.json(buildJsonObject { put("FileName", "client.log") }) }

            // ---- pictures (redirected to the artwork service; posters are keyed by IMDb id)
            jget("/Items/{id}/Images/{type}") { image(call) }
            jget("/Items/{id}/Images/{type}/{index}") { image(call) }
            jhead("/Items/{id}/Images/{type}") { image(call) }

            // ---- watch state
            fun mark(played: Boolean): suspend (ApplicationCall) -> Unit = { c ->
                val id = baseId(c.parameters["itemId"] ?: ""); saveState(id, null, null, played); mirrorToRefa(id)
                c.json(userData(id))
            }
            jpost("/Users/{userId}/PlayedItems/{itemId}") { mark(true)(call) }
            jdelete("/Users/{userId}/PlayedItems/{itemId}") { mark(false)(call) }
            jpost("/UserPlayedItems/{itemId}") { mark(true)(call) }
            jdelete("/UserPlayedItems/{itemId}") { mark(false)(call) }
            jpost("/Users/{userId}/FavoriteItems/{itemId}") { val id = baseId(call.parameters["itemId"].orEmpty()); favs += id; saveFavs(); call.json(userData(id)) }
            jdelete("/Users/{userId}/FavoriteItems/{itemId}") { val id = baseId(call.parameters["itemId"].orEmpty()); favs -= id; saveFavs(); call.json(userData(id)) }
            jpost("/UserFavoriteItems/{itemId}") { val id = baseId(call.parameters["itemId"].orEmpty()); favs += id; saveFavs(); call.json(userData(id)) }
            jdelete("/UserFavoriteItems/{itemId}") { val id = baseId(call.parameters["itemId"].orEmpty()); favs -= id; saveFavs(); call.json(userData(id)) }
            for (kind in listOf("Playing", "Playing/Progress", "Playing/Stopped")) jpost("/Sessions/$kind") {
                val b = runCatching { Utils.json.parseToJsonElement(call.receiveText()) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
                val id = b.s("ItemId")?.let { baseId(it) }
                if (id != null) {
                    val pos = (b["PositionTicks"] as? JsonPrimitive)?.longOrNull
                    val d = descOf(id)
                    val run = knownRun[id] ?: (if (kind != "Playing" || states[id] == null) d?.let { describe(it, false) }?.runMin?.let { ticks(it) } else null)
                    saveState(id, pos, run, null)
                    Admin.reportJellyfin(call, kind, id,
                        { d?.let { describe(it, false) }?.let { j -> (j.seriesName?.let { s -> "$s · " } ?: "") + j.name } },
                        { d?.let { resolved[it]?.name } }, pos, run, (b["IsPaused"] as? JsonPrimitive)?.booleanOrNull)
                    if (kind != "Playing") mirrorToRefa(id)
                    // past 40 % of an episode: find the stream of the next one now, so "next episode" starts at once
                    if (kind == "Playing/Progress" && d != null && d.startsWith("re:") && pos != null && run != null && run > 0 && pos > run * 0.4 && nextPrefetched.add(d)) {
                        val q = d.split(':'); val nxt = q.getOrNull(3)?.toIntOrNull()?.let { "re:${q[1]}:${q[2]}:${it + 1}" }
                        if (nxt != null) prefetch(nxt)
                    }
                }
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- playing
            val pbInfo: suspend (ApplicationCall) -> Unit = pb@{ c ->
                val rawId = c.parameters["id"] ?: ""; val id = baseId(rawId)
                val d = descOf(id); val item = d?.let { describe(it, false) }
                if (d == null || item == null || !item.isVideo) return@pb c.json(buildJsonObject { put("MediaSources", JsonArray(emptyList())); put("ErrorCode", "NoCompatibleStream") })
                // which server the viewer picked in the Version list (query string, or the JSON body some apps send)
                var msId = c.q("MediaSourceId")
                if (msId == null && c.request.httpMethod == HttpMethod.Post) msId = runCatching { (Utils.json.parseToJsonElement(c.receiveText()) as JsonObject).s("MediaSourceId") }.getOrNull()
                val key = sourceKey(rawId, msId)
                val ck = if (key == JfSources.AUTO) d else "$d|$key"
                val msShown = if (key == JfSources.AUTO) id else id + "_" + key
                // TV apps give up after ~30 s: wait up to 24 s for a real answer (so the app is told the right way to play), then answer anyway - the playlist request waits for the stream
                val r0 = kotlinx.coroutines.withTimeoutOrNull(24_000) { resolveStream(d, key) }
                val stillLooking = r0 == null && inflight.containsKey(ck)
                if (r0 == null && !stillLooking) return@pb c.json(buildJsonObject { put("MediaSources", JsonArray(emptyList())); put("ErrorCode", "NoCompatibleStream"); put("PlaySessionId", "none") })
                val r = r0 ?: Resolved("hls", "", null, "")
                val sess = Utils.sha256(id + System.nanoTime()).take(24)
                val tcUrl = "/Videos/$id/master.m3u8?MediaSourceId=$msShown&PlaySessionId=$sess&api_key=${token()}"
                var direct = false; var container = "mp4"; var runTicks: Long? = null
                if (r.kind == "file" && r.file != null) {
                    container = File(r.name).extension.lowercase()
                    val ext = container in setOf("mp4", "m4v", "mov")
                    val info = if (Ffmpeg.available) runCatching { Transcoder.probe(r.url, emptyMap()) }.getOrNull() else null
                    if (info != null) { runTicks = (info.duration * 10_000_000).toLong(); knownRun[id] = runTicks!! }
                    direct = ext && (info == null || (info.vcodec == "h264" && info.acodec in setOf("aac", "mp3", "")))
                    if (!direct && !Ffmpeg.available && ext) direct = true
                } else if (r.kind == "mp4" && r.url.isNotBlank()) {
                    // a plain video link from an extension / embed: play it straight through the proxy (no ffmpeg transcode = starts in a second)
                    // unless it is clearly not something a TV decodes (mkv/avi/ts, or HEVC/AC3 as ffmpeg can tell within a few seconds)
                    val ext = r.orig.substringBefore('?').substringAfterLast('.', "").lowercase()
                    container = if (ext in setOf("mp4", "m4v", "mov", "mkv", "avi", "ts", "webm", "wmv", "flv")) ext else "mp4"
                    direct = container in setOf("mp4", "m4v", "mov")
                    if (direct && Ffmpeg.available) {
                        val info = kotlinx.coroutines.withTimeoutOrNull(5_000) { runCatching { Transcoder.probe(r.url, emptyMap()) }.getOrNull() }
                        if (info != null) { runTicks = (info.duration * 10_000_000).toLong(); direct = info.vcodec == "h264" && info.acodec in setOf("aac", "mp3", "") }
                    }
                }
                c.json(buildJsonObject {
                    put("MediaSources", JsonArray(listOf(mediaSource(item, direct, container, if (direct) null else tcUrl, runTicks, msShown, if (key == JfSources.AUTO) item.name else r.name.ifBlank { item.name }, r.subs + (runCatching { subsFor(d) }.getOrDefault(emptyList())))))); put("PlaySessionId", sess)
                })
            }
            jget("/Items/{id}/PlaybackInfo") { pbInfo(call) }
            jpost("/Items/{id}/PlaybackInfo") { pbInfo(call) }
            val videoH: suspend (ApplicationCall) -> Unit = vh@{ c ->
                val rawId = c.parameters["id"] ?: ""; val id = baseId(rawId); val file = c.parameters["file"].orEmpty().lowercase()
                val d = descOf(id) ?: return@vh c.respondText("not found", status = HttpStatusCode.NotFound)
                val r = resolveStream(d, sourceKey(rawId, c.q("MediaSourceId"))) ?: return@vh c.respondText("No stream found for this title right now", status = HttpStatusCode.BadGateway)
                val stream = file.startsWith("stream")
                if (stream && r.kind == "file") return@vh FileServe.serve(c, r.file!!, FileServe.typeOf(r.name)).let { }
                if (stream) return@vh c.respondRedirect(r.url.removePrefix("http://127.0.0.1:${ServerInfo.port}"))   // an mp4/hls link through the proxy
                // master.m3u8 / main.m3u8 - when the link has died since it was found, forget it and take the next working server (once)
                var r2: Resolved = r; var text: String? = null; var tries = 0
                while (text == null) {
                    try {
                        text = if (r2.kind == "hls") withContext(Dispatchers.IO) { Net.getText(r2.url, 40_000) }
                        else if (!Ffmpeg.available) return@vh c.respondText("The video converter is not ready yet", status = HttpStatusCode.FailedDependency)
                        else Transcoder.playlist(r2.url, emptyMap(), "", 1080, null)
                    } catch (t: Throwable) {
                        log.warn("playlist for $d: ${Utils.friendly(t)}")
                        val key0 = sourceKey(rawId, c.q("MediaSourceId"))
                        if (tries++ >= 1 || key0 != JfSources.AUTO || r2.kind == "file") return@vh c.respondText(Utils.friendly(t), status = HttpStatusCode.BadGateway)
                        badUrls[r2.url] = System.currentTimeMillis(); resolved.remove(d)
                        r2 = resolveStream(d, key0) ?: return@vh c.respondText("No other working stream found", status = HttpStatusCode.BadGateway)
                    }
                }
                val tk = token()
                val fixed = if (r2.kind == "hls") text else text.lines().joinToString("\n") { if (it.startsWith("/api/transcode/seg")) "$it&jft=$tk" else it }
                c.response.header(HttpHeaders.CacheControl, "no-cache")
                c.respondText(fixed, ContentType.parse("application/vnd.apple.mpegurl"))
            }
            // external subtitle files (the DeliveryUrl given in MediaStreams): fetched, decoded and converted to WebVTT
            val subH: suspend (ApplicationCall) -> Unit = sh@{ c ->
                val rawId = c.parameters["id"] ?: ""; val d = descOf(rawId) ?: return@sh c.respondText("not found", status = HttpStatusCode.NotFound)
                val idx = c.parameters["index"]?.toIntOrNull() ?: return@sh c.respondText("bad index", status = HttpStatusCode.BadRequest)
                val key = sourceKey(rawId, c.parameters["msId"])
                val sb = subtitleList(d, key).getOrNull(idx - 2) ?: return@sh c.respondText("no such subtitle", status = HttpStatusCode.NotFound)
                val vtt = try { withContext(Dispatchers.IO) { com.cloudstreampc.ext.Subtitles.fetchAsVtt(sb.url, sb.enc, sb.lang) } }
                    catch (t: Throwable) { return@sh c.respondText(Utils.friendly(t), status = HttpStatusCode.BadGateway) }
                c.response.header(HttpHeaders.CacheControl, "max-age=3600")
                c.respondText(vtt, ContentType.parse("text/vtt; charset=utf-8"))
            }
            jget("/Videos/{id}/{msId}/Subtitles/{index}/{file}") { subH(call) }
            jget("/Videos/{id}/{msId}/Subtitles/{index}/{start}/{file}") { subH(call) }
            jget("/Videos/{id}/Subtitles/{index}/{file}") { subH(call) }
            jget("/Videos/{id}/{file}") { videoH(call) }
            jhead("/Videos/{id}/{file}") { videoH(call) }
        }
    }

    private suspend fun image(call: ApplicationCall) {
        val id = baseId(call.parameters["id"] ?: ""); val type = (call.parameters["type"] ?: "Primary").lowercase()
        val d = descOf(id) ?: return call.respondText("", status = HttpStatusCode.NotFound)
        val p = d.split(':')
        if (p[0] == "view" && p.getOrNull(1) == "col") {
            val bytes = withContext(Dispatchers.IO) { brandCard(p[2]) }
            return call.respondBytes(bytes, if (bytes[0] == 0x89.toByte()) ContentType.Image.PNG else ContentType.Image.JPEG)
        }
        if (p[0] == "cf") {
            val fr = JfCollections.franchise(p[1], p[2].toIntOrNull() ?: -1)
            val u = fr?.items?.firstOrNull { it.poster != null }?.poster
            return if (u == null) call.respondText("", status = HttpStatusCode.NotFound) else call.respondRedirect(u)
        }
        var imdb: String? = when (p[0]) { "rm", "rs", "rsn", "re" -> p[1]; "lm", "ls", "lsn" -> Library.items().firstOrNull { it.id == p[1] }?.imdb; "le" -> Library.items().firstOrNull { l -> l.files.any { it.id == p[1] } }?.imdb; else -> null }
        val libPoster = when (p[0]) { "lm", "ls", "lsn" -> Library.items().firstOrNull { it.id == p[1] }?.poster; "le" -> Library.items().firstOrNull { l -> l.files.any { it.id == p[1] } }?.poster; else -> null }
        val view = p[0] == "view"
        val url: String? = when {
            view -> { // a poster of the first title in the list
                val first = children(d, 0, 1, null).first.firstOrNull(); val im = first?.imdb
                if (im != null) "https://images.metahub.space/background/medium/$im/img" else first?.let { libraryPoster(it) }
            }
            (p[0] == "re" || p[0] == "le") && (type == "primary" || type == "thumb") -> describe(d, false)?.thumb ?: imdb?.let { "https://images.metahub.space/background/medium/$it/img" }
            type == "logo" -> imdb?.let { "https://images.metahub.space/logo/medium/$it/img" }
            type == "backdrop" || type == "thumb" || type == "banner" -> imdb?.let { "https://images.metahub.space/background/medium/$it/img" }
            else -> libPoster ?: imdb?.let { "https://images.metahub.space/poster/medium/$it/img" }
        }
        if (url == null || !url.startsWith("http")) {
            if (view) {
                val vn = describe(d, false)?.name ?: "REFA3Y"
                val bytes = withContext(Dispatchers.IO) { runCatching { titleCard(vn, true) }.getOrElse { plainPicture(vn, true) } }
                return call.respondBytes(bytes, if (bytes[0] == 0x89.toByte()) ContentType.Image.PNG else ContentType.Image.JPEG)
            }
            log.info("jellyfin: drawing a placeholder picture for $d")
            // your own files have no artwork on the internet: grab a frame of the video, or draw a title card
            val name = describe(d, false)?.let { it.seriesName ?: it.name } ?: "REFA3Y"
            val bytes = withContext(Dispatchers.IO) { placeholderImage(d, type, name) }
            return if (bytes == null) call.respondText("", status = HttpStatusCode.NotFound) else call.respondBytes(bytes, if (bytes[0] == 0x89.toByte()) ContentType.Image.PNG else ContentType.Image.JPEG)
        }
        call.respondRedirect(url)
    }

    private val placeholders = ConcurrentHashMap<String, ByteArray>()
    private fun placeholderImage(desc: String, type: String, title: String): ByteArray? {
        val wide = type == "thumb" || type == "backdrop" || type == "banner"
        val key = "$desc|${if (wide) "w" else "p"}"
        placeholders[key]?.let { return it }
        var out: ByteArray? = null
        if (wide && Ffmpeg.available && (desc.startsWith("lm:") || desc.startsWith("le:"))) out = runCatching { frameOf(desc) }.getOrNull()
        if (out == null) out = runCatching { titleCard(title, wide) }.onFailure { log.info("jellyfin: no graphics on this machine, using a plain picture (${it.javaClass.simpleName})") }.getOrNull() ?: plainPicture(title, wide)
        if (out != null) { if (placeholders.size > 400) placeholders.clear(); placeholders[key] = out }
        return out
    }
    private fun frameOf(desc: String): ByteArray? {
        val p = desc.split(':')
        val f = (if (p[0] == "lm") Library.items().firstOrNull { it.id == p[1] }?.files?.maxByOrNull { it.size } else Library.file(p[1])) ?: return null
        val exe = Ffmpeg.find("ffmpeg") ?: return null
        val tmp = File.createTempFile("jfthumb", ".jpg")
        try {
            val seek = if (f.size > 50_000_000) "30" else "3"
            val pr = ProcessBuilder(exe.path, "-y", "-v", "error", "-ss", seek, "-i", f.path, "-frames:v", "1", "-vf", "scale=640:-2", tmp.path).redirectErrorStream(true).start()
            if (!pr.waitFor(25, java.util.concurrent.TimeUnit.SECONDS)) { pr.destroyForcibly(); return null }
            return if (tmp.length() > 500) tmp.readBytes() else null
        } finally { tmp.delete() }
    }
    /** A solid-colour PNG written by hand - used when Java has no graphics support on this PC. */
    private fun plainPicture(title: String, wide: Boolean, rgb: Int? = null): ByteArray {
        val w = if (wide) 320 else 200; val h = if (wide) 180 else 300
        val c = rgb ?: Gfx.hsb((Math.abs(title.lowercase().hashCode()) % 360) / 360f, 0.55f, 0.4f)
        val raw = java.io.ByteArrayOutputStream()
        val row = ByteArray(1 + w * 3).also { for (x in 0 until w) { it[1 + x * 3] = (c shr 16).toByte(); it[2 + x * 3] = (c shr 8).toByte(); it[3 + x * 3] = c.toByte() } }
        repeat(h) { raw.write(row) }
        val bo = java.io.ByteArrayOutputStream()
        fun chunk(type: String, data: ByteArray) {
            val d = java.io.DataOutputStream(bo); d.writeInt(data.size)
            val body = type.toByteArray(Charsets.US_ASCII) + data; d.write(body)
            val crc = java.util.zip.CRC32(); crc.update(body); d.writeInt(crc.value.toInt())
        }
        bo.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        chunk("IHDR", java.io.ByteArrayOutputStream().also { val d = java.io.DataOutputStream(it); d.writeInt(w); d.writeInt(h); d.write(byteArrayOf(8, 2, 0, 0, 0)) }.toByteArray())
        val z = java.io.ByteArrayOutputStream(); java.util.zip.DeflaterOutputStream(z).use { it.write(raw.toByteArray()) }
        chunk("IDAT", z.toByteArray()); chunk("IEND", ByteArray(0))
        return bo.toByteArray()
    }
    /** The big Marvel / DC / Disney / Cartoons tile on the Jellyfin home screen. */
    private val brandPics = ConcurrentHashMap<String, ByteArray>()
    private fun brandCard(id: String): ByteArray = brandPics.getOrPut(id) {
        val (c1, c2, label) = when (id) {
            "marvel" -> Triple(0xEC1D24, 0x7A0A10, "MARVEL")
            "dc" -> Triple(0x1E7BFF, 0x06255E, "DC")
            "disney" -> Triple(0x2D4FD6, 0x0B1C63, "Disney")
            else -> Triple(0xFFB300, 0xE8590C, "CARTOONS")
        }
        runCatching { Gfx.brand(640, 360, c1, c2, label, id == "marvel") }.getOrElse { plainPicture(label, true, c1) }
    }
    private fun titleCard(title: String, wide: Boolean): ByteArray = Gfx.titleCard(title, wide)
    private fun libraryPoster(i: JItem): String? = i.poster
}
