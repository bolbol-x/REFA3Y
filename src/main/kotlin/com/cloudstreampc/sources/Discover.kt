package com.cloudstreampc.sources

import com.cloudstreampc.net.Net
import com.cloudstreampc.util.DiskCache
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * Lists for the home page tabs that do not depend on which extensions are switched on:
 *  - "Recently added": every movie / show of a year, newest release first (Cinemeta's year catalogue)
 *  - Anime: trending / popular / airing now / top rated / movies (AniList, no account or key needed)
 */
object Discover {
    private val log = LoggerFactory.getLogger("discover")
    private const val TTL_MS = 3 * 60 * 60 * 1000L
    private val cache = ConcurrentHashMap<String, Pair<Long, List<JsonObject>>>()
    private val locks = ConcurrentHashMap<String, Mutex2>()
    private class Mutex2

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    private fun year(s: String?) = s?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }

    // ------------------------------------------------------------------ recently added
    /** All titles of [year] that are already out, newest first. Cached for 3 hours. */
    suspend fun recent(type: String, year: Int): List<JsonObject> {
        val t = if (type == "tv" || type == "series") "series" else "movie"
        val key = "recent:$t:$year"
        cache[key]?.let { (at, v) -> if (System.currentTimeMillis() - at < TTL_MS) return v }
        if (cache[key] == null) DiskCache.get(key)?.let { d -> cache[key] = d.at to d.items }   // last run's copy: shown at once
        cache[key]?.let { (at, v) ->   // stale: answer now, refresh in the background
            if (v.isNotEmpty()) { refreshLater(key) { recentFresh(t, year, key) }; return v }
        }
        return recentFresh(t, year, key)
    }

    private val refreshing = ConcurrentHashMap.newKeySet<String>()
    private fun refreshLater(key: String, job: suspend () -> Unit) {
        if (!refreshing.add(key)) return
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { try { runCatching { job() } } finally { refreshing.remove(key) } }
    }

    private fun recentFresh(t: String, year: Int, key: String): List<JsonObject> {
        val lock = locks.getOrPut(key) { Mutex2() }
        return synchronized(lock) {
            cache[key]?.let { (at, v) -> if (System.currentTimeMillis() - at < TTL_MS) return@synchronized v }
            val all = ArrayList<JsonObject>()
            val today = LocalDate.now().toString()
            runBlocking(Dispatchers.IO) {
                var skip = 0
                while (skip <= 2500) {
                    val batch = (0 until 6).map { i -> async { fetchPage(t, year, skip + i * 50) } }.awaitAll()
                    val n = batch.sumOf { it.size }
                    batch.forEach { all += it }
                    if (batch.any { it.size < 50 } || n == 0) break
                    skip += 300
                }
            }
            val out = all.distinctBy { it.s("imdb") }.filter { o ->
                val rel = o.s("released")?.take(10)
                rel != null && rel <= today && o.s("poster") != null
            }.sortedWith(compareByDescending<JsonObject> { it.s("released")?.take(10) }.thenBy { it.s("name") })
            log.info("recent $t $year: ${out.size} titles (of ${all.size})")
            if (out.isNotEmpty()) { cache[key] = System.currentTimeMillis() to out; DiskCache.put(key, out) }
            out
        }
    }

    private fun fetchPage(t: String, year: Int, skip: Int): List<JsonObject> {
        val extra = "genre=$year" + if (skip > 0) "&skip=$skip" else ""
        val txt = runCatching { Net.getText("https://v3-cinemeta.strem.io/catalog/$t/year/$extra.json", 25_000) }
            .onFailure { log.warn("year catalogue $t $year skip=$skip: ${Utils.friendly(it)}") }.getOrNull() ?: return emptyList()
        val metas = (runCatching { Utils.json.parseToJsonElement(txt) as? JsonObject }.getOrNull()?.get("metas") as? JsonArray) ?: return emptyList()
        return metas.mapNotNull { m ->
            val o = m as? JsonObject ?: return@mapNotNull null
            val id = o.s("imdb_id") ?: o.s("id") ?: return@mapNotNull null
            if (!id.startsWith("tt")) return@mapNotNull null
            buildJsonObject {
                put("imdb", id); put("type", t); put("name", o.s("name") ?: return@mapNotNull null)
                year(o.s("year") ?: o.s("releaseInfo"))?.let { put("year", it) }
                o.s("released")?.let { put("released", it) }
                o.s("imdbRating")?.let { put("rating", it) }
                o.s("poster")?.let { put("poster", it) }
                o.s("description")?.let { put("description", it.take(300)) }
            }
        }
    }

    // ------------------------------------------------------------------ anime (AniList)
    val ANIME_LISTS = linkedMapOf(
        "trending" to ("Trending now" to "sort:TRENDING_DESC"),
        "airing" to ("Airing this season" to "sort:POPULARITY_DESC,status:RELEASING"),
        "popular" to ("All-time popular" to "sort:POPULARITY_DESC"),
        "top" to ("Top rated" to "sort:SCORE_DESC"),
        "movies" to ("Anime movies" to "sort:POPULARITY_DESC,format:MOVIE"),
        "new" to ("New this year" to "sort:POPULARITY_DESC,seasonYear:${LocalDate.now().year}")
    )

    fun anime(list: String, page: Int = 1): List<JsonObject> {
        val def = ANIME_LISTS[list] ?: return emptyList()
        val key = "anime:$list:$page"
        cache[key]?.let { (at, v) -> if (System.currentTimeMillis() - at < TTL_MS) return v }
        if (cache[key] == null) DiskCache.get(key)?.let { d -> cache[key] = d.at to d.items }
        cache[key]?.let { (_, v) -> if (v.isNotEmpty()) { refreshLater(key) { animeFresh(list, page, def, key) }; return v } }
        return animeFresh(list, page, def, key)
    }

    private fun animeFresh(list: String, page: Int, def: Pair<String, String>, key: String): List<JsonObject> {
        val args = def.second.split(',').joinToString(", ") { kv ->
            val (k, v) = kv.split(':', limit = 2)
            when (k) { "sort" -> "sort: $v"; "status" -> "status: $v"; "format" -> "format: $v"; else -> "$k: $v" }
        }
        val q = "{ Page(page: $page, perPage: 36) { media(type: ANIME, isAdult: false, $args) { id title { romaji english } seasonYear startDate { year } format " +
            "coverImage { large } averageScore episodes genres description(asHtml: false) } } }"
        val body = buildJsonObject { put("query", q) }.toString()
        val r = Net.httpSync("https://graphql.anilist.co", "POST", mapOf("Content-Type" to "application/json", "Accept" to "application/json"), body, 20_000)
        if (r.code !in 200..299) error("AniList answered HTTP ${r.code}")
        val media = ((Utils.json.parseToJsonElement(r.body) as JsonObject)["data"] as? JsonObject)?.get("Page")?.let { (it as JsonObject)["media"] as? JsonArray } ?: JsonArray(emptyList())
        val out = media.mapNotNull { m ->
            val o = m as? JsonObject ?: return@mapNotNull null
            val title = o["title"] as? JsonObject
            val name = title?.s("english") ?: title?.s("romaji") ?: return@mapNotNull null
            val y = (o["seasonYear"] as? JsonPrimitive)?.intOrNull ?: ((o["startDate"] as? JsonObject)?.get("year") as? JsonPrimitive)?.intOrNull
            buildJsonObject {
                put("name", name); title?.s("romaji")?.let { put("alt", it) }
                y?.let { put("year", it) }
                val fmt = o.s("format"); put("type", if (fmt == "MOVIE") "movie" else "tv")
                (o["coverImage"] as? JsonObject)?.s("large")?.let { put("poster", it) }
                (o["averageScore"] as? JsonPrimitive)?.intOrNull?.let { put("rating", String.format(java.util.Locale.US, "%.1f", it / 10.0)) }
                o.s("description")?.let { put("description", it.replace(Regex("<[^>]+>"), "").take(300)) }
            }
        }
        if (out.isNotEmpty()) { cache[key] = System.currentTimeMillis() to out; DiskCache.put(key, out) }
        return out
    }
}
