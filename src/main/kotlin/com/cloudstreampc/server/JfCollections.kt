package com.cloudstreampc.server

import com.cloudstreampc.sources.Meta
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The Marvel / DC / Disney / Cartoons shelves of REFA3Y (web/data/catalog.json) for Jellyfin apps.
 * Every title of the catalogue is matched once to its IMDb entry (Cinemeta); the matches are remembered in jf-collections.json.
 */
object JfCollections {
    private val log = LoggerFactory.getLogger("jellyfin")
    val BRANDS = listOf("marvel" to "Marvel", "dc" to "DC", "disney" to "Disney", "cartoon" to "Cartoons")

    class Cat(val title: String, val year: Int?, val poster: String?, val type: String, val imdb: String? = null) { val key get() = "$title|${year ?: ""}|$type" }
    class Fr(val col: String, val idx: Int, val name: String, val items: List<Cat>)

    private val catalog: Map<String, List<Fr>> by lazy {
        runCatching {
            val text = (JfCollections::class.java.getResourceAsStream("/web/data/catalog.json") ?: return@runCatching emptyMap())
                .readBytes().toString(Charsets.UTF_8)
            val root = Utils.json.parseToJsonElement(text).jsonObject["collections"]!!.jsonObject
            root.mapValues { (col, v) ->
                (v.jsonObject["franchises"] as JsonArray).mapIndexed { i, f ->
                    val o = f.jsonObject
                    Fr(col, i, o["name"]!!.jsonPrimitive.content, (o["items"] as JsonArray).map { it.jsonObject }.map { c ->
                        Cat(c["title"]!!.jsonPrimitive.content, c["year"]?.jsonPrimitive?.intOrNull, c["poster"]?.jsonPrimitive?.contentOrNull, c["type"]?.jsonPrimitive?.contentOrNull ?: "movie", c["imdb"]?.jsonPrimitive?.contentOrNull)
                    })
                }
            }
        }.onFailure { log.warn("jellyfin: could not read the Marvel/DC/Disney catalogue: ${it.message}") }.getOrDefault(emptyMap())
    }

    fun franchises(col: String): List<Fr> = catalog[col].orEmpty()
    fun franchise(col: String, idx: Int): Fr? = catalog[col]?.getOrNull(idx)
    fun name(col: String) = BRANDS.firstOrNull { it.first == col }?.second

    // ---- matching to IMDb
    private val file get() = File(Utils.dataDir, "jf-collections.json")
    private val hits = ConcurrentHashMap<String, JsonObject>().also { m ->
        runCatching { Utils.json.parseToJsonElement(file.readText()).jsonObject.forEach { (k, v) -> m[k] = v.jsonObject } }
    }
    private val misses = ConcurrentHashMap<String, Long>()
    private val sem = Semaphore(3)
    private fun squash(s: String) = s.lowercase().replace("&", "and").filter { it.isLetterOrDigit() }.removePrefix("the")
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    /** The Cinemeta entry (imdb, type, name, year, poster, rating) of a catalogue title, or null. */
    suspend fun resolve(c: Cat): JsonObject? {
        hits[c.key]?.let { return it }
        if ((misses[c.key] ?: 0) > System.currentTimeMillis() - 30 * 60_000) return null
        val found = if (c.imdb != null) sem.withPermit {   // the catalogue already knows the IMDb id: only fetch the details
            val t = if (c.type == "tv") "series" else "movie"
            Meta.meta(t, c.imdb)?.let { m -> buildJsonObject { put("imdb", c.imdb); put("type", t); put("name", m.s("name") ?: c.title); (m["year"] as? JsonPrimitive)?.let { put("year", it) }; (m.s("poster") ?: c.poster)?.let { put("poster", it) }; m.s("rating")?.let { put("rating", it) } } }
        } else sem.withPermit {
            val want = squash(c.title); val wantType = if (c.type == "tv") "series" else "movie"
            val all = runCatching { Meta.search(c.title.replace(Regex("[:!?*]"), " ")) }.getOrNull()?.mapNotNull { it as? JsonObject }.orEmpty().filter { it.s("type") == wantType }
            fun yearOk(o: JsonObject) = c.year == null || c.type == "tv" || (o["year"] as? JsonPrimitive)?.intOrNull?.let { kotlin.math.abs(it - c.year) <= 1 } == true
            all.firstOrNull { squash(it.s("name").orEmpty()) == want && yearOk(it) }
                ?: all.firstOrNull { c.type != "tv" && c.year != null && yearOk(it) && (squash(it.s("name").orEmpty()).startsWith(want) || want.startsWith(squash(it.s("name").orEmpty()))) && squash(it.s("name").orEmpty()).length > 3 }
                ?: if (c.type == "tv") all.firstOrNull { squash(it.s("name").orEmpty()) == want } else null
        }
        if (found != null) { hits[c.key] = found; save() } else misses[c.key] = System.currentTimeMillis()
        return found
    }
    private val saveLock = Any()
    private fun save() { synchronized(saveLock) { runCatching { file.writeText(JsonObject(hits.toMap()).toString()) } } }

    suspend fun resolveAll(items: List<Cat>): List<JsonObject> = coroutineScope { items.map { async { resolve(it) } }.awaitAll().filterNotNull() }

    /** Matches everything in the background (once; later starts only fill the gaps) so the shelves open fast. */
    fun warmUp() {
        Thread({
            try {
                Thread.sleep(25_000)
                val all = BRANDS.flatMap { b -> franchises(b.first).flatMap { it.items } }.filter { hits[it.key] == null }
                if (all.isEmpty()) return@Thread
                log.info("jellyfin: matching ${all.size} Marvel/DC/Disney/Cartoon titles in the background")
                runBlocking { all.chunked(20).forEach { ch -> resolveAll(ch) } }
                log.info("jellyfin: collections matched (${hits.size} titles)")
            } catch (_: Throwable) { }
        }, "jf-collections").apply { isDaemon = true }.start()
    }
}
