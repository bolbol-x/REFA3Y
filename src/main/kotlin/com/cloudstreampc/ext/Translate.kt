package com.cloudstreampc.ext

import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Turns Arabic (or other non-Latin) titles, descriptions and episode names into English so the whole site reads in English. */
object Translate {
    private val log = LoggerFactory.getLogger("translate")
    private val cache = ConcurrentHashMap<String, String>()
    private val file by lazy { File(Utils.dataDir, "cache/translate.json").also { it.parentFile.mkdirs() } }
    private val pool = Executors.newFixedThreadPool(5) { r -> Thread(r, "translate").apply { isDaemon = true } }
    @Volatile private var loaded = false
    @Volatile private var dirty = false
    private val NON_LATIN = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")

    fun needs(s: String) = NON_LATIN.containsMatchIn(s)

    private fun load() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching { if (file.exists()) (Utils.json.parseToJsonElement(file.readText()) as? JsonObject)?.forEach { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { cache[k] = it } } }
                .onFailure { log.warn("translation cache unreadable: ${it.message}") }
            loaded = true
        }
    }

    private fun save() {
        if (!dirty) return
        synchronized(this) {
            if (!dirty) return
            runCatching {
                if (cache.size > 20_000) cache.keys.take(cache.size - 15_000).forEach { cache.remove(it) }
                file.writeText(buildJsonObject { cache.forEach { (k, v) -> put(k, v) } }.toString())
                dirty = false
            }
        }
    }

    /** Same order as [texts]. Text that already is English, or can't be translated right now, comes back unchanged. */
    fun translate(texts: List<String>): List<String> {
        load()
        val todo = texts.filter { needs(it) && !cache.containsKey(it) }.distinct()
        todo.map { t -> pool.submit { runCatching { one(t) }.onFailure { log.warn("translate failed: ${Utils.friendly(it)}") } } }
            .forEach { runCatching { it.get(40, java.util.concurrent.TimeUnit.SECONDS) } }
        save()
        return texts.map { cache[it] ?: it }
    }

    private fun one(text: String) {
        val chunks = chunk(text.trim(), 800)
        val out = ArrayList<String>()
        for (c in chunks) out += (google(c) ?: myMemory(c) ?: return)
        val joined = out.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        if (joined.isNotBlank() && !needs(joined)) { cache[text] = joined; dirty = true }
    }

    private fun chunk(t: String, max: Int): List<String> {
        if (t.length <= max) return listOf(t)
        val out = ArrayList<String>(); val sb = StringBuilder()
        for (part in t.split(Regex("(?<=[.!?؟۔\\n])\\s*"))) {
            if (sb.length + part.length > max && sb.isNotEmpty()) { out += sb.toString(); sb.setLength(0) }
            if (part.length > max) { part.chunked(max).forEach { out += it } } else sb.append(part).append(' ')
        }
        if (sb.isNotBlank()) out += sb.toString()
        return out
    }

    private fun google(q: String): String? = try {
        val r = Net.httpSync("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=en&q=" + URLEncoder.encode(q, "UTF-8"), timeoutMs = 12_000)
        if (r.code != 200) null else {
            val el = Utils.json.parseToJsonElement(r.body)
            val first = (el as? JsonArray)?.firstOrNull()
            when (first) {
                is JsonPrimitive -> first.contentOrNull
                is JsonArray -> (first.firstOrNull() as? JsonPrimitive)?.contentOrNull
                else -> null
            }
        }
    } catch (_: Throwable) { null }

    private fun myMemory(q: String): String? = try {
        val r = Net.httpSync("https://api.mymemory.translated.net/get?langpair=ar%7Cen&q=" + URLEncoder.encode(q.take(480), "UTF-8"), timeoutMs = 12_000)
        val t = ((Utils.json.parseToJsonElement(r.body) as? JsonObject)?.get("responseData") as? JsonObject)?.get("translatedText")?.let { (it as? JsonPrimitive)?.contentOrNull }
        t?.takeIf { r.code == 200 && !it.contains("MYMEMORY WARNING", true) && it.isNotBlank() }
    } catch (_: Throwable) { null }
}
