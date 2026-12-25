package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.model.RawLink
import com.cloudstreampc.sources.Embeds
import com.cloudstreampc.sources.Stremio
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * The "version / source" choice for Jellyfin apps: the same servers that REFA3Y's own title page offers
 * (embed servers, Stremio addons, and every extension - Akwam, UHD Movies, the Arabic repo ... - that really has the title).
 * Jellyfin shows several MediaSources of one item as a "Version" picker; the id of a source is "<itemId>_<key>".
 */
object JfSources {
    private val log = LoggerFactory.getLogger("jf-sources")

    class Src(val key: String, val label: String)
    class Member(val url: String, val season: Int?, val name: String)
    class ExtHit(val ext: String, val label: String, val members: List<Member>)

    const val AUTO = "auto"
    val AUTO_SRC = Src(AUTO, "Auto (best available)")

    // ------------------------------------------------------------------ matching names the way the title page does
    private val NOISE = Regex("(?<![\\p{L}\\p{N}])(?:مسلسل|مسلسلات|فيلم|افلام|أفلام|انمي|أنمي|مترجم[ةه]?|مدبلج[ةه]?|كامل[ةه]?|اون\\s*لاين|أون\\s*لاين|اونلاين|مشاهدة|تحميل|اغنية|برنامج|full|online|dubbed|subbed|complete)(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
    private val ORD = mapOf("first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6, "seventh" to 7, "eighth" to 8, "ninth" to 9, "tenth" to 10)
    private val AR_ORD = mapOf("الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثانى" to 2, "الثالث" to 3, "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7, "الثامن" to 8, "التاسع" to 9, "العاشر" to 10)
    private val SEASON_RES = listOf(
        Regex("(?:^|[\\s\\-–—:|(\\[,.])(?:the\\s+)?(\\d{1,2})(?:st|nd|rd|th)\\s+season(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE),
        Regex("(?:^|[\\s\\-–—:|(\\[,.])seasons?\\s*[-:.]?\\s*(\\d{1,2}|${ORD.keys.joinToString("|")})(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE),
        Regex("(?:^|[\\s\\-–—:|(\\[,.])s(\\d{1,2})(?:\\s*e\\d{1,3})?(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE),
        Regex("(?:^|[\\s\\-–—:|(\\[,.])(?:ال)?موسم\\s*[-:]?\\s*(\\d{1,2}|${AR_ORD.keys.joinToString("|")})(?![\\p{L}\\p{N}])")
    )
    fun normalize(s: String): String = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFKD)
        .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640\\u0300-\\u036f]"), "")
        .replace(Regex("[أإآٱ]"), "ا").replace('ى', 'ي').replace('ة', 'ه').replace("&", " and ")
        .replace(Regex("[^\\p{L}\\p{N}\\s]"), "").replace(Regex("\\s+"), " ").trim().removePrefix("the ")

    class Parsed(val norm: String, val season: Int?, val year: Int?, val hadSeason: Boolean)
    fun parse(name: String): Parsed {
        var s = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)
        var season: Int? = null; var had = false
        for (re in SEASON_RES) {
            val m = re.find(s) ?: continue
            val w = m.groupValues[1]
            season = w.toIntOrNull() ?: ORD[w.lowercase()] ?: AR_ORD[w]; had = true
            s = s.replace(m.value, " "); break
        }
        var year = Regex("[(\\[](\\d{4})[)\\]]").find(s)?.groupValues?.get(1)?.toIntOrNull()
        s = s.replace(Regex("[(\\[][^)\\]]*[)\\]]"), " ").replace(NOISE, " ")
        s = s.replace(Regex("(?:^|\\s)(?:s\\d{1,2}\\s*)?e\\d{1,3}(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE), " ")
        var base = s.replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—', ':', '|', ',', '.')
        Regex("^(.+?)[\\s(\\-–—]+((?:19|20)\\d{2})\\)?$").find(base)?.let { base = it.groupValues[1].trim(); if (year == null) year = it.groupValues[2].toIntOrNull() }
        return Parsed(normalize(base), season, year, had)
    }

    // ------------------------------------------------------------------ which extensions have the title (cached, searched in the background)
    /** A running (or finished) search of all extensions for one title; hits appear as the extensions answer. */
    class Probe(val at: Long = System.currentTimeMillis()) {
        val hits = java.util.concurrent.CopyOnWriteArrayList<ExtHit>()
        val done = CompletableDeferred<Unit>()
    }
    private val probes = ConcurrentHashMap<String, Probe>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(10)

    private fun clean(s: String) = s.replace(Regex("[:!*?\"“”()\\[\\]]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun probeKey(title: String, year: Int?, tv: Boolean) = "${normalize(title)}|${year ?: 0}|$tv"

    fun startProbe(title: String, year: Int?, tv: Boolean): Probe {
        val key = probeKey(title, year, tv)
        probes[key]?.let { if (System.currentTimeMillis() - it.at < 30 * 60_000) return it }
        val p = Probe()
        probes[key] = p
        if (probes.size > 200) probes.entries.minByOrNull { it.value.at }?.let { probes.remove(it.key) }
        scope.launch { try { runProbe(p, title, year, tv) } finally { p.done.complete(Unit) } }
        return p
    }

    private suspend fun runProbe(out: Probe, title: String, year: Int?, tv: Boolean) = coroutineScope {
        val want = normalize(title)
        val exts = Db.enabledJsExtensions().filter { !it.builtin }
        val queries = listOf(clean(title), clean(title.split(Regex("[:–—]"))[0])).filter { it.length > 2 }.distinct()
        val t0 = System.currentTimeMillis()
        exts.map { e ->
            async {
                gate.withPermit {
                    withTimeoutOrNull(15_000) {
                        for (q in queries) {
                            val g = runCatching { ExtensionManager.search(q, "all", 1, e.internalName) }.getOrNull()?.firstOrNull() ?: continue
                            if (g.error != null) break
                            val ms = ArrayList<Member>()
                            for (it in g.items) {
                                val p = parse(it.name)
                                if (p.norm != want) continue
                                val y = it.year ?: p.year
                                if (!tv) {
                                    if (p.hadSeason) continue
                                    if (year != null && y != null && kotlin.math.abs(y - year) > 1) continue
                                    if (Regex("/series?/|/tv/", RegexOption.IGNORE_CASE).containsMatchIn(it.url) && it.type?.contains("movie", true) != true) continue
                                } else if (year != null && y != null && !p.hadSeason && kotlin.math.abs(y - year) > 3) continue
                                ms += Member(it.url, p.season, it.name)
                            }
                            if (ms.isNotEmpty()) { out.hits += ExtHit(e.internalName, e.name, ms); break }
                        }
                    }
                }
            }
        }.awaitAll()
        log.info("sources for '$title' ($year): ${out.hits.joinToString { it.label }.ifEmpty { "none among ${exts.size} extensions" }} in ${(System.currentTimeMillis() - t0) / 1000.0} s")
    }

    /** All servers to offer for one title: auto, embed servers, addons and the extensions that have it (waits a few seconds for the search). */
    suspend fun list(title: String, year: Int?, tv: Boolean, imdb: String, waitMs: Long = 6_000): List<Src> {
        val out = ArrayList<Src>(); out += AUTO_SRC
        val probe = startProbe(title, year, tv)
        withTimeoutOrNull(waitMs) { probe.done.await() }
        val hits = probe.hits.toList()
        hits.forEach { out += Src("x-" + safe(it.ext), it.label) }
        for (d in Embeds.ALL) if (com.cloudstreampc.server.Admin.embedEnabled(d.id)) out += Src("e-" + d.id, d.name)
        for (a in runCatching { Stremio.list() }.getOrDefault(emptyList()).filter { it.enabled }) out += Src("a-" + safe(a.id), a.name + " (Stremio)")
        return out
    }
    fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9]"), "")

    // ------------------------------------------------------------------ getting a link from one chosen server
    private fun qualityOf(l: RawLink): Int = Regex("(\\d{3,4})p?").find(l.quality.orEmpty() + " " + l.name.orEmpty())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 240..4320 } ?: 0
    /** Playable links, best first: the highest quality up to 1080p (TV apps cope with that), then unknown quality, then bigger ones smallest-first. */
    fun ranked(links: List<RawLink>): List<RawLink> {
        val ok = links.filter { it.url.startsWith("http://") || it.url.startsWith("https://") }.distinctBy { it.url }
        return ok.filter { qualityOf(it) in 1..1080 }.sortedByDescending { qualityOf(it) } + ok.filter { qualityOf(it) == 0 } + ok.filter { qualityOf(it) > 1080 }.sortedBy { qualityOf(it) }
    }
    fun best(links: List<RawLink>): RawLink? = ranked(links).firstOrNull()

    private fun epNumber(e: com.cloudstreampc.model.Episode): Int? = e.episode ?: Regex("(?:^|[^\\d])(\\d{1,4})(?:[^\\d]|$)").find(e.name)?.groupValues?.get(1)?.toIntOrNull()

    /** Link from one extension for [season]x[episode] (or the movie). */
    private val linkSubs = java.util.concurrent.ConcurrentHashMap<String, List<com.cloudstreampc.model.RawSub>>()
    fun subsOf(linkUrl: String): List<com.cloudstreampc.model.RawSub> = linkSubs[linkUrl].orEmpty()
    suspend fun viaExtension(hit: ExtHit, tv: Boolean, season: Int, episode: Int, accept: suspend (RawLink) -> Boolean = { true }): RawLink? {
        val cands = if (tv) hit.members.filter { it.season == season } + hit.members.filter { it.season == null } else hit.members.take(3)
        for (m in cands.distinctBy { it.url }) {
            try {
                val (_, d) = ExtensionManager.load(hit.ext, m.url)
                var eps = d.episodes
                val pick = if (tv) {
                    if (m.season == null) eps = eps.filter { (it.season ?: 1) == season }
                    eps.firstOrNull { epNumber(it) == episode } ?: if (eps.size == 1 && episode == 1) eps[0] else null
                } else eps.firstOrNull()
                if (pick == null) continue
                val (_, links, subs) = ExtensionManager.links(hit.ext, pick.data)
                // several links per title: the first one that really answers wins (a dead host is the most common reason for "cannot play")
                for (l in ranked(links).take(4)) if (accept(l)) { if (subs.isNotEmpty()) linkSubs[l.url] = subs; return l }
            } catch (t: Throwable) { log.info("${hit.label}: ${Utils.friendly(t)}") }
        }
        return null
    }

    suspend fun viaAddon(addonId: String, tv: Boolean, imdb: String, season: Int, episode: Int): RawLink? {
        val a = Stremio.list().firstOrNull { safe(it.id).equals(addonId, true) && it.enabled } ?: return null
        val (raw, _) = runCatching { Stremio.streams(a.id, if (tv) "series" else "movie", if (tv) "$imdb:$season:$episode" else imdb) }.getOrNull() ?: return null
        return best(raw)
    }

    suspend fun hits(title: String, year: Int?, tv: Boolean): List<ExtHit> { val p = startProbe(title, year, tv); withTimeoutOrNull(30_000) { p.done.await() }; return p.hits.toList() }
}
