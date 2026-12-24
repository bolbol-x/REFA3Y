package com.cloudstreampc.server

import com.cloudstreampc.ext.Subtitles
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Subtitles for the Jellyfin apps - the same engine as the REFA3Y player: OpenSubtitles (English and Arabic) plus the
 * subtitle files a chosen source brings along. They are offered as external text tracks; every file is converted to WebVTT.
 */
object JfSubs {
    class Sub(val lang: String, val label: String, val url: String, val enc: String)
    private class Entry(val at: Long, val job: Deferred<List<Sub>>)
    private val cache = ConcurrentHashMap<String, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val three = mapOf("en" to "eng", "ar" to "ara")
    fun iso3(lang: String) = three[lang.lowercase().take(2)] ?: lang.lowercase().take(3)
    private fun name(l: String) = when (l.lowercase().take(2)) { "ar" -> "Arabic"; "en" -> "English"; else -> l.uppercase() }

    private fun start(key: String, title: String, year: Int?, season: Int?, episode: Int?): Entry {
        cache[key]?.let { if (System.currentTimeMillis() - it.at < 30 * 60_000) return it }
        val e = Entry(System.currentTimeMillis(), scope.async {
            val res = runCatching { Subtitles.search(title, year, season, episode, listOf("en", "ar")) }.getOrDefault(emptyList())
            res.groupBy { it.lang.lowercase().take(2) }.flatMap { (l, rs) ->
                rs.sortedByDescending { it.downloads }.distinctBy { it.url }.take(3).mapIndexed { i, r -> Sub(l, name(l) + (if (i > 0) " " + (i + 1) else "") + (if (r.hearingImpaired) " (SDH)" else ""), r.url, r.encoding) }
            }.sortedBy { if (it.lang == "en") 0 else if (it.lang == "ar") 1 else 2 }
        })
        cache[key] = e
        if (cache.size > 300) cache.entries.minByOrNull { it.value.at }?.let { cache.remove(it.key) }
        return e
    }

    /** Starts the search (if needed) and waits up to [waitMs] for it. Empty while it is still running. */
    suspend fun list(desc: String, title: String, year: Int?, waitMs: Long = 4_000): List<Sub> {
        val p = desc.split(':')
        val tv = p[0] == "re"
        val e = start(desc, title, year, if (tv) p.getOrNull(2)?.toIntOrNull() else null, if (tv) p.getOrNull(3)?.toIntOrNull() else null)
        if (!e.job.isCompleted) withTimeoutOrNull(waitMs) { e.job.await() }
        return if (e.job.isCompleted) runCatching { e.job.getCompleted() }.getOrDefault(emptyList()) else emptyList()
    }
    /** Already-known list only (never waits). */
    fun known(desc: String): List<Sub> = cache[desc]?.takeIf { it.job.isCompleted }?.let { runCatching { it.job.getCompleted() }.getOrNull() } ?: emptyList()

    fun ownSubs(raw: List<com.cloudstreampc.model.RawSub>): List<Sub> =
        raw.filter { it.url.startsWith("http") }.distinctBy { it.url }.take(6).mapIndexed { i, s -> Sub(s.lang.lowercase().take(2).ifBlank { "en" }, name(s.lang) + " (from source)" + (if (i > 0) " " + (i + 1) else ""), s.url, "") }
}
