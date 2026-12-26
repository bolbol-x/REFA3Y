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
    private val runtimes = ConcurrentHashMap<Int, PluginRuntime>()
    private val loadLocks = ConcurrentHashMap<Int, Any>()
    private val homeCache = ConcurrentHashMap<String, Pair<Long, List<HomeProvider>>>()
    private val fanOut = Semaphore(6)
    /** A site that just timed out is skipped for a few minutes, so one dead site does not slow every search. */
    private val slowUntil = ConcurrentHashMap<Int, Long>()
    private const val SLOW_SKIP_MS = 5 * 60_000L
    private fun skipped(ext: ExtRow) = (slowUntil[ext.id] ?: 0L) > System.currentTimeMillis()
    private fun noteSlow(ext: ExtRow, e: Throwable) { val m = Utils.friendly(e).lowercase(); if (m.contains("timed out") || m == "timeout" || m.contains("timeout")) slowUntil[ext.id] = System.currentTimeMillis() + SLOW_SKIP_MS else slowUntil.remove(ext.id) }
    private val loadFailures = ConcurrentHashMap<Int, Pair<Long, String>>()
    private const val FAIL_RETRY_MS = 120_000L
    private val warmPool = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ext-warmup").apply { isDaemon = true } }

    /** Load an extension in the background (Android plugins need a download + conversion the first time). */
    fun warmUp(id: Int) {
        warmPool.execute { runCatching { Db.extension(id)?.takeIf { it.enabled }?.let { runtimeFor(it) } } }
    }

    private const val HOME_TTL_MS = 5 * 60 * 1000L
    const val FANOUT_TIMEOUT_MS = 25_000L   // home / search, per provider (so one slow site can't stall the UI)
    const val CALL_TIMEOUT_MS = 30_000L     // load / links
    const val SEARCH_TIMEOUT_MS = 15_000L   // search, per provider (home keeps FANOUT_TIMEOUT_MS = 25 s)
    const val SEARCH_TTL_MS = 10 * 60_000L  // a complete search answer is reused for 10 minutes
    const val SEARCH_PARTIAL_TTL_MS = 60_000L   // an answer where a source failed is kept only a minute, so that source is asked again soon
    /** Safety net only: every source is already capped at SEARCH_TIMEOUT_MS. */
    const val SEARCH_DEADLINE_MS = SEARCH_TIMEOUT_MS + 5_000L

    val filters = listOf(
        FilterDto("all", "All"), FilterDto("movies", "Movies"), FilterDto("tv", "TV Series"),
        FilterDto("anime", "Anime"), FilterDto("hindi", "Hindi")
    )

    /** Which providers are worth asking for this filter. Language filters ask everyone (items are checked one by one below). */
    fun matches(e: ExtRow, filter: String): Boolean {
        val t = (e.types + "," + e.tvTypes).lowercase()
        return when (filter.lowercase()) {
            "movies" -> t.isBlank() || t.contains("movie") || t.contains("film") || t.contains("anime") || t.contains("doc")
            "tv" -> t.isBlank() || t.contains("tv") || t.contains("series") || t.contains("show") || t.contains("cartoon")
            "anime" -> t.isBlank() || t.contains("anime") || t.contains("ova")
            else -> true
        }
    }

    private val devanagari = Regex("[\\u0900-\\u097F]")

    /** Does this single result belong under the chosen filter chip? */
    fun itemMatches(i: Item, e: ExtRow, filter: String): Boolean {
        val t = (i.type ?: "").lowercase()
        val lang = (i.lang ?: e.language).lowercase()
        return when (filter.lowercase()) {
            "movies" -> if (t.isBlank()) !(e.types + e.tvTypes).lowercase().let { it.isNotBlank() && !it.contains("movie") }
                        else t.contains("movie") || t.contains("film") || t.contains("doc")
            "tv" -> if (t.isBlank()) true else t.contains("tv") || t.contains("series") || t.contains("show") || t.contains("cartoon") || t.contains("episode")
            "anime" -> t.contains("anime") || t.contains("ova") || (t.isBlank() && (e.types + e.tvTypes).lowercase().contains("anime"))
            "hindi" -> lang.startsWith("hi") || devanagari.containsMatchIn(i.name)
            else -> true
        }
    }

    private fun filterSections(s: List<Section>, e: ExtRow, filter: String): List<Section> =
        if (filter.equals("all", true)) s
        else s.mapNotNull { sec -> sec.items.filter { itemMatches(it, e, filter) }.takeIf { it.isNotEmpty() }?.let { Section(sec.title, it) } }

    // ---------------- lifecycle ----------------
    fun drop(id: Int) { loadFailures.remove(id); runtimes.remove(id)?.let { runCatching { it.close() } }; homeCache.clear() }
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

    /** The .cs3 file: downloaded, with a cached copy as fallback. */
    private fun dexBytes(ext: ExtRow): ByteArray {
        val dir = File(Utils.dataDir, "cache/cs3").apply { mkdirs() }
        val cache = File(dir, "${Utils.sha256(ext.url).take(16)}.cs3")
        try {
            val b = Net.getBytes(ext.url.trim().replace(" ", "%20"), 60_000)
            if (b.size < 100) error("downloaded file is empty")
            cache.writeBytes(b)
            return b
        } catch (t: Throwable) {
            if (cache.exists()) { log.warn("Using cached copy of ${ext.name} (${Utils.friendly(t)})"); return cache.readBytes() }
            throw IllegalStateException("Could not download plugin: ${Utils.friendly(t)}")
        }
    }

    private fun runtimeFor(ext: ExtRow): PluginRuntime {
        if (!ext.runnable) throw IllegalStateException("This file type is not supported")
        runtimes[ext.id]?.let { if (!it.broken) return it else drop(ext.id) }
        synchronized(loadLocks.getOrPut(ext.id) { Any() }) {
            runtimes[ext.id]?.let { if (!it.broken) return it }
            // a plugin that just failed to load is not retried (re-downloaded, re-converted) on every request
            loadFailures[ext.id]?.let { (at, msg) -> if (System.currentTimeMillis() - at < FAIL_RETRY_MS) throw IllegalStateException(msg) }
            val rt = try { if (ext.isDex) com.cloudstreampc.dex.DexRuntime(ext, dexBytes(ext)) else ExtensionRuntime(ext, sourceFor(ext)) }
            catch (t: Throwable) {
                val msg = "Failed to load extension: ${Utils.friendly(t)}"
                loadFailures[ext.id] = System.currentTimeMillis() to msg
                throw IllegalStateException(msg)
            }
            loadFailures.remove(ext.id)
            runtimes[ext.id] = rt
            log.info("Loaded extension '${ext.name}' (${ext.internalName})")
            return rt
        }
    }

    /** Run one provider call fully guarded: never throws, always yields Result. */
    private suspend fun <T> guarded(ext: ExtRow, block: (PluginRuntime) -> T): Result<T> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        try {
            val rt = runtimeFor(ext)
            val r = try { Result.success(block(rt)) } finally { if (rt.broken) drop(ext.id) }
            ScraperHealth.record(ext.internalName, true, System.currentTimeMillis() - t0, null)
            r
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("'${ext.name}' failed: ${Utils.friendly(t)}")
            ScraperHealth.record(ext.internalName, false, System.currentTimeMillis() - t0, Utils.friendly(t))
            Result.failure(t)
        }
    }

    /** Health rows for the player's Sources menu: every enabled extension, with paused = recently timed out. */
    fun health(): kotlinx.serialization.json.JsonArray =
        ScraperHealth.report(Db.enabledJsExtensions()) { skipped(it) }

    // ---------------- content ----------------
    private fun targets(filter: String): List<ExtRow> =
        Db.enabledJsExtensions().filter { matches(it, filter) }.distinctBy { it.url }

    suspend fun home(filter: String, force: Boolean = false, only: Set<String>? = null): Pair<List<HomeProvider>, Boolean> {
        val key = filter.lowercase() + (only?.sorted()?.joinToString(",", "|") ?: "")
        homeCache[key]?.let { (t, v) -> if (!force && System.currentTimeMillis() - t < HOME_TTL_MS) return v to true }
        val res = coroutineScope {
            targets(filter).filter { only == null || it.internalName in only }.map { ext ->
                async {
                    if (skipped(ext)) return@async HomeProvider(ext.name, ext.internalName, ext.language, sections = emptyList())
                    fanOut.withPermit {
                        val r = guarded(ext) { rt -> Parsing.sections(rt.call("main", buildJsonObject { put("filter", filter.lowercase()) }, FANOUT_TIMEOUT_MS)) }
                        r.exceptionOrNull()?.let { noteSlow(ext, it) }
                        r.fold(
                            { s -> HomeProvider(ext.name, ext.internalName, ext.language, sections = filterSections(s, ext, filter)) },
                            { e -> HomeProvider(ext.name, ext.internalName, ext.language, error = Utils.friendly(e)) }
                        )
                    }
                }
            }.awaitAll()
        }
        // with a filter chip active, hide providers that have nothing for it (errors stay visible)
        val shown = if (filter.equals("all", true)) res else res.filter { it.error != null || !it.sections.isNullOrEmpty() }
        // don't cache a result where everything failed (e.g. no network yet)
        if (res.isEmpty() || res.any { it.error == null }) homeCache[key] = System.currentTimeMillis() to shown
        return shown to false
    }

    /** Search answer. [cached] is true when it was reused from the last 10 minutes. */
    class SearchResult(val groups: List<SearchGroup>, val cached: Boolean)
    private class SharedSearch(val list: List<ExtRow>, val jobs: List<Deferred<SearchGroup>>)
    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<SearchGroup>>>()
    private val searchInflight = ConcurrentHashMap<String, SharedSearch>()
    private val searchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Search with three speed-ups:
     *  - a complete answer seen in the last 10 minutes is returned at once (marked cached);
     *  - the same search already running (two devices, a double press) is shared, not started again;
     *  - the answer waits for each source, up to its 15 s timeout. A source still running after SEARCH_DEADLINE_MS is listed as
     *    "still searching", and the complete result is remembered once every source has answered.
     * Searches where every source failed are not remembered, so the next try goes out again.
     */
    suspend fun searchCached(q: String, filter: String, page: Int, only: String? = null): SearchResult {
        val key = listOf(q.trim().lowercase(), filter.lowercase(), page.toString(), only.orEmpty()).joinToString("|")
        searchCache[key]?.let { (t, v) ->
            val ttl = if (v.any { it.error != null }) SEARCH_PARTIAL_TTL_MS else SEARCH_TTL_MS
            if (System.currentTimeMillis() - t < ttl) return SearchResult(v, true)
        }
        val shared = synchronized(searchInflight) {
            searchInflight[key]?.takeIf { s -> s.jobs.any { !it.isCompleted } } ?: startSearch(key, q, filter, page, only).also { searchInflight[key] = it }
        }
        withTimeoutOrNull(SEARCH_DEADLINE_MS) { shared.jobs.forEach { it.join() } }
        val groups = shared.list.zip(shared.jobs).map { (ext, job) ->
            runCatching { if (job.isCompleted) job.getCompleted() else null }.getOrNull()
                ?: SearchGroup(ext.name, ext.internalName, ext.language, error = "Still searching: this source is slow. Search again in a moment.")
        }
        return SearchResult(groups, cached = false)
    }

    private fun startSearch(key: String, q: String, filter: String, page: Int, only: String?): SharedSearch {
        val list = targets(filter).filter { only == null || it.internalName == only }
        val jobs = list.map { ext -> searchScope.async { searchOne(ext, q, page, filter) } }
        searchScope.launch {
            jobs.forEach { it.join() }
            val groups = jobs.mapNotNull { runCatching { it.getCompleted() }.getOrNull() }
            if (groups.any { it.error == null }) {
                if (searchCache.size > 300) searchCache.keys.firstOrNull()?.let { searchCache.remove(it) }
                searchCache[key] = System.currentTimeMillis() to groups
            }
            synchronized(searchInflight) { if (searchInflight[key]?.jobs === jobs) searchInflight.remove(key) }
        }
        return SharedSearch(list, jobs)
    }

    private suspend fun searchOne(ext: ExtRow, q: String, page: Int, filter: String): SearchGroup {
        if (skipped(ext)) return SearchGroup(ext.name, ext.internalName, ext.language, items = emptyList())
        return fanOut.withPermit {
            val r = guarded(ext) { rt ->
                Parsing.items(rt.call("search", buildJsonObject { put("query", q); put("page", page); put("filter", filter.lowercase()) }, SEARCH_TIMEOUT_MS))
            }
            r.exceptionOrNull()?.let { noteSlow(ext, it) }
            r.fold(
                { i -> SearchGroup(ext.name, ext.internalName, ext.language, items = i.filter { itemMatches(it, ext, filter) }) },
                { e -> SearchGroup(ext.name, ext.internalName, ext.language, error = Utils.friendly(e)) }
            )
        }
    }

    /** Asks every matching source and waits for all of them (used by Jellyfin matching). */
    suspend fun search(q: String, filter: String, page: Int, only: String? = null): List<SearchGroup> = coroutineScope {
        targets(filter).filter { only == null || it.internalName == only }.map { ext -> async { searchOne(ext, q, page, filter) } }.awaitAll()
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

    suspend fun links(internalName: String, data: String): Triple<ExtRow, List<RawLink>, List<RawSub>> {
        val ext = findEnabled(internalName)
        val r = guarded(ext) { rt ->
            val raw = rt.call("links", buildJsonObject { put("data", data) }, CALL_TIMEOUT_MS)
            Parsing.links(raw) to Parsing.subtitles(raw)
        }
        val (links, subs) = r.getOrThrow()
        return Triple(ext, links, subs)
    }

    /** Manually reload: drop engine and eagerly try to instantiate to surface errors. */
    suspend fun reload(id: Int): String? {
        drop(id)
        val ext = Db.extension(id) ?: return "Unknown extension"
        if (!ext.runnable) return "This file type is not supported"
        val r = guarded(ext) { }
        return r.exceptionOrNull()?.let { Utils.friendly(it) }
    }

    fun shutdown() = dropAll()
}
