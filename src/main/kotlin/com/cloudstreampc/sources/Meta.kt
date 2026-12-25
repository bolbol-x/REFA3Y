package com.cloudstreampc.sources

import com.cloudstreampc.net.Net
import com.cloudstreampc.util.DiskCache
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Title information (poster, backdrop, cast, seasons, episode thumbnails) from Cinemeta, the metadata service
 * that Stremio uses. No account or key needed. It also gives the IMDb id the embed servers and Stremio addons are keyed by.
 */
object Meta {
    private val log = LoggerFactory.getLogger("meta")
    private const val BASE = "https://v3-cinemeta.strem.io"
    private const val TTL_MS = 30 * 60 * 1000L
    private val cache = ConcurrentHashMap<String, Pair<Long, JsonElement?>>()

    private fun fetch(path: String): JsonObject? {
        cache[path]?.let { (t, v) -> if (System.currentTimeMillis() - t < TTL_MS) return v as? JsonObject }
        val v = runCatching { Utils.json.parseToJsonElement(Net.getText("$BASE$path", 20_000)) as? JsonObject }
            .onFailure { log.warn("cinemeta $path: ${Utils.friendly(it)}") }.getOrNull()
        if (v != null) cache[path] = System.currentTimeMillis() to v
        if (cache.size > 300) cache.keys.firstOrNull()?.let { cache.remove(it) }
        return v
    }

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun JsonObject.list(k: String) = (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
    private fun year(s: String?) = s?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }

    /** Movies and series that match [q]. Each hit carries Cinemeta's popularity figure ("pop"), used to put well-known titles first. */
    suspend fun search(q: String): JsonArray = coroutineScope {
        val enc = Utils.urlEnc(q).replace("+", "%20")
        val jobs = listOf("movie", "series").map { t -> async(Dispatchers.IO) { t to fetch("/catalog/$t/top/search=$enc.json") } }
        val hits = jobs.awaitAll().flatMap { (t, res) ->
            (res?.get("metas") as? JsonArray)?.take(12)?.mapNotNull { m ->
                val o = m as? JsonObject ?: return@mapNotNull null
                val id = o.s("imdb_id") ?: o.s("id") ?: return@mapNotNull null
                if (!id.startsWith("tt") || o.s("name") == null) return@mapNotNull null
                Triple(t, id, o)
            } ?: emptyList()
        }
        val pops = hits.map { (t, id, _) -> async(Dispatchers.IO) { popularity(t, id) } }.awaitAll()
        buildJsonArray {
            hits.forEachIndexed { i, (t, id, o) ->
                add(buildJsonObject {
                    put("imdb", id); put("type", t); put("name", o.s("name") ?: "")
                    year(o.s("year") ?: o.s("releaseInfo"))?.let { put("year", it) }
                    o.s("poster")?.let { put("poster", it) }; o.s("background")?.let { put("background", it) }
                    o.s("imdbRating")?.let { put("rating", it) }
                    pops[i]?.let { put("pop", it) }
                })
            }
        }
    }

    /** Cinemeta's popularity figure for one title (null when Cinemeta has no details for it). Cached like every other Cinemeta call. */
    private fun popularity(t: String, id: String): Double? =
        ((fetch("/meta/$t/$id.json")?.get("meta") as? JsonObject)?.get("popularity") as? JsonPrimitive)?.doubleOrNull

    /** Cinemeta's "top" catalog (popular titles), 100 per page. */
    suspend fun catalog(type: String, skip: Int = 0, genre: String? = null, kind: String = "top"): List<JsonObject> = withContext(Dispatchers.IO) {
        val t = if (type == "tv" || type == "series") "series" else "movie"
        val extra = listOfNotNull(genre?.takeIf { it.isNotBlank() }?.let { "genre=" + Utils.urlEnc(it).replace("+", "%20") }, if (skip > 0) "skip=$skip" else null).joinToString("&")
        val path = "/catalog/$t/$kind" + (if (extra.isEmpty()) "" else "/$extra") + ".json"
        val ck = "catalog:$path"
        val warm = cache[path]?.let { System.currentTimeMillis() - it.first < TTL_MS } == true
        if (!warm) DiskCache.get(ck)?.takeIf { it.items.isNotEmpty() }?.let { d ->   // last run's copy answers at once, a fresh one loads in the background
            if (refreshing.add(ck)) CoroutineScope(Dispatchers.IO).launch { try { runCatching { buildCatalog(path, t, ck) } } finally { refreshing.remove(ck) } }
            return@withContext d.items
        }
        buildCatalog(path, t, ck)
    }
    private val refreshing = ConcurrentHashMap.newKeySet<String>()

    private fun buildCatalog(path: String, t: String, ck: String): List<JsonObject> {
        val res = fetch(path)
        val out = (res?.get("metas") as? JsonArray)?.mapNotNull { m ->
            val o = m as? JsonObject ?: return@mapNotNull null
            val id = o.s("imdb_id") ?: o.s("id") ?: return@mapNotNull null
            if (!id.startsWith("tt")) return@mapNotNull null
            buildJsonObject {
                put("imdb", id); put("type", t); put("name", o.s("name") ?: return@mapNotNull null)
                year(o.s("year") ?: o.s("releaseInfo"))?.let { put("year", it) }
                o.s("imdbRating")?.let { put("rating", it) }; o.s("description")?.let { put("description", it) }
                o.s("poster")?.let { put("poster", it) }; o.s("released")?.let { put("released", it) }
                put("genres", JsonArray((o.list("genres").ifEmpty { o.list("genre") }).take(5).map { JsonPrimitive(it) }))
            }
        } ?: emptyList()
        if (out.isNotEmpty()) DiskCache.put(ck, out)
        return out
    }

    /** Full details for one title, trimmed to what the page needs. */
    suspend fun meta(type: String, imdb: String): JsonObject? = withContext(Dispatchers.IO) {
        val t = if (type == "tv" || type == "series") "series" else "movie"
        val m = (fetch("/meta/$t/$imdb.json")?.get("meta") as? JsonObject) ?: return@withContext null
        buildJsonObject {
            put("imdb", imdb); put("type", t)
            m.s("name")?.let { put("name", it) }
            year(m.s("year") ?: m.s("releaseInfo") ?: m.s("released"))?.let { put("year", it) }
            m.s("released")?.let { put("released", it) }
            m.s("runtime")?.let { put("runtime", it) }
            m.s("imdbRating")?.let { put("rating", it) }
            m.s("description")?.let { put("description", it) }
            m.s("poster")?.let { put("poster", it) }; m.s("background")?.let { put("background", it) }; m.s("logo")?.let { put("logo", it) }
            m.s("status")?.let { put("status", it) }; m.s("awards")?.let { put("awards", it) }; m.s("country")?.let { put("country", it) }
            (m["moviedb_id"] as? JsonPrimitive)?.contentOrNull?.let { put("tmdb", it) }
            put("genres", JsonArray((m.list("genres").ifEmpty { m.list("genre") }).take(6).map { JsonPrimitive(it) }))
            put("cast", JsonArray(m.list("cast").take(14).map { JsonPrimitive(it) }))
            put("director", JsonArray(m.list("director").take(4).map { JsonPrimitive(it) }))
            val yt = ((m["trailerStreams"] as? JsonArray)?.mapNotNull { ((it as? JsonObject)?.s("ytId")) }
                ?: (m["trailers"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.s("source") }) ?: emptyList()
            put("trailers", JsonArray(yt.take(3).map { JsonPrimitive(it) }))
            put("videos", JsonArray(((m["videos"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { v ->
                val o = v as? JsonObject ?: return@mapNotNull null
                val season = (o["season"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                val ep = (o["episode"] as? JsonPrimitive)?.intOrNull ?: (o["number"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                buildJsonObject {
                    put("season", season); put("episode", ep)
                    (o.s("name") ?: o.s("title"))?.let { put("title", it) }
                    (o.s("overview") ?: o.s("description"))?.let { put("overview", it) }
                    o.s("thumbnail")?.let { put("thumb", it) }
                    (o.s("released") ?: o.s("firstAired"))?.let { put("released", it) }
                }
            }))
        }
    }
}
