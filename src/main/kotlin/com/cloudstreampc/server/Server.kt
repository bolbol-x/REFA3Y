package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.db.ExtRow
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.model.*
import com.cloudstreampc.net.Mdns
import com.cloudstreampc.repo.RepositoryManager
import com.cloudstreampc.util.Utils
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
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

object ServerInfo {
    @Volatile var ip: String = "127.0.0.1"
    @Volatile var port: Int = 8787
    val localUrl get() = "http://localhost:$port"
    val lanUrl get() = "http://$ip:$port"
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
private val pinExempt = setOf("/api/status", "/api/pin-check", "/api/proxy")

private fun ExtRow.toDto(repoNames: Map<Int, String>) = ExtensionDto(
    id, repoId, internalName, name, url, language, Utils.csv(types), Utils.csv(tvTypes), iconUrl, description, version,
    isJs, builtin, enabled, supported = isJs,
    status = if (builtin) "Built-in" else if (isJs) "JavaScript" else "Android APK — not supported",
    repoName = repoId?.let { repoNames[it] }
)

private fun status(): StatusDto {
    val (total, runnable, enabledRunnable) = Db.extensionCounts()
    return StatusDto(
        app = Utils.APP_NAME, version = Utils.VERSION, ip = ServerInfo.ip, port = ServerInfo.port,
        localUrl = ServerInfo.localUrl, lanUrl = ServerInfo.lanUrl, pinRequired = pinHash() != null,
        repos = Db.repoCount(), extensions = ExtCounts(total, runnable, enabledRunnable), proxyAll = proxyAll(), mdns = Mdns.active
    )
}

fun Application.module() {
    install(ContentNegotiation) { json(Utils.json) }
    install(StatusPages) {
        exception<Throwable> { call, t ->
            slog.warn("Unhandled error on ${call.request.path()}: ${Utils.friendly(t)}")
            if (!call.response.isCommitted) call.fail(Utils.friendly(t), HttpStatusCode.InternalServerError)
        }
        status(HttpStatusCode.NotFound) { call, _ ->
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
            if (given == null || Utils.sha256(given) != hash) {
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
            val (list, cached) = ExtensionManager.home(filter, force)
            call.respondJson(okJson { put("filter", filter); put("cached", cached); put("providers", enc(list)) })
        }
        get("/api/search") {
            val q = call.request.queryParameters["q"]?.trim().orEmpty()
            if (q.isEmpty()) return@get call.fail("Type something to search for")
            val filter = call.request.queryParameters["filter"] ?: "all"
            val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
            val groups = ExtensionManager.search(q, filter, page)
            withContext(Dispatchers.IO) { Db.addHistory("search", null, null, q, filter, null) }
            call.respondJson(okJson { put("query", q); put("filter", filter); put("page", page); put("providers", enc(groups)) })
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
            val (row, raw) = try { ExtensionManager.links(ext, data) } catch (e: NoSuchElementException) { return@get call.fail(e.message ?: "not found", HttpStatusCode.NotFound) }
            val pa = proxyAll()
            val links = raw.filter { it.url.startsWith("http://") || it.url.startsWith("https://") }.map { Proxy.wrap(it, pa) }
            val title = call.request.queryParameters["title"]?.takeIf { it.isNotBlank() } ?: row.name
            withContext(Dispatchers.IO) {
                Db.addHistory("play", row.name, row.internalName, title, call.request.queryParameters["url"] ?: data, call.request.queryParameters["poster"])
            }
            call.respondJson(okJson { put("provider", row.name); put("count", links.size); put("links", enc(links)) })
        }
        get("/api/proxy") { Proxy.handle(call) }

        // ------------- extensions admin -------------
        get("/api/extensions") {
            val names = Db.repos().associate { it.id to it.name }
            call.respondJson(okJson { put("extensions", enc(Db.extensions().map { it.toDto(names) })) })
        }
        post("/api/extensions/toggle") {
            val p = call.params(); val id = p.int("id"); val en = p.bool("enabled")
            if (id == null || en == null) return@post call.fail("id and enabled are required")
            val e = Db.extension(id) ?: return@post call.fail("Unknown extension", HttpStatusCode.NotFound)
            if (!e.isJs) return@post call.fail("Android APK — not supported")
            withContext(Dispatchers.IO) { Db.setExtensionEnabled(id, en); ExtensionManager.drop(id) }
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
                RepoDto(r.id, r.name, r.url, r.enabled, r.lastUpdated, exts[r.id]?.size ?: 0, exts[r.id]?.count { it.isJs } ?: 0, RepositoryManager.lastError(r.id))
            }
            call.respondJson(okJson { put("repos", enc(list)) })
        }
        post("/api/repos/add") {
            val url = call.params().str("url")?.trim()
            if (url.isNullOrEmpty()) return@post call.fail("Please paste a repository URL")
            try {
                val (id, res) = withContext(Dispatchers.IO) { RepositoryManager.add(url) }
                call.respondJson(okJson { put("id", id); put("count", res.count); put("jsCount", res.jsCount); put("name", res.name) })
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
                            put("id", r.repoId); put("name", r.name); put("ok", r.ok); put("count", r.count); put("jsCount", r.jsCount)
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

        // ------------- settings -------------
        get("/api/settings") {
            call.respondJson(okJson {
                put("pinRequired", pinHash() != null); put("proxyAll", proxyAll())
                put("lanUrl", ServerInfo.lanUrl); put("localUrl", ServerInfo.localUrl)
            })
        }
        post("/api/settings/pin") {
            val pin = call.params().str("pin")?.trim().orEmpty()
            withContext(Dispatchers.IO) { if (pin.isEmpty()) Db.removeSetting("pin") else Db.setSetting("pin", Utils.sha256(pin)) }
            call.respondJson(okJson { put("pinRequired", pin.isNotEmpty()) })
        }
        post("/api/settings/proxy-all") {
            val v = call.params().bool("proxyAll") ?: return@post call.fail("proxyAll (true/false) is required")
            withContext(Dispatchers.IO) { Db.setSetting("proxyAll", v.toString()) }
            call.respondJson(okJson { put("proxyAll", v) })
        }

        // unknown /api/* (any method)
        route("/api/{...}") { handle { call.fail("Unknown endpoint", HttpStatusCode.NotFound) } }

        // ------------- web UI -------------
        staticResources("/", "web")
    }
}
