package com.cloudstreampc.dex

import android.content.Context
import com.cloudstreampc.db.ExtRow
import com.cloudstreampc.ext.PluginRuntime
import com.cloudstreampc.util.Utils
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeoutException
import java.util.zip.ZipInputStream

/**
 * Runs an Android CloudStream plugin (.cs3) on the PC:
 *   .cs3 (zip with classes.dex + manifest.json)  --dex2jar-->  .jar  --URLClassLoader-->  BasePlugin.load()
 * The plugin runs against the real CloudStream JVM library (MainAPI, extractors, NiceHttp...), and its MainAPI is adapted
 * to the same JSON shapes the JavaScript extensions use, so the rest of the app does not care which kind it is.
 *
 * Limits: plugins that need the Android framework (WebView, Context services, resources) fail with a per-plugin error.
 */
class DexRuntime(val ext: ExtRow, cs3: ByteArray) : PluginRuntime {
    private val log = LoggerFactory.getLogger("dex:${ext.name}")

    @Volatile override var broken = false
        private set

    private val loader: ClassLoader
    private val plugin: BasePlugin
    private val api: MainAPI
    private val allApis: List<MainAPI>

    init {
        DexMirrors.install()
        val key = Utils.sha256("v2-" + cs3.size.toString() + Utils.sha256(String(cs3, Charsets.ISO_8859_1))).take(20)
        val className = manifestClass(cs3) ?: throw IllegalStateException("manifest.json has no pluginClassName")
        loader = DexLoader.open(cs3, key, DexRuntime::class.java.classLoader)
        try {
            val cls = Class.forName(className, true, loader)
            plugin = cls.getDeclaredConstructor().newInstance() as BasePlugin
        } catch (t: Throwable) {
            runCatching { (loader as? java.io.Closeable)?.close() }
            throw IllegalStateException("Could not start plugin class $className: ${describe(t)}")
        }
        runCatching { NewPipeSupport.ensureInit() }
        plugin.filename = "cspc-$key"
        try {
            synchronized(loadLock) {
                CloudStreamApp.context = hostContext
                if (plugin is Plugin) plugin.load(hostContext) else plugin.load()
            }
        } catch (t: Throwable) {
            runCatching { (loader as? java.io.Closeable)?.close() }
            throw IllegalStateException("Plugin load() failed: ${describe(t)}")
        }
        allApis = synchronized(loadLock) { APIHolder.allProviders.filter { it.sourcePlugin == plugin.filename } }
        if (allApis.isEmpty()) {
            runCatching { (loader as? java.io.Closeable)?.close() }
            throw IllegalStateException("Plugin registered no provider")
        }
        api = allApis.firstOrNull { it.name.equals(ext.name, true) } ?: allApis.first()
        log.info("Loaded ${ext.name}: ${allApis.joinToString { it.name }}")
    }

    // ---- calls ---------------------------------------------------------------------------------------------------------

    override fun call(method: String, args: JsonObject, timeoutMs: Long): JsonElement {
        // Runs on its own daemon thread so a plugin that blocks (and ignores coroutine cancellation) can never hang the server.
        val task = pool.submit<JsonElement> {
            runBlocking(Dispatchers.IO) {
                withTimeout(timeoutMs) {
                    when (method) {
                        "main", "getMainPage", "mainPage" -> mainPage()
                        "search" -> search(args.str("query") ?: args.str("q") ?: "", args.int("page") ?: 1)
                        "load" -> load(args.str("url") ?: error("url missing"))
                        "links", "loadLinks" -> loadLinks(args.str("data") ?: args.str("url") ?: error("data missing"))
                        else -> error("Unknown method $method")
                    }
                }
            }
        }
        return try {
            task.get(timeoutMs + 3_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (t: java.util.concurrent.TimeoutException) {
            task.cancel(true)
            throw TimeoutException("plugin call timed out after ${timeoutMs / 1000}s")
        } catch (t: java.util.concurrent.ExecutionException) {
            val c = t.cause ?: t
            if (c is TimeoutCancellationException) throw TimeoutException("plugin call timed out after ${timeoutMs / 1000}s")
            throw IllegalStateException(describe(c))
        } catch (t: Throwable) {
            throw IllegalStateException(describe(t))
        }
    }

    private suspend fun mainPage(): JsonElement {
        if (!api.hasMainPage || api.mainPage.isEmpty()) return JsonArray(emptyList())
        val pages = api.mainPage.take(8)
        val errors = java.util.Collections.synchronizedList(ArrayList<String>())
        val results = coroutineScope {
            pages.map { p ->
                async {
                    runCatching { api.getMainPage(1, MainPageRequest(p.name, p.data, p.horizontalImages)) }
                        .onFailure { errors += describe(it); log.warn("main page '${p.name}': ${describe(it)}") }.getOrNull()
                }
            }.awaitAll()
        }
        val sections = results.filterNotNull().flatMap { it.items }.filter { it.list.isNotEmpty() }
        if (sections.isEmpty()) error(
            if (errors.isNotEmpty()) "home page failed: ${errors.first()}"
            else "the site returned no home sections (it may be down, changed, or protected by Cloudflare/WebView, which a PC cannot solve)")
        return buildJsonArray {
            sections.forEach { s -> add(buildJsonObject { put("title", s.name); put("items", items(s.list)) }) }
        }
    }

    private suspend fun search(q: String, page: Int): JsonElement {
        val list: List<SearchResponse> = try {
            api.search(q, page)?.items
        } catch (e: NotImplementedError) { null } ?: (try { api.search(q) } catch (e: NotImplementedError) { null }
            ?: try { api.quickSearch(q) } catch (e: NotImplementedError) { null } ?: emptyList())
        return items(list)
    }

    private fun items(list: List<SearchResponse>) = buildJsonArray {
        list.forEach { r ->
            add(buildJsonObject {
                put("name", r.name); put("url", r.url); put("type", typeOf(r.type)); put("poster", r.posterUrl ?: "")
                (r as? MovieSearchResponse)?.year?.let { put("year", it) }
                (r as? TvSeriesSearchResponse)?.year?.let { put("year", it) }
                (r as? AnimeSearchResponse)?.year?.let { put("year", it) }
                put("lang", api.lang ?: "")
            })
        }
    }

    private fun typeOf(t: TvType?) = when (t) {
        null -> "movie"
        TvType.TvSeries, TvType.AsianDrama, TvType.Cartoon -> "tv"
        TvType.Anime, TvType.OVA -> "anime"
        TvType.Movie, TvType.AnimeMovie -> "movie"
        else -> t.name.lowercase()
    }

    private suspend fun load(url: String): JsonElement {
        val r = api.load(url) ?: error("plugin returned nothing for this item")
        val episodes: List<Episode> = when (r) {
            is TvSeriesLoadResponse -> r.episodes
            is AnimeLoadResponse -> (r.episodes[DubStatus.Subbed] ?: r.episodes[DubStatus.None] ?: r.episodes.values.firstOrNull() ?: emptyList())
            is MovieLoadResponse -> listOf(with(api) { newEpisode(r.dataUrl, { this.name = r.name }, false) })
            is LiveStreamLoadResponse -> listOf(with(api) { newEpisode(r.dataUrl, { this.name = r.name }, false) })
            is TorrentLoadResponse -> error("torrent/magnet items cannot be played in a browser")
            else -> error("unsupported content type ${r::class.simpleName}")
        }
        return buildJsonObject {
            put("title", r.name); put("description", plain(r.plot)); put("poster", r.posterUrl ?: "")
            r.year?.takeIf { it > 0 }?.let { put("year", it) }; put("type", typeOf(r.type))
            put("episodes", buildJsonArray {
                episodes.forEachIndexed { i, e ->
                    add(buildJsonObject {
                        val label = buildString {
                            if (e.season != null && e.episode != null) append("S${e.season} E${e.episode}")
                            else if (e.episode != null) append("Episode ${e.episode}")
                            if (!e.name.isNullOrBlank()) { if (isNotEmpty()) append(" · "); append(e.name) }
                        }.ifBlank { r.name }
                        put("name", label); put("data", e.data); put("episode", e.episode ?: (i + 1))
                        e.season?.let { put("season", it) }
                    })
                }
            })
        }
    }

    private suspend fun loadLinks(data: String): JsonElement {
        val links = java.util.Collections.synchronizedList(ArrayList<ExtractorLink>())
        val subs = java.util.Collections.synchronizedList(ArrayList<SubtitleFile>())
        api.loadLinks(data, false, { s -> subs.add(s) }, { l -> links.add(l) })
        if (links.isEmpty() && Regex("(youtube\\.com/watch|youtu\\.be/)").containsMatchIn(data)) {
            // YouTube plugins hand the work to an extractor that can come back empty; NewPipe (already bundled) does it directly.
            val yt = runCatching { NewPipeSupport.youtubeLinks(data) }.onFailure { log.warn("youtube fallback: ${describe(it)}") }.getOrDefault(emptyList())
            return buildJsonArray {
                yt.forEach { (u, h, hls) ->
                    add(buildJsonObject {
                        put("url", u); put("quality", h); put("name", "YouTube"); put("hls", hls); put("proxy", true)
                        put("headers", buildJsonObject { })
                    })
                }
            }.also { if (it.isEmpty()) error("no playable links found (YouTube may be blocking this connection)") }
        }
        if (links.isEmpty()) error(noLinksMessage())
        val linkArr = buildJsonArray {
            links.distinctBy { it.url }.forEach { l ->
                val hdr = LinkedHashMap<String, String>(l.headers)
                if (l.referer.isNotBlank() && hdr.keys.none { it.equals("referer", true) }) hdr["Referer"] = l.referer
                add(buildJsonObject {
                    put("url", l.url)
                    put("quality", if (l.quality > 0) l.quality else 0)
                    put("name", listOf(l.source, l.name).filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { ext.name })
                    put("hls", l.type == ExtractorLinkType.M3U8)
                    put("proxy", true)
                    put("headers", buildJsonObject { hdr.forEach { (k, v) -> put(k, v) } })
                })
            }
        }
        // captions the plugin found next to the links (shown in the player's caption menu)
        val subArr = buildJsonArray {
            subs.distinctBy { it.url }.filter { it.url.startsWith("http") }.forEach { s ->
                add(buildJsonObject { put("lang", s.lang); put("url", s.url) })
            }
        }
        return buildJsonObject { put("links", linkArr); put("subtitles", subArr) }
    }

    private fun noLinksMessage(): String {
        val n = ext.internalName.lowercase()
        val why = when {
            n in setOf("superstream", "showbox") -> "needs a FebBox token that only the Android app can set"
            n in setOf("sorastream", "streamplay") -> "most of its source websites are gone"
            else -> "nothing found for this title"
        }
        return "No links: $why. New cinema releases are rarely available yet. Try FourKHDHub or UHDmoviesProvider (phisher98 repo)."
    }

    override fun close() {
        runCatching { plugin.beforeUnload() }
        synchronized(loadLock) { APIHolder.allProviders.removeAll(allApis.toSet()) }
        runCatching { (loader as? java.io.Closeable)?.close() }
    }

    // ---- helpers -------------------------------------------------------------------------------------------------------

    private fun plain(html: String?): String = if (html.isNullOrBlank()) "" else runCatching { org.jsoup.Jsoup.parse(html).text() }.getOrDefault(html)

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull

    companion object {
        private val loadLock = Any()
        private val hostContext: Context by lazy { DexLoader.hostContext() }
        private val pool = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "dex-call").apply { isDaemon = true } }

        /** Android-only classes that a plugin touched: the most useful hint to give the user. */
        fun describe(t: Throwable): String {
            var c: Throwable = t
            while (c.cause != null && c.cause !== c && (c is java.lang.reflect.InvocationTargetException || c is java.util.concurrent.ExecutionException)) c = c.cause!!
            return when (c) {
                is NoClassDefFoundError, is ClassNotFoundException ->
                    "needs Android-only code that is not available on a PC (${c.message?.replace('/', '.')})"
                is NotImplementedError -> "plugin does not implement this feature"
                else -> Utils.friendly(c)
            }
        }

        private fun manifestClass(cs3: ByteArray): String? {
            ZipInputStream(cs3.inputStream()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: return null
                    if (e.name == "manifest.json") {
                        val o = Utils.json.parseToJsonElement(String(z.readBytes())) as? JsonObject ?: return null
                        return (o["pluginClassName"] as? JsonPrimitive)?.contentOrNull
                    }
                }
            }
        }
    }
}

/** Gives the CloudStream library's shared HTTP client the same "this domain moved" fallback as `Net.httpSync` (e.g. Akwam's old ak.sv). */
object DexMirrors {
    @Volatile private var done = false
    @Synchronized fun install() {
        if (done) return; done = true
        runCatching {
            val a = com.lagradost.cloudstream3.app
            fun rewrite(req: okhttp3.Request, to: String): okhttp3.Request {
                val from = req.url.host
                val b = req.newBuilder().url(req.url.newBuilder().host(to).build())
                for (h in listOf("Referer", "Origin", "Host")) req.header(h)?.let { b.header(h, it.replace(from, to)) }
                return b.build()
            }
            a.baseClient = a.baseClient.newBuilder().addInterceptor(okhttp3.Interceptor { chain ->
                val req = chain.request(); val host = req.url.host
                val known = com.cloudstreampc.net.Net.aliasFor(host)
                if (known != null) return@Interceptor chain.proceed(rewrite(req, known))
                val mirrors = com.cloudstreampc.net.Net.mirrorsFor(host) ?: return@Interceptor chain.proceed(req)
                try { chain.proceed(req) } catch (t: java.io.IOException) {
                    if (!com.cloudstreampc.net.Net.isDnsFailure(t)) throw t
                    var last: java.io.IOException = t
                    for (m in mirrors) {
                        try { val r = chain.proceed(rewrite(req, m)); com.cloudstreampc.net.Net.rememberAlias(host, m); return@Interceptor r } catch (e: java.io.IOException) { last = e }
                    }
                    throw last
                }
            }).build()
        }
    }
}
