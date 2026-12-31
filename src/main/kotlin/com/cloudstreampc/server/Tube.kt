package com.cloudstreampc.server

import com.cloudstreampc.db.Db
import com.cloudstreampc.util.Utils
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Refa3y-tube: user-added YouTube channels, newest uploads via public channel RSS (no API key).
 *  Channels and the per-channel feed cache live in Db settings, so every device on the LAN
 *  shares the same list and the cache survives restarts. Cache TTL 30 minutes; a stale
 *  cache is served when YouTube cannot be reached. */
object Tube {
    private const val CHANNELS_KEY = "tube.channels"
    private const val CACHE_KEY = "tube.cache"
    private const val TTL_MS = 30L * 60 * 1000
    private val lock = Any()
    private val UC = Regex("""UC[\w-]{22}""")

    private fun channels(): MutableList<JsonObject> {
        val raw = runCatching { Db.getSetting(CHANNELS_KEY) }.getOrNull() ?: return mutableListOf()
        val arr = runCatching { Utils.json.parseToJsonElement(raw) as JsonArray }.getOrNull() ?: return mutableListOf()
        return arr.mapNotNull { it as? JsonObject }.toMutableList()
    }

    private fun saveChannels(list: List<JsonObject>) =
        Db.setSetting(CHANNELS_KEY, JsonArray(list).toString())

    private fun cache(): MutableMap<String, JsonObject> {
        val raw = runCatching { Db.getSetting(CACHE_KEY) }.getOrNull() ?: return mutableMapOf()
        val obj = runCatching { Utils.json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: return mutableMapOf()
        return obj.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.toMap().toMutableMap()
    }

    private fun saveCache(map: Map<String, JsonObject>) =
        Db.setSetting(CACHE_KEY, JsonObject(map).toString())

    private fun fetch(url: String, maxBytes: Int = 2_000_000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        if (c.responseCode !in 200..299) throw IllegalStateException("YouTube answered HTTP " + c.responseCode)
        return c.inputStream.use { String(Utils.readUpTo(it, maxBytes), Charsets.UTF_8) }
    }

    private fun decode(s: String): String {
        var out = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&#39;", "'")
        out = Regex("""&#(\d+);""").replace(out) { m ->
            m.groupValues[1].toIntOrNull()?.let { Character.toString(it) } ?: m.value
        }
        return out.replace("&amp;", "&").trim()
    }

    /** Accepts a UC channel id, channel/@handle URL, bare @handle, or a video URL. Returns id to name (name may be blank). */
    private fun resolve(inputRaw: String): Pair<String, String> {
        val input = inputRaw.trim()
        require(input.isNotEmpty()) { "Paste a channel link, @handle, or channel ID" }
        UC.find(input)?.let { m ->
            // a bare UC id or a /channel/UC... URL; a video URL never contains one
            if (!input.contains("watch") && !input.contains("youtu.be")) return m.value to ""
        }
        val videoId = Regex("""(?:watch\?v=|youtu\.be/|shorts/|embed/)([\w-]{11})""").find(input)?.groupValues?.get(1)
        if (videoId != null) {
            val o = Utils.json.parseToJsonElement(
                fetch("https://www.youtube.com/oembed?url=" + URLEncoder.encode("https://www.youtube.com/watch?v=$videoId", "UTF-8") + "&format=json", 100_000)
            ) as JsonObject
            val authorUrl = (o["author_url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val authorName = (o["author_name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (authorUrl.isBlank()) throw IllegalStateException("Could not find that video's channel")
            val (id, _) = resolve(authorUrl)
            return id to authorName
        }
        val handle = Regex("""@([\w.\-]+)""").find(input)?.groupValues?.get(1)
            ?: throw IllegalStateException("Could not read that as a channel. Paste a channel link, @handle, channel ID, or a video link.")
        val page = fetch("https://www.youtube.com/@$handle")
        val id = Regex(""""channelId":"(UC[\w-]{22})"""").find(page)?.groupValues?.get(1)
            ?: Regex(""""externalId":"(UC[\w-]{22})"""").find(page)?.groupValues?.get(1)
            ?: Regex("""youtube\.com/channel/(UC[\w-]{22})""").find(page)?.groupValues?.get(1)
            ?: throw IllegalStateException("Channel @$handle not found")
        val name = Regex("""<meta property="og:title" content="([^"]+)"""").find(page)?.groupValues?.get(1)
            ?.let { decode(it).removeSuffix(" - YouTube") }.orEmpty()
        return id to name
    }

    /** Fetch + parse one channel RSS feed. Returns channel name to videos. */
    private fun fetchFeed(channelId: String): Pair<String, List<JsonObject>> {
        val xml = fetch("https://www.youtube.com/feeds/videos.xml?channel_id=$channelId", 1_000_000)
        val head = xml.substringBefore("<entry>")
        val channelName = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
            .find(head)?.groupValues?.get(1)?.let { decode(it) }.orEmpty()
        val videos = xml.split("<entry>").drop(1).mapNotNull { e ->
            val vid = Regex("""<yt:videoId>(.*?)</yt:videoId>""").find(e)?.groupValues?.get(1)?.trim()
                ?: return@mapNotNull null
            val title = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
                .find(e)?.groupValues?.get(1)?.let { decode(it) }.orEmpty()
            val published = Regex("""<published>(.*?)</published>""").find(e)?.groupValues?.get(1)?.trim().orEmpty()
            val thumb = Regex("""<media:thumbnail url="([^"]+)"""").find(e)?.groupValues?.get(1)
                ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
            buildJsonObject {
                put("id", vid); put("title", title); put("published", published)
                put("thumb", thumb); put("channelId", channelId); put("channel", channelName)
            }
        }
        return channelName to videos
    }

    /** Cached feed for one channel. Returns videos, fetchedAt, fromCache, error. */
    private fun feed(channelId: String, force: Boolean): Triple<List<JsonElement>, Long, String?> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val hit = cache()[channelId]
            val fetchedAt = (hit?.get("fetchedAt") as? JsonPrimitive)?.longOrNull ?: 0L
            val cachedVideos = (hit?.get("videos") as? JsonArray)?.toList().orEmpty()
            if (!force && hit != null && now - fetchedAt < TTL_MS) return Triple(cachedVideos, fetchedAt, null)
            return try {
                val (_, videos) = fetchFeed(channelId)
                val map = cache()
                map[channelId] = buildJsonObject {
                    put("fetchedAt", now); put("videos", JsonArray(videos))
                }
                saveCache(map)
                Triple(videos, now, null)
            } catch (e: Exception) {
                if (hit != null) Triple(cachedVideos, fetchedAt, "YouTube unreachable, showing cached videos")
                else Triple(emptyList(), 0L, e.message ?: "Could not load channel feed")
            }
        }
    }

    fun listChannels(): JsonObject = buildJsonObject {
        put("channels", JsonArray(channels()))
        put("cacheTtlMinutes", TTL_MS / 60000)
    }

    fun addChannel(input: String): JsonObject {
        val (id, resolvedName) = resolve(input)
        // validate + warm the cache; also gives us the real channel name
        val (feedName, _) = fetchFeed(id)
        synchronized(lock) {
            val list = channels()
            val name = feedName.ifBlank { resolvedName }.ifBlank { id }
            val existing = list.indexOfFirst { (it["id"] as? JsonPrimitive)?.contentOrNull == id }
            val entry = buildJsonObject { put("id", id); put("name", name); put("addedAt", System.currentTimeMillis()) }
            if (existing >= 0) list[existing] = entry else list.add(entry)
            saveChannels(list)
            return buildJsonObject { put("channel", entry); put("channels", JsonArray(list)) }
        }
    }

    fun removeChannel(id: String): JsonObject = synchronized(lock) {
        val list = channels().filter { (it["id"] as? JsonPrimitive)?.contentOrNull != id }
        saveChannels(list)
        val map = cache(); if (map.remove(id) != null) saveCache(map)
        buildJsonObject { put("channels", JsonArray(list)) }
    }

    fun feedAll(force: Boolean): JsonObject {
        val list = channels()
        val all = mutableListOf<JsonElement>()
        val errors = mutableListOf<JsonObject>()
        var oldestFetch = Long.MAX_VALUE
        for (ch in list) {
            val id = (ch["id"] as? JsonPrimitive)?.contentOrNull ?: continue
            val (videos, fetchedAt, error) = feed(id, force)
            all.addAll(videos)
            if (fetchedAt in 1 until oldestFetch) oldestFetch = fetchedAt
            if (error != null) errors.add(buildJsonObject {
                put("channelId", id)
                put("channel", (ch["name"] as? JsonPrimitive)?.contentOrNull ?: id)
                put("error", error)
            })
        }
        val sorted = all.sortedByDescending {
            ((it as? JsonObject)?.get("published") as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        return buildJsonObject {
            put("channels", JsonArray(list))
            put("videos", JsonArray(sorted))
            put("errors", JsonArray(errors))
            put("cacheTtlMinutes", TTL_MS / 60000)
            if (oldestFetch != Long.MAX_VALUE) put("cachedAt", oldestFetch)
        }
    }
}
