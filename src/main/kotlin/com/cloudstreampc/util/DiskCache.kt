package com.cloudstreampc.util

import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps the lists of the home page (popular, recently added, anime...) on disk, so that after a restart the home page is
 * served at once from the last copy while a fresh one is fetched in the background ("stale while revalidate").
 * Without it every start had to download ~2500 titles of "Recently added" again before the home page could fill.
 */
object DiskCache {
    private val log = LoggerFactory.getLogger("diskcache")
    class Entry(val at: Long, val items: List<JsonObject>)
    private val mem = ConcurrentHashMap<String, Entry>()
    private val file by lazy { File(Utils.dataDir, "home-cache.json") }
    private val saver = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "diskcache").apply { isDaemon = true } }
    @Volatile private var dirty = false
    @Volatile private var loaded = false
    /** An entry older than this is still shown at once, but a fresh copy is loaded in the background. */
    const val MAX_STALE_MS = 7 * 24 * 3600 * 1000L

    @Synchronized private fun load() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.isFile) return
            val root = Utils.json.parseToJsonElement(file.readText()) as? JsonObject ?: return
            val now = System.currentTimeMillis()
            for ((k, v) in root) {
                val o = v as? JsonObject ?: continue
                val at = (o["at"] as? JsonPrimitive)?.longOrNull ?: continue
                if (now - at > MAX_STALE_MS) continue
                val items = (o["items"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: continue
                mem[k] = Entry(at, items)
            }
            log.info("home cache: ${mem.size} list(s) loaded from disk")
        }.onFailure { log.warn("home cache unreadable: ${it.message}") }
    }

    fun get(key: String): Entry? { load(); return mem[key] }

    fun put(key: String, items: List<JsonObject>) {
        load(); mem[key] = Entry(System.currentTimeMillis(), items); dirty = true
        saver.schedule({ save() }, 3, TimeUnit.SECONDS)
    }

    @Synchronized private fun save() {
        if (!dirty) return
        dirty = false
        runCatching {
            val out = buildJsonObject { mem.forEach { (k, e) -> put(k, buildJsonObject { put("at", e.at); put("items", JsonArray(e.items)) }) } }
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp"); tmp.writeText(out.toString())
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { log.warn("home cache not saved: ${it.message}") }
    }
}
