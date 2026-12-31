package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.db.ExtRow
import com.cloudstreampc.db.ProgressRow
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.ext.Subtitles
import com.cloudstreampc.ext.Translate
import com.cloudstreampc.media.Ffmpeg
import com.cloudstreampc.media.Library
import com.cloudstreampc.media.MediaCache
import com.cloudstreampc.sources.People
import com.cloudstreampc.media.Transcoder
import com.cloudstreampc.model.*
import com.cloudstreampc.net.Mdns
import com.cloudstreampc.repo.RepositoryManager
import com.cloudstreampc.sources.Meta
import com.cloudstreampc.sources.Stremio
import com.cloudstreampc.util.Utils
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

/** Tells the cache what the player is about to play (title, poster, episode) and tags the proxied links with it. */
private fun tagForCache(call: ApplicationCall, links: List<Link>): List<Link> {
    val cm = call.request.queryParameters["cm"]?.takeIf { it.isNotBlank() && it.length < 4000 } ?: return links
    val meta = runCatching { Utils.json.parseToJsonElement(cm) as JsonObject }.getOrNull() ?: return links
    if (meta["title"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) return links
    val cn = MediaCache.note(meta)
    return links.map { if (it.url.startsWith("/api/proxy?")) it.copy(url = it.url + "&cn=" + cn) else it }
}

object ServerInfo {
    @Volatile var ip: String = "127.0.0.1"
    @Volatile var port: Int = 8787
    val localUrl get() = "http://localhost:$port"
    val lanUrl get() = "http://$ip:$port"
    /** Name requested for <name>.local: saved setting, else CSPC_HOSTNAME, else the computer name. */
    @Volatile var hostName: String = (runCatching { Db.getSetting("hostname") }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: System.getenv("CSPC_HOSTNAME")?.takeIf { it.isNotBlank() } ?: com.cloudstreampc.net.Net.hostName())
    /** Name really in use (what to type). */
    val activeName get() = com.cloudstreampc.net.Mdns.claimedName ?: hostName
    val hostUrl get() = "http://$activeName.local" + (if (port == 80) "" else ":$port")
}

private val slog = LoggerFactory.getLogger("server")
private val EMPTY = JsonObject(emptyMap())

private suspend fun ApplicationCall.respondJson(e: JsonElement, status: HttpStatusCode = HttpStatusCode.OK) =
    respondText(e.toString(), ContentType.Application.Json, status)

private suspend fun ApplicationCall.fail(msg: String, status: HttpStatusCode = HttpStatusCode.BadRequest) =
    respondJson(buildJsonObject { put("ok", false); put("error", msg) }, status)

private inline fun <reified T> enc(v: T): JsonElement = Utils.json.encodeToJsonElement(v)

private fun okJson(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject { put("ok", true); block() }

/** POST bodies are JSON objects (empty body allowed). Query params are accepted as a fallback. */
private class Params(val body: JsonObject, val call: ApplicationCall) {
    fun str(k: String): String? = (body[k] as? JsonPrimitive)?.contentOrNull ?: call.request.queryParameters[k]
    fun int(k: String): Int? = (body[k] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() } ?: call.request.queryParameters[k]?.toIntOrNull()
    fun bool(k: String): Boolean? = (body[k] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() } ?: call.request.queryParameters[k]?.toBooleanStrictOrNull()
}
private suspend fun ApplicationCall.params(): Params {
    val b = runCatching {
        val t = receiveText()
        if (t.isBlank()) EMPTY else (Utils.json.parseToJsonElement(t) as? JsonObject ?: EMPTY)
    }.getOrDefault(EMPTY)
    return Params(b, this)
}

private fun proxyAll() = Db.getSetting("proxyAll") == "true"
private fun pinHash() = Db.getSetting("pin")?.takeIf { it.isNotBlank() }
private val pinExempt = setOf("/api/status", "/api/pin-check", "/api/proxy", "/api/library/file", "/api/cache/file", "/api/sniff/frame", "/api/tube/download/file")   // <video> tags cannot send the PIN header

/** True when the request comes from the PC that runs REFA3Y (folder choosing is only allowed there). */
private fun ApplicationCall.isLocal(): Boolean = runCatching {
    val h = request.local.remoteAddress
    java.net.InetAddress.getByName(h).isLoopbackAddress || h == ServerInfo.ip
}.getOrDefault(false)

private fun ExtRow.toDto(repoNames: Map<Int, String>) = ExtensionDto(
    id, repoId, internalName, name, url, language, Utils.csv(types), Utils.csv(tvTypes), iconUrl, description, version,
    isJs, builtin, enabled, supported = runnable,
    status = if (builtin) "Built-in" else if (isJs) "JavaScript" else if (isDex) "Android plugin (.cs3) — experimental, runs through the DEX bridge" else "Not supported",
    repoName = repoId?.let { repoNames[it] }
)

private fun status(): StatusDto {
    val (total, runnable, enabledRunnable) = Db.extensionCounts()
    return StatusDto(
        app = Utils.APP_NAME, version = Utils.VERSION, ip = ServerInfo.ip, port = ServerInfo.port,
        localUrl = ServerInfo.localUrl, lanUrl = ServerInfo.lanUrl, hostName = ServerInfo.activeName, hostUrl = ServerInfo.hostUrl, pinRequired = pinHash() != null,
        repos = Db.repoCount(), extensions = ExtCounts(total, runnable, enabledRunnable), proxyAll = proxyAll(), mdns = Mdns.active
    )
}

fun Application.module() {
    install(io.ktor.server.websocket.WebSockets) { pingPeriodMillis = 30_000; timeoutMillis = 120_000 }
    // text answers (web UI files, JSON lists, playlists) are sent gzip-compressed: the home page's data shrinks to ~15 %
    install(Compression) {
        gzip { priority = 1.0; minimumSize(600) }
        deflate { priority = 0.5; minimumSize(600) }
        condition { response.headers[HttpHeaders.ContentRange] == null && request.headers[HttpHeaders.Range] == null }
        excludeContentType(ContentType.Video.Any, ContentType.Audio.Any, ContentType.Application.OctetStream, ContentType.Image.PNG, ContentType.Image.JPEG, ContentType.Image.GIF,
            ContentType.Application.Zip, ContentType.Application.GZip, ContentType.parse("image/webp"), ContentType.parse("font/woff2"), ContentType.parse("application/x-subrip"))
    }
    install(io.ktor.server.plugins.conditionalheaders.ConditionalHeaders)
    Admin.install(this)
    Jellyfin.install(this)
    install(ContentNegotiation) { json(Utils.json) }
    install(StatusPages) {
        exception<Throwable> { call, t ->
            slog.warn("Unhandled error on ${call.request.path()}: ${Utils.friendly(t)}")
            if (!call.response.isCommitted) call.fail(Utils.friendly(t), HttpStatusCode.InternalServerError)
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            if (Jellyfin.unmatched(call)) return@status
            if (call.request.path().startsWith("/api/")) call.fail("Unknown endpoint", HttpStatusCode.NotFound)
            else call.respondText("Not found", status = HttpStatusCode.NotFound)
        }
    }

    // PIN guard: every /api/* route except status, pin-check and proxy (a <video> tag can't send headers).
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()
        val hash = pinHash()
        if (hash != null && path.startsWith("/api/") && path !in pinExempt) {
            val given = call.request.headers["X-PIN"] ?: call.request.queryParameters["pin"]
            val jft = call.request.queryParameters["jft"]
            if (jft != null && Jellyfin.tokenOk(jft) && path.startsWith("/api/transcode/")) { /* segment link handed out to a Jellyfin app */ }
            else if (given == null || Utils.sha256(given) != hash) {
                call.fail("PIN required", HttpStatusCode.Unauthorized); finish()
            }
        }
    }

    routing {
        // ------------- status / pin -------------
        get("/api/status") { call.respondJson(enc(status())) }
        get("/api/pin-check") {
            val hash = pinHash()
            val given = call.request.headers["X-PIN"] ?: call.request.queryParameters["pin"]
            val valid = hash == null || (given != null && Utils.sha256(given) == hash)
            call.respondJson(okJson { put("pinRequired", hash != null); put("valid", valid) })
        }
        get("/api/filters") { call.respondJson(okJson { put("filters", enc(ExtensionManager.filters)) }) }

        // ------------- content -------------
        get("/api/home") {
            val filter = call.request.queryParameters["filter"] ?: "all"
            val force = call.request.queryParameters["refresh"] == "1"
            val group = call.request.queryParameters["group"]
            val onlyParam = call.request.queryParameters["only"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            val only = if (onlyParam != null) onlyParam else when (group) { "anime" -> com.cloudstreampc.repo.RepositoryManager.animeNames(); else -> null }
            val (list, cached) = ExtensionManager.home(filter, force, only)
            call.respondJson(okJson { put("filter", filter); put("cached", cached); put("providers", enc(list)) })
        }
        get("/api/groups") { call.respondJson(okJson {
            put("anime", JsonArray(com.cloudstreampc.repo.RepositoryManager.animeNames().filter { n -> Db.enabledJsExtensions().any { it.internalName == n } }.sorted().map { JsonPrimitive(it) }))
        }) }
        // newest releases of a year ("Recently added") and anime lists
        get("/api/recent") {
            val q = call.request.queryParameters
            val type = q["type"] ?: "movie"; val year = q["year"]?.toIntOrNull() ?: java.time.LocalDate.now().year
            val skip = q["skip"]?.toIntOrNull() ?: 0; val limit = (q["limit"]?.toIntOrNull() ?: 60).coerceIn(1, 200)
            val all = com.cloudstreampc.sources.Discover.recent(type, year)
            call.respondJson(okJson { put("year", year); put("type", type); put("total", all.size); put("items", JsonArray(all.drop(skip).take(limit))) })
        }
        get("/api/catalog") {   // Cinemeta lists: kind = top (popular) | imdbRating (best rated), optional genre
            val q = call.request.queryParameters
            val kind = if (q["kind"] == "imdbRating") "imdbRating" else "top"
            val items = com.cloudstreampc.sources.Meta.catalog(q["type"] ?: "movie", q["skip"]?.toIntOrNull() ?: 0, q["genre"], kind)
            call.respondJson(okJson { put("items", JsonArray(items)) })
        }
        get("/api/anime") {
            val list = call.request.queryParameters["list"] ?: "trending"; val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
            val items = try { withContext(Dispatchers.IO) { com.cloudstreampc.sources.Discover.anime(list, page) } } catch (t: Throwable) { return@get call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
            call.respondJson(okJson { put("list", list); put("lists", buildJsonObject { com.cloudstreampc.sources.Discover.ANIME_LISTS.forEach { (k, v) -> put(k, v.first) } }); put("items", JsonArray(items)) })
        }
        get("/api/search") {
            val q = call.request.queryParameters["q"]?.trim().orEmpty()
            if (q.isEmpty()) return@get call.fail("Type something to search for")
            val filter = call.request.queryParameters["filter"] ?: "all"
            val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
            val res = ExtensionManager.searchCached(q, filter, page, call.request.queryParameters["ext"]?.takeIf { it.isNotBlank() })
            withContext(Dispatchers.IO) { Db.addHistory("search", null, null, q, filter, null) }
            call.respondJson(okJson { put("query", q); put("filter", filter); put("page", page); put("cached", res.cached); put("providers", enc(res.groups)) })
        }
        get("/api/load") {
            val ext = call.request.queryParameters["ext"]; val url = call.request.queryParameters["url"]
            if (ext.isNullOrBlank() || url.isNullOrBlank()) return@get call.fail("ext and url are required")
            val (row, res) = try { ExtensionManager.load(ext, url) } catch (e: NoSuchElementException) { return@get call.fail(e.message ?: "not found", HttpStatusCode.NotFound) }
            withContext(Dispatchers.IO) { Db.addHistory("view", row.name, row.internalName, res.title, url, res.poster) }
            call.respondJson(okJson { put("details", enc(res)) })
        }
        get("/api/links") {
            val ext = call.request.queryParameters["ext"]; val data = call.request.queryParameters["data"]
            if (ext.isNullOrBlank() || data == null) return@get call.fail("ext and data are required")
            if (ext == "library") {   // data = <file id> of your library, or cache:<key> of a saved video
                val port = ServerInfo.port
                val (path, name) = if (data.startsWith("cache:")) {
                    val c = MediaCache.file(data.removePrefix("cache:")) ?: return@get call.fail("That saved video is gone", HttpStatusCode.NotFound)
                    "/api/cache/file?key=${c.first.key}" to c.first.name
                } else {
                    val f = Library.file(data) ?: return@get call.fail("That file is no longer in the library", HttpStatusCode.NotFound)
                    "/api/library/file?id=${f.id}" to f.displayName
                }
                val link = Link(url = path, direct = "http://127.0.0.1:$port$path", quality = "Original", name = name, type = "video", proxied = false)
                return@get call.respondJson(okJson { put("provider", "My Library"); put("count", 1); put("links", enc(listOf(link))); put("subtitles", enc(emptyList<RawSub>())) })
            }
            if (ext == "embed:auto") {   // all good servers at once, the fastest working stream wins
                val won = try { withContext(Dispatchers.IO) { kotlinx.coroutines.runInterruptible { com.cloudstreampc.sources.Embeds.race(data) } } }
                    catch (c: kotlinx.coroutines.CancellationException) { throw c }
                    catch (t: Throwable) { return@get call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
                    ?: return@get call.fail("No server gave a stream for this title this time. They may be blocking automated browsers, or have no copy of it.", HttpStatusCode.BadGateway)
                val pa = proxyAll()
                return@get call.respondJson(okJson { put("provider", "embed:" + won.id); put("count", won.links.size); put("links", enc(tagForCache(call, won.links.map { Proxy.wrap(it, pa) }))); put("subtitles", enc(emptyList<RawSub>())) })
            }
            if (ext.startsWith("embed:")) {   // data = type|imdb|tmdb|season|episode - the hidden browser finds the real stream
                val links = try { withContext(Dispatchers.IO) { com.cloudstreampc.sources.Embeds.resolve(ext.removePrefix("embed:"), data) } }
                    catch (e: NoSuchElementException) { return@get call.fail(e.message ?: "not found", HttpStatusCode.NotFound) }
                    catch (t: Throwable) { return@get call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
                val pa = proxyAll()
                return@get call.respondJson(okJson { put("provider", ext); put("count", links.size); put("links", enc(tagForCache(call, links.map { Proxy.wrap(it, pa) }))); put("subtitles", enc(emptyList<RawSub>())) })
            }
            if (ext.startsWith("stremio:")) {   // data = "movie|tt0133093" or "series|tt0944947:1:2"
                val (type, id) = data.split('|', limit = 2).let { (it.getOrNull(0) ?: "movie") to (it.getOrNull(1) ?: "") }
                val (raw, torrents) = try { Stremio.streams(ext.removePrefix("stremio:"), type, id) }
                    catch (e: NoSuchElementException) { return@get call.fail(e.message ?: "not found", HttpStatusCode.NotFound) }
                    catch (t: Throwable) { return@get call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
                if (raw.isEmpty()) return@get call.fail(if (torrents > 0) "This addon only found $torrents torrent stream(s). Torrents need a debrid service: configure the addon on its own web page (it gives you a link with your debrid key in it) and add that link in Repositories." else "This addon has no streams for this title. Torrent addons (Torrentio, MediaFusion) only return streams once they are set up with a debrid service on their own web page.")
                val pa = proxyAll()
                val links = tagForCache(call, raw.map { Proxy.wrap(it, pa) })
                return@get call.respondJson(okJson { put("provider", ext); put("count", links.size); put("links", enc(links)); put("subtitles", enc(emptyList<RawSub>())) })
            }
            val (row, raw, subs) = try { ExtensionManager.links(ext, data) } catch (e: NoSuchElementException) { return@get call.fail(e.message ?: "not found", HttpStatusCode.NotFound) }
            val pa = proxyAll()
            val links = raw.filter { it.url.startsWith("http://") || it.url.startsWith("https://") }.map { Proxy.wrap(it, pa) }.let { tagForCache(call, it) }
            val title = call.request.queryParameters["title"]?.takeIf { it.isNotBlank() } ?: row.name
            withContext(Dispatchers.IO) {
                Db.addHistory("play", row.name, row.internalName, title, call.request.queryParameters["url"] ?: data, call.request.queryParameters["poster"])
            }
            call.respondJson(okJson { put("provider", row.name); put("count", links.size); put("links", enc(links)); put("subtitles", enc(subs)) })
        }
        // ------------- title information + Stremio addons -------------
        get("/api/meta/search") {
            val q = call.request.queryParameters["q"]?.trim().orEmpty()
            if (q.isEmpty()) return@get call.fail("q is required")
            val found = Meta.search(q)
            call.respondJson(okJson { put("results", found) })
        }
        get("/api/meta") {
            val imdb = call.request.queryParameters["imdb"].orEmpty()
            if (!Regex("tt\\d{5,10}").matches(imdb)) return@get call.fail("a valid imdb id is required")
            val m = Meta.meta(call.request.queryParameters["type"] ?: "movie", imdb) ?: return@get call.fail("No details found for this title", HttpStatusCode.NotFound)
            call.respondJson(okJson { put("meta", m) })
        }
        get("/api/addons") { val addons = withContext(Dispatchers.IO) { Stremio.list() }
            call.respondJson(okJson { put("addons", enc(addons)) }) }
        post("/api/addons/toggle") {
            val p = call.params(); val id = p.str("id"); val en = p.bool("enabled")
            if (id == null || en == null) return@post call.fail("id and enabled are required")
            withContext(Dispatchers.IO) { Stremio.setEnabled(id, en) }; call.respondJson(okJson { })
        }
        post("/api/addons/remove") {
            val id = call.params().str("id") ?: return@post call.fail("id is required")
            withContext(Dispatchers.IO) { Stremio.remove(id) }; call.respondJson(okJson { })
        }
        // one box for everything: a Stremio addon link or a CloudStream repository link
        post("/api/sources/add") {
            val url = call.params().str("url")?.trim()
            if (url.isNullOrEmpty()) return@post call.fail("Please paste a link")
            try {
                if (Stremio.isAddon(url)) {
                    val a = Stremio.add(url)
                    return@post call.respondJson(okJson { put("kind", "addon"); put("name", a.name) })
                }
                val (id, res) = withContext(Dispatchers.IO) { RepositoryManager.add(url) }
                call.respondJson(okJson { put("kind", "repo"); put("id", id); put("count", res.count); put("jsCount", res.jsCount); put("dexCount", res.dexCount); put("name", res.name) })
            } catch (t: Throwable) { call.fail(Utils.friendly(t)) }
        }
        // ------------- built-in captions -------------
        get("/api/subtitles/search") {
            val q = call.request.queryParameters["q"]?.trim().orEmpty()
            if (q.isBlank()) return@get call.fail("q is required")
            val langs = (call.request.queryParameters["langs"] ?: "en,ar").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val year = call.request.queryParameters["year"]?.toIntOrNull()
            val season = call.request.queryParameters["season"]?.toIntOrNull()
            val episode = call.request.queryParameters["episode"]?.toIntOrNull()
            val res = withContext(Dispatchers.IO) { Subtitles.search(q, year, season, episode, langs) }
            call.respondJson(okJson {
                put("query", Subtitles.clean(q))
                put("results", buildJsonArray {
                    res.forEach { r -> add(buildJsonObject {
                        put("lang", r.lang); put("label", r.label); put("downloads", r.downloads); put("hi", r.hearingImpaired)
                        put("source", r.source); put("url", r.url); put("enc", r.encoding)
                    }) }
                })
            })
        }
        get("/api/subtitles/file") {
            val url = call.request.queryParameters["url"]
            if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) return@get call.fail("valid url is required")
            val vtt = try {
                withContext(Dispatchers.IO) { Subtitles.fetchAsVtt(url, call.request.queryParameters["enc"], call.request.queryParameters["lang"]) }
            } catch (t: Throwable) { return@get call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
            call.respondText(vtt, ContentType.parse("text/vtt; charset=utf-8"))
        }
        post("/api/translate") {
            val arr = (call.params().body["texts"] as? JsonArray)?.take(60).orEmpty()
            val texts = arr.map { ((it as? JsonPrimitive)?.contentOrNull ?: "").take(4000) }
            val out = withContext(Dispatchers.IO) { Translate.translate(texts) }
            call.respondJson(okJson { put("translations", buildJsonArray { out.forEach { add(it) } }) })
        }
        get("/api/proxy") { Proxy.handle(call) }

        // ------------- compatibility mode: convert MKV / HEVC / Dolby / DTS to H.264 + AAC on the fly -------------
        get("/api/transcode/status") {
            call.respondJson(okJson { put("ffmpeg", Ffmpeg.available); put("installing", Ffmpeg.installing); put("progress", Ffmpeg.progress); Ffmpeg.error?.takeIf { !Ffmpeg.available }?.let { put("error", it) } })
        }
        post("/api/transcode/install") {
            Ffmpeg.installAsync()
            call.respondJson(okJson { put("ffmpeg", Ffmpeg.available); put("installing", Ffmpeg.installing) })
        }
        get("/api/transcode/playlist.m3u8") {
            val url = call.request.queryParameters["url"].orEmpty()
            if (!(url.startsWith("http://") || url.startsWith("https://"))) return@get call.fail("missing or invalid url")
            if (!Ffmpeg.available) return@get call.fail("ffmpeg is not installed yet", HttpStatusCode.FailedDependency)
            val h = call.request.queryParameters["h"].orEmpty()
            val q = call.request.queryParameters["q"]?.toIntOrNull() ?: 1080
            try {
                val text = Transcoder.playlist(url, Proxy.decodeHeaders(h), h, q, call.request.queryParameters["pin"])
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.respondText(text, ContentType.parse("application/vnd.apple.mpegurl"))
            } catch (t: Throwable) { slog.warn("transcode playlist: ${Utils.friendly(t)}"); call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
        }
        get("/api/transcode/seg") {
            val url = call.request.queryParameters["url"].orEmpty()
            val n = call.request.queryParameters["n"]?.toIntOrNull() ?: return@get call.fail("missing n")
            val q = call.request.queryParameters["q"]?.toIntOrNull() ?: 1080
            if (!(url.startsWith("http://") || url.startsWith("https://")) || n < 0) return@get call.fail("missing or invalid url")
            try {
                val f = Transcoder.segment(url, Proxy.decodeHeaders(call.request.queryParameters["h"]), q, n)
                call.response.header(HttpHeaders.CacheControl, "max-age=3600")
                call.respondBytes(withContext(Dispatchers.IO) { f.readBytes() }, ContentType.parse("video/mp2t"))
            } catch (t: kotlinx.coroutines.CancellationException) { throw t
            } catch (t: Throwable) { slog.warn("transcode segment $n: ${Utils.friendly(t)}"); call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
        }

        // ------------- scraper health (player Sources menu) -------------
        get("/api/health") {
            call.respondJson(okJson { put("sources", ExtensionManager.health()) })
        }

        // ------------- extensions admin -------------
        get("/api/extensions") {
            val names = Db.repos().associate { it.id to it.name }
            call.respondJson(okJson { put("extensions", enc(Db.extensions().map { it.toDto(names) })) })
        }
        post("/api/extensions/toggle") {
            val p = call.params(); val id = p.int("id"); val en = p.bool("enabled")
            if (id == null || en == null) return@post call.fail("id and enabled are required")
            val e = Db.extension(id) ?: return@post call.fail("Unknown extension", HttpStatusCode.NotFound)
            if (!e.runnable) return@post call.fail("This file type is not supported")
            withContext(Dispatchers.IO) { Db.setExtensionEnabled(id, en); ExtensionManager.drop(id) }
            if (en) ExtensionManager.warmUp(id)
            call.respondJson(okJson { put("id", id); put("enabled", en) })
        }
        post("/api/extensions/reload") {
            val id = call.params().int("id") ?: return@post call.fail("id is required")
            val err = ExtensionManager.reload(id)
            call.respondJson(buildJsonObject { put("ok", err == null); if (err != null) put("error", err) })
        }
        post("/api/extensions/reload-all") {
            withContext(Dispatchers.IO) { ExtensionManager.dropAll() }
            call.respondJson(okJson { put("message", "All extensions will reload on next use") })
        }

        // ------------- repos admin -------------
        get("/api/repos") {
            val exts = Db.extensions().filter { it.repoId != null }.groupBy { it.repoId!! }
            val list = Db.repos().map { r ->
                RepoDto(r.id, r.name, r.url, r.enabled, r.lastUpdated, exts[r.id]?.size ?: 0, exts[r.id]?.count { it.isJs } ?: 0, RepositoryManager.lastError(r.id), exts[r.id]?.count { it.isDex } ?: 0)
            }
            call.respondJson(okJson { put("repos", enc(list)) })
        }
        post("/api/repos/add") {
            val url = call.params().str("url")?.trim()
            if (url.isNullOrEmpty()) return@post call.fail("Please paste a repository URL")
            try {
                val (id, res) = withContext(Dispatchers.IO) { RepositoryManager.add(url) }
                call.respondJson(okJson { put("id", id); put("count", res.count); put("jsCount", res.jsCount); put("dexCount", res.dexCount); put("name", res.name) })
            } catch (t: Throwable) { call.fail(Utils.friendly(t)) }
        }
        post("/api/repos/refresh") {
            val id = call.params().int("id")
            val results = if (id == null) RepositoryManager.refreshAll() else {
                val r = Db.repo(id) ?: return@post call.fail("Unknown repository", HttpStatusCode.NotFound)
                withContext(Dispatchers.IO) { listOf(RepositoryManager.refresh(r)) }
            }
            call.respondJson(okJson {
                put("results", buildJsonArray {
                    results.forEach { r ->
                        add(buildJsonObject {
                            put("id", r.repoId); put("name", r.name); put("ok", r.ok); put("count", r.count); put("jsCount", r.jsCount); put("dexCount", r.dexCount)
                            r.error?.let { put("error", it) }
                        })
                    }
                })
            })
        }
        post("/api/repos/toggle") {
            val p = call.params(); val id = p.int("id"); val en = p.bool("enabled")
            if (id == null || en == null) return@post call.fail("id and enabled are required")
            withContext(Dispatchers.IO) { RepositoryManager.toggle(id, en) }
            call.respondJson(okJson { put("id", id); put("enabled", en) })
        }
        post("/api/repos/remove") {
            val id = call.params().int("id") ?: return@post call.fail("id is required")
            withContext(Dispatchers.IO) { RepositoryManager.remove(id) }
            call.respondJson(okJson { put("id", id) })
        }

        // ------------- history -------------
        get("/api/history") {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            val rows = withContext(Dispatchers.IO) { Db.history(limit) }.map { HistoryDto(it.id, it.kind, it.extName, it.extInternal, it.title, it.url, it.poster, it.createdAt) }
            call.respondJson(okJson { put("history", enc(rows)) })
        }
        post("/api/history/clear") { withContext(Dispatchers.IO) { Db.clearHistory() }; call.respondJson(okJson { }) }

        // ------------- continue watching -------------
        get("/api/progress") {
            val rows = withContext(Dispatchers.IO) { Db.progressList(call.request.queryParameters["limit"]?.toIntOrNull() ?: 15) }
            call.respondJson(okJson {
                put("items", enc(rows.map { ProgressDto(it.key, it.ext, it.url, it.title, it.epName, it.poster, it.positionMs, it.durationMs, it.updatedAt, it.state) }))
            })
        }
        get("/api/progress/get") {
            val ext = call.request.queryParameters["ext"].orEmpty(); val url = call.request.queryParameters["url"].orEmpty()
            val data = call.request.queryParameters["data"].orEmpty()
            val (pos, dur) = withContext(Dispatchers.IO) {
                val ep = Db.epProgress(ext, data)
                if (ep != null) (if (ep.finished) 0L else ep.positionMs) to ep.durationMs
                else {
                    val r = Db.progress(Utils.sha256("$ext|$url").take(32))
                    if (r != null && r.data == data) r.positionMs to r.durationMs else 0L to 0L
                }
            }
            call.respondJson(okJson { put("positionMs", pos); put("durationMs", dur) })
        }
        // progress for a whole episode list at once: body {items:[{ext,data}]} -> items[i] = {positionMs,durationMs,finished} or null
        post("/api/progress/episodes") {
            val items = (call.params().body["items"] as? JsonArray)?.take(500).orEmpty()
            val rows = withContext(Dispatchers.IO) {
                items.map { e ->
                    val o = e as? JsonObject
                    val ext = o?.get("ext").let { (it as? JsonPrimitive)?.contentOrNull }; val data = o?.get("data").let { (it as? JsonPrimitive)?.contentOrNull }
                    if (ext == null || data == null) null else Db.epProgress(ext, data)
                }
            }
            call.respondJson(okJson {
                put("items", buildJsonArray { rows.forEach { r -> if (r == null) add(JsonNull) else add(buildJsonObject { put("positionMs", r.positionMs); put("durationMs", r.durationMs); put("finished", r.finished) }) } })
            })
        }
        post("/api/progress") {
            val p = call.params()
            val ext = p.str("ext"); val url = p.str("url"); val data = p.str("data"); val title = p.str("title"); val state = p.str("state")
            if (ext.isNullOrBlank() || url == null || data == null || title.isNullOrBlank() || state.isNullOrBlank()) return@post call.fail("ext, url, data, title and state are required")
            val pos = ((p.str("position")?.toDoubleOrNull() ?: 0.0) * 1000).toLong().coerceAtLeast(0)
            val dur = ((p.str("duration")?.toDoubleOrNull() ?: 0.0) * 1000).toLong().coerceAtLeast(0)
            val keep = p.bool("keep") == true
            val key = Utils.sha256("$ext|$url").take(32)
            val finished = dur > 0 && (pos >= dur * 0.95 || dur - pos < 20_000)
            if (!finished) Admin.reportWeb(call, title, p.str("epName"), ext, state, pos, dur)
            withContext(Dispatchers.IO) {
                if (dur > 0 && (pos >= 5_000 || finished) && !(keep && pos == 0L)) Db.saveEpProgress(ext, data, if (finished) dur else pos, dur, finished)
                when {
                    finished && !keep -> Db.deleteProgress(key)
                    pos < 5_000 && !keep -> Unit   // just opened; not worth remembering yet
                    else -> Db.saveProgress(ProgressRow(key, ext, url, title, p.str("epName"), p.str("poster"), data, state, pos, dur, System.currentTimeMillis()))
                }
            }
            call.respondJson(okJson { put("key", key); put("finished", finished) })
        }
        post("/api/progress/remove") {
            val key = call.params().str("key") ?: return@post call.fail("key is required")
            withContext(Dispatchers.IO) { Db.deleteProgress(key) }
            call.respondJson(okJson { })
        }

        // ------------- watch later -------------
        get("/api/watchlater") {
            val rows = withContext(Dispatchers.IO) { Db.watchLaterList() }
            call.respondJson(okJson {
                put("items", buildJsonArray { rows.forEach { r -> add(buildJsonObject {
                    put("key", r.key); put("title", r.title); put("poster", r.poster ?: ""); put("kind", r.kind); put("payload", r.payload); put("addedAt", r.addedAt)
                }) } })
            })
        }
        post("/api/watchlater/add") {
            val p = call.params()
            val key = p.str("key"); val title = p.str("title"); val kind = p.str("kind"); val payload = p.str("payload")
            if (key.isNullOrBlank() || title.isNullOrBlank() || kind.isNullOrBlank() || payload.isNullOrBlank()) return@post call.fail("key, title, kind and payload are required")
            withContext(Dispatchers.IO) { Db.watchLaterAdd(Db.WatchRow(key.take(64), title, p.str("poster"), kind, payload, System.currentTimeMillis())) }
            call.respondJson(okJson { put("key", key) })
        }
        post("/api/watchlater/remove") {
            val key = call.params().str("key") ?: return@post call.fail("key is required")
            withContext(Dispatchers.IO) { Db.watchLaterRemove(key) }
            call.respondJson(okJson { })
        }

        // ------------- settings -------------
        get("/api/settings") {
            call.respondJson(okJson {
                put("pinRequired", pinHash() != null); put("proxyAll", proxyAll())
                put("lanUrl", ServerInfo.lanUrl); put("localUrl", ServerInfo.localUrl); put("hostUrl", ServerInfo.hostUrl)
                put("hostName", ServerInfo.hostName); put("activeName", ServerInfo.activeName)
                put("computerName", com.cloudstreampc.net.Net.hostName()); put("mdnsActive", Mdns.active); put("mdnsNote", Mdns.note)
            })
        }
        post("/api/settings/pin") {
            val pin = call.params().str("pin")?.trim().orEmpty()
            withContext(Dispatchers.IO) { if (pin.isEmpty()) Db.removeSetting("pin") else Db.setSetting("pin", Utils.sha256(pin)) }
            call.respondJson(okJson { put("pinRequired", pin.isNotEmpty()) })
        }
        post("/api/settings/hostname") {
            val raw = call.params().str("name")?.trim()?.lowercase().orEmpty().removeSuffix(".local")
            if (raw.isNotEmpty() && !Regex("[a-z0-9]([a-z0-9-]{0,40}[a-z0-9])?").matches(raw))
                return@post call.fail("Use only letters, numbers and dashes (for example: youssef or living-room-pc)")
            val name = raw.ifEmpty { System.getenv("CSPC_HOSTNAME")?.takeIf { it.isNotBlank() } ?: com.cloudstreampc.net.Net.hostName() }
            withContext(Dispatchers.IO) { if (raw.isEmpty()) Db.removeSetting("hostname") else Db.setSetting("hostname", raw) }
            ServerInfo.hostName = name
            Mdns.start(ServerInfo.ip, ServerInfo.port, name)
            call.respondJson(okJson { put("hostName", name) })
        }
        post("/api/settings/proxy-all") {
            val v = call.params().bool("proxyAll") ?: return@post call.fail("proxyAll (true/false) is required")
            withContext(Dispatchers.IO) { Db.setSetting("proxyAll", v.toString()) }
            call.respondJson(okJson { put("proxyAll", v) })
        }

        // ------------- page the hidden browser loads: the embed inside an iframe, like on a real site -------------
        get("/api/sniff/frame") {
            if (!call.isLocal()) return@get call.fail("Local only", HttpStatusCode.Forbidden)
            val u = call.request.queryParameters["u"].orEmpty()
            if (!(u.startsWith("https://") || u.startsWith("http://"))) return@get call.fail("bad url")
            val esc = u.replace("&", "&amp;").replace("\"", "&quot;")
            call.respondText("<!doctype html><html><head><meta name=\"referrer\" content=\"origin\"></head><body style=\"margin:0;background:#000\"><iframe src=\"$esc\" style=\"width:100vw;height:100vh;border:0\" allow=\"autoplay; fullscreen; encrypted-media\" allowfullscreen referrerpolicy=\"origin\"></iframe></body></html>", ContentType.Text.Html)
        }
        get("/api/jellyfin") { call.respondJson(okJson { put("info", Jellyfin.info()) }) }
        // Windows only: ask (UAC prompt on the PC) for firewall rules so phones and TVs can reach REFA3Y and Jellyfin
        post("/api/jellyfin/firewall") {
            if (!call.isLocal()) return@post call.fail("Do this on the PC that runs REFA3Y (" + ServerInfo.localUrl + "). Windows needs to ask for permission on that screen.", HttpStatusCode.Forbidden)
            if (!System.getProperty("os.name").orEmpty().contains("Windows", true)) return@post call.fail("This button is for Windows. On this system open TCP ports ${ServerInfo.port} and 8096 (and UDP 7359) in your firewall.")
            val ports = "${ServerInfo.port},8096"
            val inner = "netsh advfirewall firewall delete rule name=\"REFA3Y\" & netsh advfirewall firewall delete rule name=\"REFA3Y discovery\" & " +
                "netsh advfirewall firewall add rule name=\"REFA3Y\" dir=in action=allow protocol=TCP localport=$ports profile=any & " +
                "netsh advfirewall firewall add rule name=\"REFA3Y discovery\" dir=in action=allow protocol=UDP localport=7359 profile=any"
            val ps = "Start-Process -FilePath cmd.exe -ArgumentList '/c', '" + inner.replace("'", "''") + "' -Verb RunAs -WindowStyle Hidden"
            val ok = withContext(Dispatchers.IO) { runCatching { ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps).redirectErrorStream(true).start().waitFor(20, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false) }
            call.respondJson(okJson { put("message", if (ok) "Windows is asking for permission - click Yes. Then try the Jellyfin app again." else "Could not start the permission request. Open a command prompt as administrator and run: netsh advfirewall firewall add rule name=REFA3Y dir=in action=allow protocol=TCP localport=$ports profile=any") })
        }
        post("/api/embeds/prewarm") {   // a title page was opened: start looking for its stream now, so Play is quick
            val data = call.params().str("data").orEmpty()
            if (data.count { it == '|' } >= 4) com.cloudstreampc.sources.Embeds.prewarm(data)
            call.respondJson(okJson { })
        }
        get("/api/embeds/progress") {   // which servers are being asked, for the "Finding the stream…" line
            val data = call.request.queryParameters["data"].orEmpty()
            call.respondJson(okJson { put("servers", JsonArray(com.cloudstreampc.sources.Embeds.progressOf(data).map { (id, st) -> buildJsonObject { put("id", id); put("name", com.cloudstreampc.sources.Embeds.nameOf(id)); put("state", st) } })) })
        }
        get("/api/embeds/status") { call.respondJson(okJson { put("browser", com.cloudstreampc.media.BrowserSniffer.browserPath().orEmpty()) }) }

        // ------------- people photos -------------
        get("/api/people") {
            val names = call.request.queryParameters["names"].orEmpty().split('|')
            val people = People.cast(names)
            call.respondJson(okJson {
                put("people", buildJsonObject { people.forEach { (k, v) -> put(k, v) } })
                put("photos", buildJsonObject { people.forEach { (k, v) -> (v["photo"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { put(k, it) } } })
            })
        }
        get("/api/cast") {
            val imdb = call.request.queryParameters["imdb"].orEmpty()
            val r = People.titleCast(imdb)
            call.respondJson(okJson { if (r != null) put("info", r) })
        }
        get("/api/person") {
            val id = call.request.queryParameters["id"]; val name = call.request.queryParameters["name"]
            if (id.isNullOrBlank() && name.isNullOrBlank()) return@get call.fail("id or name is required")
            val r = try { People.person(id, name) } catch (t: Throwable) { return@get call.fail(Utils.friendly(t), HttpStatusCode.BadGateway) }
            call.respondJson(okJson { put("person", r) })
        }

        // ------------- folder chooser (only from the PC itself) -------------
        get("/api/fs/list") {
            if (!call.isLocal()) return@get call.fail("Folders can only be chosen on the PC that runs REFA3Y. Open it there (" + ServerInfo.localUrl + ").", HttpStatusCode.Forbidden)
            val r = try { withContext(Dispatchers.IO) { Library.browse(call.request.queryParameters["path"]) } } catch (e: IllegalArgumentException) { return@get call.fail(e.message ?: "bad folder") }
            call.respondJson(JsonObject(r + ("ok" to JsonPrimitive(true))))
        }

        // ------------- my library (your own videos) -------------
        get("/api/library") { call.respondJson(JsonObject(Library.toJson() + ("ok" to JsonPrimitive(true)))) }
        post("/api/library/folders/add") {
            if (!call.isLocal()) return@post call.fail("Add folders on the PC that runs REFA3Y (" + ServerInfo.localUrl + ").", HttpStatusCode.Forbidden)
            val path = call.params().str("path").orEmpty()
            try { withContext(Dispatchers.IO) { Library.addFolder(path) } } catch (e: IllegalArgumentException) { return@post call.fail(e.message ?: "bad folder") }
            call.respondJson(JsonObject(Library.toJson() + ("ok" to JsonPrimitive(true))))
        }
        post("/api/library/folders/remove") {
            if (!call.isLocal()) return@post call.fail("Change folders on the PC that runs REFA3Y.", HttpStatusCode.Forbidden)
            withContext(Dispatchers.IO) { Library.removeFolder(call.params().str("path").orEmpty()) }
            call.respondJson(JsonObject(Library.toJson() + ("ok" to JsonPrimitive(true))))
        }
        post("/api/library/rescan") { Library.scan(); call.respondJson(JsonObject(Library.toJson() + ("ok" to JsonPrimitive(true)))) }
        get("/api/library/file") {
            val f = Library.file(call.request.queryParameters["id"].orEmpty()) ?: return@get call.fail("Not found", HttpStatusCode.NotFound)
            val file = java.io.File(f.path)
            if (!file.isFile) return@get call.fail("The file is missing on the PC", HttpStatusCode.NotFound)
            FileServe.serve(call, file, FileServe.typeOf(f.displayName))
        }

        // ------------- video cache -------------
        get("/api/cache") {
            call.respondJson(okJson {
                put("enabled", MediaCache.enabled); put("limitGb", MediaCache.limitGb); put("limits", enc(MediaCache.LIMITS_GB))
                put("dir", MediaCache.dir.absolutePath); put("defaultDir", MediaCache.defaultDir.absolutePath); put("customDir", Db.getSetting("cacheDir").orEmpty().isNotBlank())
                put("used", MediaCache.used()); put("free", MediaCache.freeSpace()); put("entries", MediaCache.list())
            })
        }
        post("/api/cache/settings") {
            val p = call.params()
            var removed = 0; var note = ""
            try {
                withContext(Dispatchers.IO) {
                    p.bool("enabled")?.let { MediaCache.setEnabled(it) }
                    p.int("limitGb")?.let { removed += MediaCache.setLimit(it) }
                    p.str("dir")?.let {
                        if (!call.isLocal()) throw IllegalArgumentException("The cache folder can only be changed on the PC that runs REFA3Y.")
                        MediaCache.setDir(it)
                        note = "New folder in use. Videos saved in the old folder stay there and are no longer counted."
                    }
                }
            } catch (e: IllegalArgumentException) { return@post call.fail(e.message ?: "bad value") }
            call.respondJson(okJson { put("removed", removed); put("note", note) })
        }
        post("/api/cache/delete") { withContext(Dispatchers.IO) { MediaCache.delete(call.params().str("key").orEmpty()) }; Library.scan(); call.respondJson(okJson { }) }
        post("/api/cache/clear") { withContext(Dispatchers.IO) { MediaCache.clear() }; Library.scan(); call.respondJson(okJson { }) }
        get("/api/cache/file") {
            val (e, file) = MediaCache.file(call.request.queryParameters["key"].orEmpty()) ?: return@get call.fail("Not found", HttpStatusCode.NotFound)
            e.lastUsed = System.currentTimeMillis()
            FileServe.serve(call, file, io.ktor.http.ContentType.parse(e.type), e.total)
        }

        // unknown /api/* (any method)
        get("/api/tube/channels") { call.respondJson(okJson { Tube.listChannels().forEach { (k, v) -> put(k, v) } }) }
        post("/api/tube/channels/add") {
            val input = call.params().str("input").orEmpty()
            try {
                val r = withContext(Dispatchers.IO) { Tube.addChannel(input) }
                call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
            } catch (e: Exception) { call.fail(e.message ?: "Could not add that channel") }
        }
        post("/api/tube/channels/remove") {
            val id = call.params().str("id").orEmpty()
            val r = withContext(Dispatchers.IO) { Tube.removeChannel(id) }
            call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
        }
        get("/api/tube/feed") {
            val force = call.request.queryParameters["refresh"] == "1"
            val r = withContext(Dispatchers.IO) { Tube.feedAll(force) }
            call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
        }
        get("/api/tube/catalog") {
            try {
                val r = withContext(Dispatchers.IO) { TubeV2.catalog(
                    call.request.queryParameters["channel"].orEmpty(),
                    call.request.queryParameters["tab"] ?: "videos",
                    call.request.queryParameters["page"],
                    call.request.queryParameters["refresh"] == "1") }
                call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
            } catch (e: Exception) { call.fail(e.message ?: "Could not load channel catalog") }
        }
        get("/api/tube/playlist") {
            try {
                val r = withContext(Dispatchers.IO) { TubeV2.playlist(
                    call.request.queryParameters["id"].orEmpty(),
                    call.request.queryParameters["page"],
                    call.request.queryParameters["refresh"] == "1") }
                call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
            } catch (e: Exception) { call.fail(e.message ?: "Could not load playlist") }
        }
        get("/api/tube/stream") {
            try {
                val r = withContext(Dispatchers.IO) { TubeV2.stream(
                    call.request.queryParameters["id"].orEmpty(),
                    call.request.queryParameters["refresh"] == "1") }
                call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
            } catch (e: Exception) { call.fail(e.message ?: "Could not load stream") }
        }
        post("/api/tube/download") {
            val p = call.params()
            val r = withContext(Dispatchers.IO) { TubeV2.startDownload(p.str("id").orEmpty(), p.str("title").orEmpty()) }
            call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
        }
        get("/api/tube/download/status") {
            val r = TubeV2.downloadStatus(call.request.queryParameters["id"].orEmpty())
            call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
        }
        get("/api/tube/downloads") {
            val r = TubeV2.downloads()
            call.respondJson(okJson { r.forEach { (k, v) -> put(k, v) } })
        }
        get("/api/tube/download/file") {
            val got = TubeV2.downloadFileAndName(call.request.queryParameters["id"].orEmpty())
            if (got == null) call.fail("Not downloaded yet", HttpStatusCode.NotFound)
            else {
                // inline + Range for instant playback/seeking; ?download=1 saves the file instead
                val disp = if (call.request.queryParameters["download"] == "1") "attachment" else "inline"
                call.response.headers.append(HttpHeaders.ContentDisposition, disp + "; filename=\"" + got.second.replace("\"", "") + "\"")
                FileServe.serve(call, got.first, FileServe.typeOf(got.first.name))
            }
        }
        route("/api/{...}") { handle { call.fail("Unknown endpoint", HttpStatusCode.NotFound) } }

        // ------------- web UI -------------
        (System.getenv("CSPC_WEB")?.takeIf { java.io.File(it).isDirectory }?.let { java.io.File(it) } ?: com.cloudstreampc.util.Platform.webDir)?.let { staticFiles("/", it) }   // development / Android: serve the web folder from disk
        staticResources("/", "web") {
            // the page files are re-checked on each visit (cheap 304 answer when unchanged); the 400 KB player library is kept for a week
            cacheControl { url -> if (url.path.endsWith("hls.min.js")) listOf(io.ktor.http.CacheControl.MaxAge(7 * 86400, visibility = io.ktor.http.CacheControl.Visibility.Public)) else listOf(io.ktor.http.CacheControl.NoCache(null)) }
        }
    }
}
