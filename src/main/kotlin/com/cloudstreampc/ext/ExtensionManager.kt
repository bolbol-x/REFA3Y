package com.cloudstreampc.ext

import com.cloudstreampc.db.Db
import com.cloudstreampc.db.ExtRow
import com.cloudstreampc.model.*
import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object ExtensionManager {
    private val log = LoggerFactory.getLogger("extmgr")
    private val runtimes = ConcurrentHashMap<Int, ExtensionRuntime>()
    private val loadLocks = ConcurrentHashMap<Int, Any>()
    private val homeCache = ConcurrentHashMap<String, Pair<Long, List<HomeProvider>>>()
    private val fanOut = Semaphore(6)

    private const val HOME_TTL_MS = 5 * 60 * 1000L
    const val FANOUT_TIMEOUT_MS = 25_000L   // home / search, per provider (so one slow site can't stall the UI)
    const val CALL_TIMEOUT_MS = 60_000L     // load / links

    val filters = listOf(
        FilterDto("all", "All"), FilterDto("movies", "Movies"), FilterDto("tv", "TV Series"),
        FilterDto("anime", "Anime"), FilterDto("arabic", "Arabic"), FilterDto("hindi", "Hindi")
    )

    fun matches(e: ExtRow, filter: String): Boolean {
        val t = (e.types + "," + e.tvTypes).lowercase()
        val lang = e.language.lowercase()
        return when (filter.lowercase()) {
            "movies" -> t.contains("movie")
            "tv" -> t.contains("tv") || t.contains("series")
            "anime" -> t.contains("anime")
            "arabic" -> lang.startsWith("ar")
            "hindi" -> lang.startsWith("hi")
            else -> true
        }
    }

    // ---------------- lifecycle ----------------
    fun drop(id: Int) { runtimes.remove(id)?.let { runCatching { it.close() } }; homeCache.clear() }
    fun dropAll() {
        val all = runtimes.values.toList(); runtimes.clear(); homeCache.clear()
        all.forEach { runCatching { it.close() } }
    }
    fun dropMany(ids: Collection<Int>) = ids.forEach { drop(it) }

    private fun sourceFor(ext: ExtRow): String {
        if (ext.builtin) return ExtensionManager::class.java.getResourceAsStream("/builtin/${ext.internalName}.provider.js")!!
            .readBytes().toString(Charsets.UTF_8)
        val dir = File(Utils.dataDir, "cache/ext").apply { mkdirs() }
        val cache = File(dir, "${ext.id}-${Utils.sha256(ext.url).take(10)}.js")
        try {
            val body = Net.getText(ext.url, 30_000)
            if (body.isBlank()) error("downloaded file is empty")
            cache.writeText(body)
            return body
        } catch (t: Throwable) {
            if (cache.exists()) { log.warn("Using cached copy of ${ext.name} (${Utils.friendly(t)})"); return cache.readText() }
            throw IllegalStateException("Could not download extension: ${Utils.friendly(t)}")
        }
    }

    private fun runtimeFor(ext: ExtRow): ExtensionRuntime {
        if (!ext.isJs) throw IllegalStateException("Android APK — not supported")
        runtimes[ext.id]?.let { if (!it.broken) return it else drop(ext.id) }
        synchronized(loadLocks.getOrPut(ext.id) { Any() }) {
            runtimes[ext.id]?.let { if (!it.broken) return it }
            val rt = try { ExtensionRuntime(ext, sourceFor(ext)) }
            catch (t: Throwable) { throw IllegalStateException("Failed to load extension: ${Utils.friendly(t)}") }
            runtimes[ext.id] = rt
            log.info("Loaded extension '${ext.name}' (${ext.internalName})")
            return rt
        }
    }

    /** Run one provider call fully guarded: never throws, always yields Result. */
    private suspend fun <T> guarded(ext: ExtRow, block: (ExtensionRuntime) -> T): Result<T> = withContext(Dispatchers.IO) {
        try {
            val rt = runtimeFor(ext)
            try { Result.success(block(rt)) } finally { if (rt.broken) drop(ext.id) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("'${ext.name}' failed: ${Utils.friendly(t)}")
            Result.failure(t)
        }
    }

    // ---------------- content ----------------
    private fun targets(filter: String): List<ExtRow> =
        Db.enabledJsExtensions().filter { matches(it, filter) }.distinctBy { it.url }

    suspend fun home(filter: String, force: Boolean = false): Pair<List<HomeProvider>, Boolean> {
        val key = filter.lowercase()
        homeCache[key]?.let { (t, v) -> if (!force && System.currentTimeMillis() - t < HOME_TTL_MS) return v to true }
        val res = coroutineScope {
            targets(filter).map { ext ->
                async {
                    fanOut.withPermit {
                        val r = guarded(ext) { rt -> Parsing.sections(rt.call("main", buildJsonObject {}, FANOUT_TIMEOUT_MS)) }
                        r.fold(
                            { s -> HomeProvider(ext.name, ext.internalName, ext.language, sections = s) },
                            { e -> HomeProvider(ext.name, ext.internalName, ext.language, error = Utils.friendly(e)) }
                        )
                    }
                }
            }.awaitAll()
        }
        // don't cache a result where everything failed (e.g. no network yet)
        if (res.isEmpty() || res.any { it.error == null }) homeCache[key] = System.currentTimeMillis() to res
        return res to false
    }

    suspend fun search(q: String, filter: String, page: Int): List<SearchGroup> = coroutineScope {
        targets(filter).map { ext ->
            async {
                fanOut.withPermit {
                    val r = guarded(ext) { rt ->
                        Parsing.items(rt.call("search", buildJsonObject { put("query", q); put("page", page) }, FANOUT_TIMEOUT_MS))
                    }
                    r.fold(
                        { i -> SearchGroup(ext.name, ext.internalName, ext.language, items = i) },
                        { e -> SearchGroup(ext.name, ext.internalName, ext.language, error = Utils.friendly(e)) }
                    )
                }
            }
        }.awaitAll()
    }

    fun findEnabled(internalName: String): ExtRow =
        Db.enabledJsExtensions().firstOrNull { it.internalName == internalName }
            ?: throw NoSuchElementException("No enabled extension named '$internalName'")

    suspend fun load(internalName: String, url: String): Pair<ExtRow, LoadResult> {
        val ext = findEnabled(internalName)
        val r = guarded(ext) { rt ->
            Parsing.load(rt.call("load", buildJsonObject { put("url", url) }, CALL_TIMEOUT_MS), url, ext.name, ext.internalName)
        }
        return ext to r.getOrThrow()
    }

    suspend fun links(internalName: String, data: String): Pair<ExtRow, List<RawLink>> {
        val ext = findEnabled(internalName)
        val r = guarded(ext) { rt -> Parsing.links(rt.call("links", buildJsonObject { put("data", data) }, CALL_TIMEOUT_MS)) }
        return ext to r.getOrThrow()
    }

    /** Manually reload: drop engine and eagerly try to instantiate to surface errors. */
    suspend fun reload(id: Int): String? {
        drop(id)
        val ext = Db.extension(id) ?: return "Unknown extension"
        if (!ext.isJs) return "Android APK — not supported"
        val r = guarded(ext) { }
        return r.exceptionOrNull()?.let { Utils.friendly(it) }
    }

    fun shutdown() = dropAll()
}
