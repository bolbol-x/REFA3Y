package com.cloudstreampc.ext

import com.cloudstreampc.db.ExtRow
import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock

/**
 * One extension = one QuickJS engine (own thread) + one HtmlBridge.
 * Calls into the same extension are serialised; each call has a hard wall-clock timeout.
 */
private val multiPool = java.util.concurrent.Executors.newFixedThreadPool(8) { r -> Thread(r, "http-multi").apply { isDaemon = true } }

/** What ExtensionManager needs from an extension, whether it is JavaScript or an Android plugin run through the DEX bridge. */
interface PluginRuntime {
    val broken: Boolean
    fun call(method: String, args: JsonObject, timeoutMs: Long): JsonElement
    fun close()
}

class ExtensionRuntime(val ext: ExtRow, source: String) : PluginRuntime {
    private val log = LoggerFactory.getLogger("ext." + ext.internalName.take(30))
    private val engine = JsEngine(ext.internalName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(30))
    private val html = HtmlBridge()
    private val lock = ReentrantLock()
    var meta: JsonObject? = null
        private set

    override val broken: Boolean get() = engine.broken

    init {
        try { setup(source) } catch (t: Throwable) { engine.close(); throw t }
    }

    private fun setup(source: String) {
        fun doHttp(url: String, optsJson: String?): String =
            try {
                val o = Utils.json.parseToJsonElement(optsJson ?: "{}").jsonObject
                val headers = (o["headers"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap()
                val tmo = (o["timeout"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: 30_000L
                val r = Net.httpSync(
                    url, o["method"]?.jsonPrimitive?.contentOrNull ?: "GET", headers,
                    (o["body"] as? JsonPrimitive)?.contentOrNull, tmo.coerceAtMost(60_000),
                    (o["redirect"] as? JsonPrimitive)?.booleanOrNull ?: true
                )
                buildJsonObject {
                    put("code", r.code); put("url", r.url); put("body", r.body)
                    put("headers", buildJsonObject { r.headers.forEach { (k, v) -> put(k, v) } })
                }.toString()
            } catch (t: Throwable) {
                buildJsonObject { put("error", Utils.friendly(t)) }.toString()
            }
        engine.bridge("__httpSync") { a -> doHttp(a[0].orEmpty(), a[1]) }
        // Several GETs at once (a JSON array of URLs in, a JSON array of results out). Used to load home rows in parallel.
        engine.bridge("__httpMulti") { a ->
            val urls = Utils.json.parseToJsonElement(a[0] ?: "[]").jsonArray.map { it.jsonPrimitive.content }.take(12)
            val futures = urls.map { u -> java.util.concurrent.CompletableFuture.supplyAsync({ doHttp(u, a[1]) }, multiPool) }
            buildJsonArray { futures.forEach { f -> add(Utils.json.parseToJsonElement(runCatching { f.get(70, TimeUnit.SECONDS) }.getOrDefault("""{"error":"timed out"}"""))) } }.toString()
        }
        engine.bridge("__htmlParse") { a -> html.parse(a[0].orEmpty(), a[1].orEmpty()) }
        engine.bridge("__htmlQuery") { a -> html.query(a[0].orEmpty(), a[1].orEmpty(), a[2] ?: "els", a[3].orEmpty()) }
        engine.bridge("__log") { a -> log.info("[js] {}", a[0]); "" }
        engine.bridge("__sleep") { a -> Thread.sleep((a[0]?.toLongOrNull() ?: 0L).coerceIn(0, 5000)); "" }

        val shim = ExtensionRuntime::class.java.getResourceAsStream("/ext/runtime.js")!!.readBytes().toString(Charsets.UTF_8)
        engine.eval("$shim\n;void 0;", 15_000, "runtime.js")
        engine.eval("$source\n;void 0;", 20_000, ext.internalName + ".js")
        val m = engine.eval("__cs_meta()", 5_000, "meta.js")
        if (m.isNullOrBlank() || m == "null") error("This file did not call cloudstream.registerExtension({...})")
        meta = Utils.json.parseToJsonElement(m).jsonObject
    }

    /** Invoke an extension method (main/search/load/links). Returns the parsed JSON the extension produced. */
    override fun call(method: String, args: JsonObject, timeoutMs: Long): JsonElement {
        if (!lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) throw TimeoutException("extension is busy with another request")
        try {
            val code = "await __cs_invoke(${Utils.jsQuote(method)}, ${Utils.jsQuote(args.toString())})"
            val out = engine.eval(code, timeoutMs, "$method.js")
            return if (out.isNullOrBlank()) JsonNull else Utils.json.parseToJsonElement(out)
        } finally { lock.unlock() }
    }

    override fun close() = engine.close()
}
