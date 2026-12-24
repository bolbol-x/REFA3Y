package com.cloudstreampc.ext

import com.cloudstreampc.model.*
import com.cloudstreampc.util.*
import kotlinx.serialization.json.*

/** Turns whatever an extension returned into clean DTOs. Missing/odd fields are tolerated, never fatal. */
object Parsing {
    private val POSTER = arrayOf("poster", "posterUrl", "image", "img", "thumbnail", "thumb", "cover", "icon")

    fun item(el: JsonElement): Item? {
        val o = el as? JsonObject ?: return null
        val url = o.firstStr("url", "link", "href", "id", "data") ?: return null
        val name = o.firstStr("name", "title", "label") ?: url
        return Item(name, url, o.firstStr("type", "kind"), o.firstStr(*POSTER), o["year"].intOrNull(), o.firstStr("lang", "language"))
    }

    fun items(el: JsonElement?): List<Item> = when (el) {
        is JsonArray -> el.mapNotNull { item(it) }
        is JsonObject -> el.firstArr("items", "results", "list", "data")?.mapNotNull { item(it) } ?: listOfNotNull(item(el))
        else -> emptyList()
    }

    fun sections(el: JsonElement?): List<Section> {
        val arr = when (el) {
            is JsonArray -> el
            is JsonObject -> el.firstArr("sections", "rows", "items", "data") ?: JsonArray(listOf(el))
            else -> return emptyList()
        }
        val out = mutableListOf<Section>()
        val loose = mutableListOf<Item>()
        for (e in arr) {
            val o = e as? JsonObject ?: continue
            val inner = o.firstArr("items", "list", "results", "data")
            if (inner != null) {
                val its = inner.mapNotNull { item(it) }
                if (its.isNotEmpty()) out += Section(o.firstStr("title", "name", "section", "label") ?: "Items", its)
            } else item(o)?.let { loose += it }
        }
        if (loose.isNotEmpty()) out += Section("More", loose)
        return out
    }

    fun episode(el: JsonElement, fallbackName: String, idx: Int): Episode? = when (el) {
        is JsonPrimitive -> el.str()?.let { Episode(fallbackName + " " + (idx + 1), it) }
        is JsonObject -> {
            val data = el.firstStr("data", "url", "link", "id") ?: (el["data"]?.takeIf { it !is JsonNull }?.toString())
            data?.let {
                val ep = el["episode"].intOrNull() ?: el["ep"].intOrNull() ?: el["number"].intOrNull()
                Episode(
                    el.firstStr("name", "title") ?: (if (ep != null) "Episode $ep" else "$fallbackName ${idx + 1}"),
                    it, ep, el["season"].intOrNull(), el.firstStr(*POSTER)
                )
            }
        }
        else -> null
    }

    fun load(el: JsonElement, requestedUrl: String, provider: String, internalName: String): LoadResult {
        val o = el as? JsonObject ?: error("load() must return an object, got ${el::class.simpleName}")
        val title = o.firstStr("title", "name") ?: "Untitled"
        val eps = (o.firstArr("episodes", "videos", "parts")?.mapIndexedNotNull { i, e -> episode(e, title, i) }).orEmpty().toMutableList()
        if (eps.isEmpty()) {
            val data = o.firstStr("data", "dataUrl", "playUrl") ?: requestedUrl
            eps += Episode(title, data)
        }
        return LoadResult(
            title, o.firstStr("description", "plot", "synopsis", "overview"), o.firstStr(*POSTER), o["year"].intOrNull(),
            o.firstStr("type", "kind"), eps, provider, internalName, requestedUrl
        )
    }

    private fun link(el: JsonElement): RawLink? = when (el) {
        is JsonPrimitive -> el.str()?.let { RawLink(it) }
        is JsonObject -> {
            val u = el.firstStr("url", "link", "src", "file", "stream")
            val q = el["quality"]?.let { (it as? JsonPrimitive)?.contentOrNull?.let { s -> if (s.all(Char::isDigit)) "${s}p" else s } }
            u?.let {
                RawLink(
                    it, q, el.firstStr("name", "label", "title"),
                    (el["headers"] as? JsonObject)?.mapNotNull { (k, v) -> v.str()?.let { s -> k to s } }?.toMap().orEmpty(),
                    (el["proxy"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    (el["hls"] as? JsonPrimitive)?.booleanOrNull ?: false
                )
            }
        }
        else -> null
    }

    /** Captions an extension handed over next to its links: [{lang, url}] under "subtitles" / "subs" / "captions". */
    fun subtitles(el: JsonElement?): List<RawSub> {
        val arr = (el as? JsonObject)?.firstArr("subtitles", "subs", "captions") ?: return emptyList()
        return arr.mapNotNull { s ->
            val o = s as? JsonObject ?: return@mapNotNull null
            val url = o.firstStr("url", "file", "src") ?: return@mapNotNull null
            if (!url.startsWith("http")) return@mapNotNull null
            RawSub(o.firstStr("lang", "language", "label", "name") ?: "", url)
        }
    }

    fun links(el: JsonElement?): List<RawLink> = when (el) {
        is JsonArray -> el.mapNotNull { link(it) }
        is JsonObject -> el.firstArr("links", "sources", "streams", "data")?.mapNotNull { link(it) } ?: listOfNotNull(link(el))
        is JsonPrimitive -> listOfNotNull(link(el))
        else -> emptyList()
    }
}
