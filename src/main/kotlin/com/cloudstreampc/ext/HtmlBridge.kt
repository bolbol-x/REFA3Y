package com.cloudstreampc.ext

import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.atomic.AtomicInteger

/** Jsoup-backed document store with a small LRU. One per extension runtime. */
class HtmlBridge(private val capacity: Int = 24) {
    private val ids = AtomicInteger(0)
    private val docs = object : LinkedHashMap<Int, Document>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Document>?) = size > capacity
    }

    fun parse(html: String, baseUrl: String): String {
        val id = ids.incrementAndGet()
        val doc = Jsoup.parse(html, baseUrl)
        synchronized(docs) { docs[id] = doc }
        return id.toString()
    }

    private val urlAttrs = setOf("href", "src", "action", "poster", "data-src", "data-href", "data-url", "data-original")

    private fun attrValue(el: Element, name: String): String {
        val raw = el.attr(name)
        if (name.lowercase() in urlAttrs && raw.isNotBlank()) {
            val abs = runCatching { el.absUrl(name) }.getOrDefault("")
            if (abs.isNotBlank()) return abs
        }
        return raw
    }

    private fun elJson(el: Element): JsonObject = buildJsonObject {
        put("tag", el.tagName())
        put("text", el.text())
        put("html", el.outerHtml())
        put("_p", el.cssSelector())
        put("attrs", buildJsonObject { el.attributes().forEach { a -> put(a.key, attrValue(el, a.key)) } })
    }

    /** modes: els | first | text | attr.  Returns JSON text; "__expired__" if the doc was evicted; "!msg" on bad selector. */
    fun query(id: String, selector: String, mode: String, attr: String): String {
        val doc = synchronized(docs) { docs[id.toIntOrNull() ?: -1] } ?: return "__expired__"
        val els = try { doc.select(selector) } catch (t: Throwable) { return "!" + (t.message ?: "invalid selector").lines().first() }
        val out: JsonElement = when (mode) {
            "first" -> els.firstOrNull()?.let { elJson(it) } ?: JsonNull
            "text" -> JsonArray(els.map { JsonPrimitive(it.text()) })
            "attr" -> JsonArray(els.mapNotNull { e -> attrValue(e, attr).takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) } })
            else -> JsonArray(els.take(3000).map { elJson(it) })
        }
        return out.toString()
    }
}
