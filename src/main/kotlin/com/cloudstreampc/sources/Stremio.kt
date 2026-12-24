package com.cloudstreampc.sources

import com.cloudstreampc.db.Db
import com.cloudstreampc.net.Net
import com.cloudstreampc.model.RawLink
import com.cloudstreampc.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

@Serializable data class Addon(val id: String, val name: String, val url: String, val enabled: Boolean = true, val description: String? = null)

/**
 * Stremio addons (Torrentio, MediaFusion, ...). An addon answers GET <base>/stream/<movie|series>/<imdb id>.json with a list of streams.
 * Streams that carry a direct `url` play in REFA3Y. Torrent-only streams (just an info hash) need a debrid service:
 * configure the addon on its own web page (it makes a link with your debrid key in it) and add that link here.
 */
object Stremio {
    private val log = LoggerFactory.getLogger("stremio")
    private val DEFAULTS = listOf(
        Addon("torrentio", "Torrentio Streams", "https://torrentio.strem.fun"),
        Addon("mediafusion", "MediaFusion Streams", "https://mediafusion.elfhosted.com")
    )

    @Synchronized fun list(): List<Addon> {
        if (Db.getSetting("addonsSeeded1") != "1") {
            Db.setSetting("addonsSeeded1", "1")
            if (Db.getSetting("addons") == null) save(DEFAULTS)
        }
        return runCatching { Utils.json.decodeFromString<List<Addon>>(Db.getSetting("addons") ?: "[]") }.getOrDefault(emptyList())
    }
    @Synchronized private fun save(l: List<Addon>) = Db.setSetting("addons", Utils.json.encodeToString(l))

    fun normalize(url: String): String {
        var u = url.trim().replaceFirst(Regex("^stremio://", RegexOption.IGNORE_CASE), "https://")
        u = u.substringBefore('#').substringBefore('?').trimEnd('/')
        if (u.endsWith("/manifest.json", true)) u = u.dropLast("/manifest.json".length)
        return u.trimEnd('/')
    }

    private fun manifest(base: String): JsonObject? = runCatching {
        val r = Net.httpSync("$base/manifest.json", timeoutMs = 15_000)
        if (r.code !in 200..299) null else (Utils.json.parseToJsonElement(r.body) as? JsonObject)?.takeIf { it["resources"] != null && it["id"] != null }
    }.getOrNull()

    /** True when [url] is a Stremio addon (its manifest answers). */
    suspend fun isAddon(url: String): Boolean {
        if (!(url.startsWith("http", true) || url.startsWith("stremio://", true))) return false
        val u = url.trim().substringBefore('?')
        if (u.endsWith("manifest.json", true) || u.startsWith("stremio://", true)) return true
        if (u.endsWith(".json", true) || u.contains("githubusercontent") || u.contains("github.com")) return false   // repository files
        return withContext(Dispatchers.IO) { manifest(normalize(url)) != null }
    }

    suspend fun add(url: String): Addon = withContext(Dispatchers.IO) {
        val base = normalize(url)
        val m = manifest(base) ?: error("That address is not a Stremio addon (no manifest.json answered).")
        val name = (m["name"] as? JsonPrimitive)?.contentOrNull ?: base
        val a = Addon(Utils.sha256(base).take(10), name, base, true, (m["description"] as? JsonPrimitive)?.contentOrNull)
        save(list().filter { it.url != base } + a)
        a
    }
    fun setEnabled(id: String, on: Boolean) = save(list().map { if (it.id == id) it.copy(enabled = on) else it })
    fun remove(id: String) = save(list().filter { it.id != id })

    private val QUAL = Regex("(2160p|4k|1440p|1080p|720p|480p|360p)", RegexOption.IGNORE_CASE)

    /** [id] = "tt1234567" for movies or "tt1234567:season:episode". Returns (playable links, number of torrent-only streams skipped). */
    suspend fun streams(addonId: String, type: String, id: String): Pair<List<RawLink>, Int> = withContext(Dispatchers.IO) {
        val a = list().firstOrNull { it.id == addonId && it.enabled } ?: throw NoSuchElementException("Addon is not enabled")
        val t = if (type == "tv" || type == "series") "series" else "movie"
        val text = Net.httpSync("${a.url}/stream/$t/${id.replace(":", "%3A")}.json", timeoutMs = 25_000).let {
            if (it.code !in 200..299) error("${a.name} answered HTTP ${it.code}")
            it.body
        }
        val arr = ((Utils.json.parseToJsonElement(text) as? JsonObject)?.get("streams") as? JsonArray) ?: JsonArray(emptyList())
        var torrents = 0
        val out = ArrayList<RawLink>()
        for (e in arr) {
            val o = e as? JsonObject ?: continue
            val url = (o["url"] as? JsonPrimitive)?.contentOrNull
            if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) { torrents++; continue }
            val label = listOfNotNull((o["name"] as? JsonPrimitive)?.contentOrNull, (o["title"] as? JsonPrimitive)?.contentOrNull ?: (o["description"] as? JsonPrimitive)?.contentOrNull).joinToString(" ")
            val q = QUAL.find(label)?.value?.lowercase()?.let { if (it == "4k") "2160p" else it }
            val hdr = (((o["behaviorHints"] as? JsonObject)?.get("proxyHeaders") as? JsonObject)?.get("request") as? JsonObject)
                ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap().orEmpty()
            out += RawLink(url, q, "${a.name}: " + label.replace(Regex("\\s+"), " ").trim().take(90), hdr)
        }
        log.info("${a.name} $t $id -> ${out.size} playable, $torrents torrent-only")
        out to torrents
    }
}
