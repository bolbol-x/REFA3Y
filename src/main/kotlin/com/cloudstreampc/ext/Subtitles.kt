package com.cloudstreampc.ext

import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class SubResult(val lang: String, val label: String, val downloads: Int, val hearingImpaired: Boolean, val url: String, val encoding: String, val source: String)

/**
 * Built-in captions. Finds subtitles (English / Arabic first) on OpenSubtitles' public REST endpoint and turns whatever
 * comes back (gzip, zip, SRT, VTT, any text encoding) into clean UTF-8 WebVTT that the browser player can render.
 */
object Subtitles {
    private val log = LoggerFactory.getLogger("subtitles")
    private const val OS_UA = "TemporaryUserAgent"
    private val langCodes = mapOf("en" to "eng", "ar" to "ara", "fr" to "fre", "es" to "spa", "tr" to "tur", "de" to "ger", "it" to "ita", "pt" to "por", "ru" to "rus", "hi" to "hin")

    /** Words that sites add to titles but that never appear in subtitle release names. */
    private val noise = Regex(
        "(?iu)(?<![\\p{L}\\p{N}])(مترجم[ةه]?|مدبلج[ةه]?|اون لاين|أون لاين|اونلاين|كامل[ةه]?|فيلم|مسلسل|انمي|أنمي|حلقة|الحلقة|موسم|الموسم|مشاهدة|تحميل|hd|fhd|4k|1080p|720p|480p|web-?dl|bluray|brrip|hdrip|dvdrip|x264|x265|hevc|season|episode|ep\\d+|s\\d{1,2}e\\d{1,3})(?![\\p{L}\\p{N}])"
    )

    fun clean(title: String): String {
        var t = title.replace(Regex("[\\[(].*?[\\])]"), " ")
        t = t.replace(Regex("[_.]"), " ").replace(noise, " ")
        t = t.replace(Regex("[^\\p{L}\\p{N}' ]"), " ").replace(Regex("\\s+"), " ").trim()
        return t
    }

    fun search(title: String, year: Int?, season: Int?, episode: Int?, langs: List<String>): List<SubResult> {
        val q = clean(title).lowercase().take(80)
        if (q.isBlank()) return emptyList()
        val out = ConcurrentHashMap<String, List<SubResult>>()
        langs.distinct().mapNotNull { l -> langCodes[l.lowercase()]?.let { l.lowercase() to it } }.map { (short, code) ->
            Thread {
                try { out[short] = searchOne(q, year, season, episode, short, code) }
                catch (t: Throwable) { log.warn("OpenSubtitles search failed ($short): ${Utils.friendly(t)}"); out[short] = emptyList() }
            }.apply { isDaemon = true; start() }
        }.forEach { it.join(25_000) }
        return langs.distinct().flatMap { out[it.lowercase()] ?: emptyList() }
    }

    private fun searchOne(q: String, year: Int?, season: Int?, episode: Int?, short: String, code: String): List<SubResult> {
        val parts = ArrayList<String>()   // OpenSubtitles needs these in alphabetical order
        if (episode != null && season != null) parts += "episode-$episode"
        parts += "query-" + URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        if (episode != null && season != null) parts += "season-$season"
        parts += "sublanguageid-$code"
        val url = "https://rest.opensubtitles.org/search/" + parts.joinToString("/")
        val r = Net.httpSync(url, headers = mapOf("User-Agent" to OS_UA, "Accept" to "application/json"), timeoutMs = 20_000)
        if (r.code != 200) error("HTTP ${r.code}")
        val arr = Utils.json.parseToJsonElement(r.body) as? JsonArray ?: return emptyList()
        fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull ?: ""
        val items = arr.mapNotNull { it as? JsonObject }.filter {
            val fmt = it.s("SubFormat").lowercase()
            (fmt == "srt" || fmt == "vtt") && it.s("SubBad") != "1" && it.s("SubDownloadLink").isNotBlank()
        }
        return items.sortedWith(
            compareByDescending<JsonObject> { year != null && it.s("MovieYear") == year.toString() }
                .thenByDescending { it.s("SubDownloadsCnt").toIntOrNull() ?: 0 }
        ).take(8).map {
            SubResult(short, it.s("SubFileName").ifBlank { it.s("MovieReleaseName") }, it.s("SubDownloadsCnt").toIntOrNull() ?: 0,
                it.s("SubHearingImpaired") == "1", it.s("SubDownloadLink"), it.s("SubEncoding"), "OpenSubtitles")
        }
    }

    // ---------------------------------------------------------------- download + convert
    private val cache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 40
    }

    /** Returns WebVTT text (UTF-8). Throws with a readable message if the file can't be had. */
    fun fetchAsVtt(url: String, encHint: String?, lang: String?): String {
        synchronized(cache) { cache[url]?.let { return it } }
        val host = runCatching { java.net.URI(url).host ?: "" }.getOrDefault("")
        val headers = if (host.endsWith("opensubtitles.org")) mapOf("User-Agent" to OS_UA) else emptyMap()
        var bytes: ByteArray? = null
        var last = "download failed"
        for (attempt in 1..3) {
            try {
                val b = Net.getBytes(url, 30_000, headers)
                val head = String(b, 0, minOf(b.size, 200), Charsets.ISO_8859_1).trimStart().lowercase()
                if (head.startsWith("sorry") || head.startsWith("<!doctype") || head.startsWith("<html")) { last = "the subtitle server is busy, try again in a moment"; Thread.sleep(1200L * attempt); continue }
                bytes = b; break
            } catch (t: Throwable) { last = Utils.friendly(t); Thread.sleep(600L * attempt) }
        }
        if (bytes == null) error(last)
        val text = decode(unpack(bytes), encHint, lang)
        val vtt = toVtt(text)
        if (!vtt.contains("-->")) error("this file has no subtitle lines")
        synchronized(cache) { cache[url] = vtt }
        return vtt
    }

    /** gzip / zip / plain -> raw subtitle bytes. */
    fun unpack(b: ByteArray): ByteArray {
        if (b.size > 2 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte()) return GZIPInputStream(ByteArrayInputStream(b)).use { com.cloudstreampc.util.Utils.readUpTo(it, 6_000_000) }
        if (b.size > 4 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()) {
            ZipInputStream(ByteArrayInputStream(b)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val n = e.name.lowercase()
                    if (n.endsWith(".srt") || n.endsWith(".vtt")) return com.cloudstreampc.util.Utils.readUpTo(z, 6_000_000)
                }
            }
            error("the zip has no .srt or .vtt file")
        }
        return b
    }

    /** UTF-8 if it is valid UTF-8, otherwise the declared encoding, otherwise a sensible legacy code page for the language. */
    fun decode(b: ByteArray, encHint: String?, lang: String?): String {
        var bytes = b
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) bytes = bytes.copyOfRange(3, bytes.size)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        try {
            return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) { }
        val candidates = listOfNotNull(
            encHint?.takeIf { it.isNotBlank() && !it.equals("UTF-8", true) },
            if (lang == "ar") "windows-1256" else null, "windows-1252"
        )
        for (c in candidates) runCatching { return String(bytes, Charset.forName(c)) }
        return String(bytes, Charsets.ISO_8859_1)
    }

    /** SRT (or anything close) -> WebVTT. */
    fun toVtt(text: String): String {
        var t = text.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "").trim()
        if (t.startsWith("WEBVTT")) return t + "\n"
        t = t.replace(Regex("(\\d{1,2}:\\d{2}:\\d{2}),(\\d{1,3})")) { m -> m.groupValues[1] + "." + m.groupValues[2].padEnd(3, '0') }
        t = t.replace(Regex("(\\d{1,2}:\\d{2}),(\\d{3})(?=\\s*-->|\\s*$)")) { m -> m.groupValues[1] + "." + m.groupValues[2] }
        return "WEBVTT\n\n$t\n"
    }
}
