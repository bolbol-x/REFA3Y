package com.cloudstreampc.sources

import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/**
 * Actors: photo + IMDb name id (IMDb's public search-suggestion service, no key), a short biography and picture fallback from
 * Wikipedia, and the list of their movies and TV shows (IMDb's own credits when it answers, else Wikidata + Cinemeta).
 * Everything is remembered on disk or in memory, so a second look is instant.
 */
object People {
    private val log = LoggerFactory.getLogger("people")
    private const val UA = "REFA3Y/1.0 (personal media server; https://github.com/)"

    class P(val id: String, val name: String, val photo: String, val known: String)
    private val cache = ConcurrentHashMap<String, P>()   // normalised name -> person (id "" = nobody found)
    private val file by lazy { File(Utils.dataDir, "people2.json") }
    private val gate = Semaphore(5)
    @Volatile private var loaded = false

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase().filter { it.isLetterOrDigit() }

    private fun load() {
        if (loaded) return; loaded = true
        runCatching { (Utils.json.parseToJsonElement(file.readText()) as JsonObject).forEach { (k, v) -> val o = v.jsonObject; cache[k] = P(o.s("id") ?: "", o.s("name") ?: "", o.s("photo") ?: "", o.s("known") ?: "") } }
    }
    private fun save() = runCatching { file.writeText(buildJsonObject { cache.forEach { (k, p) -> put(k, buildJsonObject { put("id", p.id); put("name", p.name); put("photo", p.photo); put("known", p.known) }) } }.toString()) }

    /** The 360 px-high copy of an IMDb picture (the originals can be 5000 px tall). */
    private fun sized(url: String, h: Int = 360) = if (url.isEmpty()) url else url.replace(Regex("""\._V1_.*\.(jpg|png)$"""), "._V1_UY${h}_.jpg").replace(Regex("""\._V1_\.jpg$"""), "._V1_UY${h}_.jpg")

    private fun suggest(q: String): List<JsonObject> {
        val enc = Utils.urlEnc(q.trim()).replace("+", "%20")
        val d = runCatching { (Utils.json.parseToJsonElement(Net.getText("https://v3.sg.media-imdb.com/suggestion/x/$enc.json", 12_000)) as JsonObject)["d"] as? JsonArray }
            .onFailure { log.warn("IMDb lookup '$q': ${Utils.friendly(it)}") }.getOrNull() ?: return listOf(JsonObject(mapOf("fail" to JsonPrimitive(true))))
        return d.mapNotNull { it as? JsonObject }.filter { it.s("id")?.startsWith("nm") == true }
    }

    // ---- Wikipedia: biography, a second source of pictures, and the Wikidata id
    class Wiki(val extract: String, val photo: String, val qid: String, val desc: String)
    private val NOWIKI = Wiki("", "", "", "")
    private val wikis = ConcurrentHashMap<String, Wiki>()
    private fun wiki(name: String): Wiki? = (wikis[norm(name)] ?: (wikiLookup(name) ?: NOWIKI).also { wikis[norm(name)] = it }).takeIf { it !== NOWIKI }
    private fun wikiLookup(name: String): Wiki? {
        return runCatching {
            val t = Utils.urlEnc(name.trim().replace(' ', '_')).replace("+", "%20")
            val o = Utils.json.parseToJsonElement(Net.httpSync("https://en.wikipedia.org/api/rest_v1/page/summary/$t", headers = mapOf("User-Agent" to UA, "Accept" to "application/json"), timeoutMs = 10_000).also { if (it.code != 200) error("HTTP ${it.code}") }.body) as JsonObject
            val desc = (o.s("description") ?: "")
            if (o.s("type") != "standard" || !Regex("actor|actress|director|filmmaker|film|comedian|producer|screenwriter|television|voice|singer|model|presenter|personality|stuntman|rapper|musician", RegexOption.IGNORE_CASE).containsMatchIn(desc)) return@runCatching null
            Wiki(o.s("extract").orEmpty(), ((o["thumbnail"] as? JsonObject)?.s("source")).orEmpty(), o.s("wikibase_item").orEmpty(), desc)
        }.getOrNull()
    }

    private fun lookupName(name: String): P {
        val c = suggest(name)
        if (c.firstOrNull()?.get("fail") != null) return P("?", name, "", "")
        val want = norm(name)
        val exact = c.filter { norm(it.s("l").orEmpty()) == want }
        val best = exact.firstOrNull { it["i"] != null } ?: exact.firstOrNull()
        if (best != null) return P(best.s("id")!!, best.s("l") ?: name, ((best["i"] as? JsonObject)?.s("imageUrl")).orEmpty(), best.s("s").orEmpty())
        return P("", name, "", "")
    }

    private suspend fun one(name: String): P {
        load()
        val k = norm(name); if (k.isEmpty()) return P("", name, "", "")
        cache[k]?.let { if (it.photo.isNotEmpty() || it.id.isNotEmpty() && it.id != "?") return it }
        val p = gate.withPermit { withContext(Dispatchers.IO) { lookupName(name) } }
        if (p.id == "?") return P("", name, "", "")   // IMDb could not be reached: try again next time
        val withPic = if (p.photo.isEmpty()) withContext(Dispatchers.IO) { wiki(name) }?.photo?.takeIf { it.isNotEmpty() }?.let { P(p.id, p.name, it, p.known) } ?: p else p
        cache[k] = withPic
        return withPic
    }

    /** Name -> {id, photo} for a cast list. */
    suspend fun cast(names: List<String>): Map<String, JsonObject> = coroutineScope {
        val todo = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(30)
        val out = todo.map { n -> async { n to one(n) } }.awaitAll().also { save() }
        out.filter { it.second.id.isNotEmpty() || it.second.photo.isNotEmpty() }.associate { (n, p) ->
            n to buildJsonObject { put("id", p.id); put("photo", if (p.photo.contains("media-amazon.com")) sized(p.photo) else p.photo) }
        }
    }


    // ---- a title's cast straight from IMDb (exact people, pictures and character names), plus its rating
    private val titleCache = ConcurrentHashMap<String, Pair<Long, JsonObject>>()
    suspend fun titleCast(imdb: String): JsonObject? = withContext(Dispatchers.IO) {
        if (!Regex("tt\\d{5,10}").matches(imdb)) return@withContext null
        titleCache[imdb]?.let { (t, v) -> if (System.currentTimeMillis() - t < 3 * 3600_000L) return@withContext v }
        val q = """query(${'$'}id:ID!){title(id:${'$'}id){ratingsSummary{aggregateRating voteCount} credits(first:30,filter:{categories:["actor","actress"]}){edges{node{name{id nameText{text} primaryImage{url}} ... on Cast{characters{name}}}}}}}"""
        runCatching {
            val body = buildJsonObject { put("query", q); put("variables", buildJsonObject { put("id", imdb) }) }.toString()
            val r = Net.httpSync("https://api.graphql.imdb.com/", "POST", mapOf("Content-Type" to "application/json", "Accept" to "application/json", "Origin" to "https://www.imdb.com", "Referer" to "https://www.imdb.com/", "x-imdb-client-name" to "imdb-web-next"), body, 12_000)
            if (r.code != 200) error("HTTP ${r.code}")
            val t = ((Utils.json.parseToJsonElement(r.body) as JsonObject)["data"] as JsonObject)["title"] as JsonObject
            val rs = t["ratingsSummary"] as? JsonObject
            val cast = ((t["credits"] as JsonObject)["edges"] as JsonArray).mapNotNull { e ->
                val n = ((e as JsonObject)["node"] as JsonObject); val nm = n["name"] as? JsonObject ?: return@mapNotNull null
                buildJsonObject {
                    put("id", nm.s("id") ?: return@mapNotNull null); put("name", (nm["nameText"] as? JsonObject)?.s("text") ?: return@mapNotNull null)
                    (nm["primaryImage"] as? JsonObject)?.s("url")?.let { put("photo", sized(it)) }
                    (n["characters"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.s("name") }?.takeIf { it.isNotEmpty() }?.let { put("character", it.take(2).joinToString(" / ")) }
                }
            }
            val res = buildJsonObject {
                (rs?.get("aggregateRating") as? JsonPrimitive)?.contentOrNull?.let { put("rating", it) }
                (rs?.get("voteCount") as? JsonPrimitive)?.intOrNull?.let { put("votes", it) }
                put("cast", JsonArray(cast))
            }
            titleCache[imdb] = System.currentTimeMillis() to res
            res
        }.onFailure { log.info("IMDb cast for $imdb not available (${Utils.friendly(it)})") }.getOrNull()
    }

    // ---- filmography
    private val credits = ConcurrentHashMap<String, Pair<Long, JsonObject>>()
    private class Title(val imdb: String, val type: String, val name: String, val year: Int?, val poster: String, val rating: String?, val rank: Int)

    private fun poster(tt: String) = "https://images.metahub.space/poster/small/$tt/img"

    /** IMDb's own list (richest). Only answers from some networks; any failure just falls through to the other sources. */
    private fun fromImdb(id: String): List<Title> = runCatching {
        val q = """query(${'$'}id:ID!){name(id:${'$'}id){credits(first:250,filter:{categories:["actor","actress"]}){edges{node{title{id titleText{text} releaseYear{year} titleType{id} primaryImage{url} ratingsSummary{aggregateRating}}}}}}}"""
        val body = buildJsonObject { put("query", q); put("variables", buildJsonObject { put("id", id) }) }.toString()
        val r = Net.httpSync("https://api.graphql.imdb.com/", "POST", mapOf("Content-Type" to "application/json", "Accept" to "application/json", "Origin" to "https://www.imdb.com", "Referer" to "https://www.imdb.com/", "x-imdb-client-name" to "imdb-web-next"), body, 12_000)
        if (r.code != 200) error("HTTP ${r.code}")
        val edges = ((((Utils.json.parseToJsonElement(r.body) as JsonObject)["data"] as JsonObject)["name"] as JsonObject)["credits"] as JsonObject)["edges"] as JsonArray
        edges.mapIndexedNotNull { i, e ->
            val t = ((e as JsonObject)["node"] as JsonObject)["title"] as? JsonObject ?: return@mapIndexedNotNull null
            val tid = t.s("id") ?: return@mapIndexedNotNull null
            val type = when ((t["titleType"] as? JsonObject)?.s("id")) { "movie", "tvMovie", "video" -> "movie"; "tvSeries", "tvMiniSeries" -> "series"; else -> return@mapIndexedNotNull null }
            Title(tid, type, ((t["titleText"] as? JsonObject)?.s("text")) ?: return@mapIndexedNotNull null, ((t["releaseYear"] as? JsonObject)?.get("year") as? JsonPrimitive)?.intOrNull,
                ((t["primaryImage"] as? JsonObject)?.s("url"))?.let { sized(it, 420) } ?: poster(tid), ((t["ratingsSummary"] as? JsonObject)?.get("aggregateRating") as? JsonPrimitive)?.contentOrNull, i)
        }
    }.onFailure { log.info("IMDb credits for $id not available here (${Utils.friendly(it)}); using Wikidata") }.getOrDefault(emptyList())

    /** Wikidata: every film / series that lists the person in its cast. */
    private fun fromWikidata(nm: String, qid: String): List<Title> {
        val a = if (nm.startsWith("nm")) wikidata(nm, "?p wdt:P345 \"$nm\".") else emptyList()
        return if (a.isEmpty() && Regex("Q\\d+").matches(qid)) wikidata(qid, "BIND(wd:$qid AS ?p)") else a
    }
    private fun wikidata(nm: String, who: String): List<Title> = runCatching {
        val sparql = """SELECT DISTINCT ?tt ?l ?y ?cl WHERE { $who ?f wdt:P161 ?p. ?f wdt:P345 ?tt. FILTER(STRSTARTS(?tt,"tt")) ?f rdfs:label ?l. FILTER(lang(?l)="en") ?f wdt:P31 ?c. ?c rdfs:label ?cl. FILTER(lang(?cl)="en") OPTIONAL{?f wdt:P577 ?d} BIND(YEAR(?d) AS ?y) } LIMIT 800"""
        val r = Net.httpSync("https://query.wikidata.org/sparql?format=json&query=" + Utils.urlEnc(sparql).replace("+", "%20"), headers = mapOf("User-Agent" to UA, "Accept" to "application/sparql-results+json"), timeoutMs = 25_000)
        if (r.code != 200) error("HTTP ${r.code}")
        val rows = ((((Utils.json.parseToJsonElement(r.body) as JsonObject)["results"] as JsonObject)["bindings"]) as JsonArray).map { it as JsonObject }
        fun v(o: JsonObject, k: String) = (o[k] as? JsonObject)?.s("value")
        rows.groupBy { v(it, "tt") }.mapNotNull { (tt, g) ->
            tt ?: return@mapNotNull null
            val classes = g.mapNotNull { v(it, "cl")?.lowercase() }
            val type = when {
                classes.any { it.contains("series") || it.contains("miniseries") || it.contains("television program") || it.contains("tv show") || it.contains("web show") } && classes.none { it == "television film" } -> "series"
                classes.any { it.contains("film") && !it.contains("project") && !it.contains("short") && !it.contains("festival") } -> "movie"
                else -> return@mapNotNull null
            }
            Title(tt, type, v(g.first(), "l") ?: return@mapNotNull null, g.mapNotNull { v(it, "y")?.toIntOrNull() }.minOrNull(), poster(tt), null, 5000)
        }
    }.onFailure { log.warn("Wikidata credits for $nm: ${Utils.friendly(it)}") }.getOrDefault(emptyList())

    /** Cinemeta's search also finds titles by cast name; keep only the ones whose cast list really has the person. */
    private suspend fun fromCinemeta(name: String): List<Title> = coroutineScope {
        val found = runCatching { Meta.search(name) }.getOrNull()?.mapNotNull { it as? JsonObject }.orEmpty().take(24)
        val want = norm(name); val sem = Semaphore(6)
        found.map { o -> async {
            val id = o.s("imdb") ?: return@async null; val type = o.s("type") ?: "movie"
            val m = sem.withPermit { Meta.meta(type, id) } ?: return@async null
            if ((m["cast"] as? JsonArray)?.any { norm((it as? JsonPrimitive)?.contentOrNull.orEmpty()) == want } != true) return@async null
            Title(id, type, o.s("name") ?: return@async null, (o["year"] as? JsonPrimitive)?.intOrNull, o.s("poster") ?: poster(id), o.s("rating"), 3000)
        } }.awaitAll().filterNotNull()
    }

    suspend fun person(idIn: String?, nameIn: String?): JsonObject = withContext(Dispatchers.IO) {
        load()
        var id = idIn?.takeIf { Regex("nm\\d{5,10}").matches(it) }.orEmpty()
        var name = nameIn?.trim().orEmpty()
        var p: P? = null
        if (name.isNotEmpty()) p = one(name).takeIf { id.isEmpty() || it.id == id }
        if (id.isEmpty()) id = p?.id.orEmpty()
        if (name.isEmpty() && id.isNotEmpty()) {   // only the id is known: ask IMDb
            val hit = suggest(id).firstOrNull { it.s("id") == id }
            name = hit?.s("l") ?: id
            p = P(id, name, ((hit?.get("i") as? JsonObject)?.s("imageUrl")).orEmpty(), hit?.s("s").orEmpty())
        }
        val ck = id.ifEmpty { norm(name) }
        credits[ck]?.let { (t, v) -> if (System.currentTimeMillis() - t < 6 * 3600_000L) return@withContext v }
        val w = wiki(name)
        val photo = p?.photo?.takeIf { it.isNotEmpty() }?.let { if (it.contains("media-amazon.com")) sized(it, 600) else it } ?: w?.photo.orEmpty()
        // IMDb first; otherwise Wikidata and Cinemeta together
        val fromIm = if (id.isNotEmpty()) fromImdb(id) else emptyList()
        val (wd, cm) = if (fromIm.size >= 5) emptyList<Title>() to emptyList() else coroutineScope {
            val a = async { if (id.isNotEmpty() || !w?.qid.isNullOrEmpty()) fromWikidata(id, w?.qid.orEmpty()) else emptyList() }
            val b = async { fromCinemeta(name) }
            a.await() to b.await()
        }
        val thisYear = java.time.Year.now().value
        val merged = LinkedHashMap<String, Title>()
        for (t in fromIm + cm + wd) merged.merge(t.imdb, t) { old, new -> Title(old.imdb, old.type, old.name, old.year ?: new.year, if (old.poster.contains("metahub") && !new.poster.contains("metahub")) new.poster else old.poster, old.rating ?: new.rating, minOf(old.rank, new.rank)) }
        val all = merged.values.filter { (it.year ?: 0) <= thisYear + 1 }
            .sortedWith(compareByDescending<Title> { it.year ?: 0 }.thenBy { it.name })
        fun arr(type: String) = JsonArray(all.filter { it.type == type }.take(200).map { t ->
            buildJsonObject { put("imdb", t.imdb); put("type", t.type); put("name", t.name); t.year?.let { put("year", it) }; put("poster", t.poster); t.rating?.let { put("rating", it) } }
        })
        val res = buildJsonObject {
            put("id", id); put("name", p?.name?.ifEmpty { name } ?: name); put("photo", photo)
            (p?.known?.takeIf { it.isNotEmpty() } ?: w?.desc?.takeIf { it.isNotEmpty() })?.let { put("known", it) }
            w?.extract?.takeIf { it.isNotEmpty() }?.let { put("bio", it) }
            put("movies", arr("movie")); put("shows", arr("series"))
            put("source", if (fromIm.isNotEmpty()) "imdb" else "wikidata")
        }
        if (all.isNotEmpty()) credits[ck] = System.currentTimeMillis() to res
        res
    }
}
