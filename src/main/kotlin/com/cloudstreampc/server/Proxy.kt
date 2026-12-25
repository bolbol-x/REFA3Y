package com.cloudstreampc.server

import com.cloudstreampc.model.Link
import com.cloudstreampc.media.MediaCache
import com.cloudstreampc.model.RawLink
import com.cloudstreampc.net.BROWSER_UA
import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.net.URI

object Proxy {
    private val log = LoggerFactory.getLogger("proxy")

    private fun pathOf(url: String) = url.substringBefore('#').substringBefore('?').lowercase()
    /** The path as the host wrote it (saved file names keep their capitals). */
    private fun rawPathOf(url: String) = url.substringBefore('#').substringBefore('?')
    fun isHls(url: String) = pathOf(url).endsWith(".m3u8")

    fun encodeHeaders(h: Map<String, String>): String =
        Utils.b64Enc(buildJsonObject { h.forEach { (k, v) -> put(k, v) } }.toString())

    fun decodeHeaders(h: String?): Map<String, String> {
        if (h.isNullOrBlank()) return emptyMap()
        return runCatching {
            (Utils.json.parseToJsonElement(Utils.b64Dec(h)) as JsonObject).mapValues { it.value.jsonPrimitive.content }
        }.getOrDefault(emptyMap())
    }

    /** Relative proxy URL - works from any device that opened the UI. */
    fun proxyUrl(url: String, headersB64: String): String =
        "/api/proxy?url=${Utils.urlEnc(url)}" + (if (headersB64.isNotEmpty()) "&h=$headersB64" else "")

    /** Wrap when: it carries headers, OR is m3u8, OR "proxy all" is on, OR the extension asked for it (proxy:true). Otherwise direct. */
    fun wrap(l: RawLink, proxyAll: Boolean): Link {
        val hls = isHls(l.url) || l.hls
        val type = when {
            hls -> "hls"
            pathOf(l.url).endsWith(".mpd") -> "dash"
            else -> "video"
        }
        val needs = l.headers.isNotEmpty() || hls || proxyAll || l.proxy || (type == "video" && MediaCache.enabled)   // the cache can only see what goes through this PC
        return Link(
            url = if (needs) proxyUrl(l.url, if (l.headers.isEmpty()) "" else encodeHeaders(l.headers)) else l.url,
            direct = l.url, quality = l.quality, name = l.name, type = type, proxied = needs, headers = l.headers
        )
    }

    private val passResponseHeaders = listOf(HttpHeaders.AcceptRanges, HttpHeaders.ContentRange, HttpHeaders.ETag, HttpHeaders.LastModified)

    /** Rewrite every segment line and every URI="..." attribute so the whole HLS chain goes through the proxy. */
    fun rewriteM3u8(text: String, baseUrl: String, headersB64: String): String {
        fun wrapAbs(u: String): String {
            val abs = runCatching { URI(baseUrl).resolve(u.trim()).toString() }.getOrDefault(u.trim())
            return if (abs.startsWith("http://") || abs.startsWith("https://")) proxyUrl(abs, headersB64) else u
        }
        val uriAttr = Regex("""URI="([^"]*)"""")
        var lastTag = ""
        return text.lines().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> { if (line.startsWith("#EXTINF") || line.startsWith("#EXT-X-STREAM-INF")) lastTag = line.substringBefore(':'); if (line.contains("URI=\"")) uriAttr.replace(line) { m -> "URI=\"" + wrapAbs(m.groupValues[1]) + "\"" } else line }
                else -> wrapAbs(line).let { w -> if (lastTag == "#EXTINF" && w.startsWith("/api/proxy")) "$w&seg=1" else w }
            }
        }
    }

    /** Some hosts hide MPEG-TS segments behind a fake PNG/GIF/JPEG header (so CDNs treat them as images). Cut it off. */
    private fun stripDisguise(b: ByteArray): ByteArray {
        if (b.size > 400 && b[0] == 0x47.toByte() && b[188] == 0x47.toByte()) return b
        val lim = minOf(b.size - 376, 4096)
        for (i in 0 until lim) if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) return b.copyOfRange(i, b.size)
        return b
    }

    private fun isLocalHost(u: String): Boolean = runCatching {
        val h = URI(u).host?.lowercase() ?: return@runCatching false
        h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "[::1]" || h == ServerInfo.ip
    }.getOrDefault(false)

    /** Every proxied request is registered, so the control panel can show who is streaming and stop it. */
    suspend fun handle(call: ApplicationCall) {
        val tok = Admin.streamOpen(call, kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job], call.request.queryParameters["url"]?.substringAfter("://")?.substringBefore('/').orEmpty())
        try { handleInner(call) } finally { Admin.streamClose(tok) }
    }

    private suspend fun handleInner(call: ApplicationCall) {
        val url = call.request.queryParameters["url"]
        if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            call.respondText("""{"ok":false,"error":"missing or invalid url"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return
        }
        val hParam = call.request.queryParameters["h"].orEmpty()
        val custom = decodeHeaders(hParam)
        val range = call.request.headers[HttpHeaders.Range]
        val t0 = System.currentTimeMillis()
        try {
            Net.streamClient.prepareGet(Utils.safeUrl(url)) {
                custom.forEach { (k, v) -> if (!k.equals("host", true) && !k.equals("range", true)) header(k, v) }
                if (custom.keys.none { it.equals("user-agent", true) }) header(HttpHeaders.UserAgent, BROWSER_UA)
                if (range != null) header(HttpHeaders.Range, range)
            }.execute { resp ->
                log.info("proxy ${resp.status.value} ${pathOf(url).takeLast(60)} (${resp.contentType() ?: "?"}, ${resp.contentLength() ?: -1} bytes, first byte after ${System.currentTimeMillis() - t0} ms, range=${range ?: "-"})")
                val ct = resp.contentType()
                val finalUrl = resp.request.url.toString()
                val playlist = isHls(url) || isHls(finalUrl) ||
                    (ct?.contentSubtype?.lowercase()?.let { it.contains("mpegurl") } == true)
                if (playlist && resp.status.isSuccess()) {
                    val text = resp.bodyAsText()
                    MediaCache.hlsTouch()
                    call.request.queryParameters["cn"]?.let { MediaCache.hlsSeen(it, url, hParam) }   // streamed video from a title page: save a copy once you stop watching
                    call.response.header(HttpHeaders.CacheControl, "no-cache")
                    call.respondText(rewriteM3u8(text, finalUrl, hParam), ContentType.parse("application/vnd.apple.mpegurl"), resp.status)
                    return@execute
                }
                passResponseHeaders.forEach { n -> resp.headers[n]?.let { call.response.header(n, it) } }
                if (resp.headers[HttpHeaders.AcceptRanges] == null && resp.status.isSuccess()) call.response.header(HttpHeaders.AcceptRanges, "bytes")
                val len = resp.contentLength()
                val fixedCt = if (ct == null || ct.match(ContentType.Application.OctetStream) || ct.match(ContentType.Text.Plain)) {
                    when (pathOf(finalUrl).substringAfterLast('.', "")) {
                        "mp4", "m4v" -> ContentType.parse("video/mp4")
                        "webm" -> ContentType.parse("video/webm")
                        "mkv" -> ContentType.parse("video/x-matroska")
                        "ts" -> ContentType.parse("video/mp2t")
                        else -> ct ?: ContentType.Application.OctetStream
                    }
                } else ct

                if (call.request.queryParameters["seg"] == "1" && resp.status.isSuccess()) {   // an HLS segment: undo any fake image header, but stream the rest at once
                    MediaCache.hlsTouch()
                    val ch = resp.bodyAsChannel()
                    val head = ByteArray(4096); var n = 0
                    while (n < 800) { val r = ch.readAvailable(head, n, head.size - n); if (r < 0) break; n += r }
                    val first = head.copyOf(n)
                    val skip = n - stripDisguise(first).size
                    call.response.header(HttpHeaders.CacheControl, "max-age=3600")
                    call.respondBytesWriter(ContentType.parse("video/mp2t"), resp.status) {
                        writeFully(first, skip, n - skip)
                        ch.copyTo(this)
                    }
                    return@execute
                }
                // ---- disk cache: serve a copy we already have, or keep a copy of what streams now
                var entry: MediaCache.Entry? = null
                var start = 0L
                if (resp.status.value == 200 || resp.status.value == 206) {
                    val cr = resp.headers[HttpHeaders.ContentRange]?.let { Regex("""bytes (\d+)-\d+/(\d+)""").find(it) }
                    val total = if (resp.status.value == 206) cr?.groupValues?.get(2)?.toLongOrNull() else len
                    start = if (resp.status.value == 206) (cr?.groupValues?.get(1)?.toLongOrNull() ?: -1L) else 0L
                    val isVideo = fixedCt.contentType == "video" || pathOf(finalUrl).substringAfterLast('.', "") in setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts")
                    if (total != null && start >= 0 && isVideo && !isLocalHost(finalUrl)) {
                        val nm = runCatching { java.net.URLDecoder.decode(rawPathOf(finalUrl).substringAfterLast('/'), "UTF-8") }.getOrDefault(rawPathOf(finalUrl).substringAfterLast('/'))
                        entry = runCatching { MediaCache.begin(nm, total, fixedCt.toString(), call.request.queryParameters["cn"]) }.getOrNull()
                    }
                }
                val e = entry
                if (e != null && runCatching { MediaCache.serve(call, e) }.getOrDefault(false)) return@execute
                val tee = e != null && !e.complete && start == e.written && e.writer.compareAndSet(false, true)
                val isVideoBody = fixedCt.contentType == "video" || e != null
                if (isVideoBody) MediaCache.busy.incrementAndGet()
                try {
                    call.respondBytesWriter(fixedCt, resp.status, len) {
                        if (!tee || e == null) resp.bodyAsChannel().copyTo(this)
                        else {
                            try {
                                java.io.RandomAccessFile(MediaCache.partFile(e), "rw").use { raf ->
                                    raf.seek(e.written)
                                    val ch = resp.bodyAsChannel(); val buf = ByteArray(64 * 1024)
                                    while (true) {
                                        val n = ch.readAvailable(buf, 0, buf.size)
                                        if (n < 0) break; if (n == 0) continue
                                        raf.write(buf, 0, n); e.written += n   // the disk copy is written first, so it never lags behind what the player got
                                        writeFully(buf, 0, n)
                                    }
                                }
                            } finally { e.writer.set(false); MediaCache.after(e, custom, url) }
                        }
                    }
                } finally { if (isVideoBody) MediaCache.busy.decrementAndGet(); if (e != null && !tee) MediaCache.after(e, custom, url) }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException || t is ChannelWriteException || t.cause is ChannelWriteException) return // client went away (seek/close)
            if (!call.response.isCommitted && MediaCache.enabled) {   // host unreachable or link expired: a saved copy of the same file still plays
                val nm = runCatching { java.net.URLDecoder.decode(rawPathOf(url).substringAfterLast('/'), "UTF-8") }.getOrDefault("")
                val c = if (nm.isNotBlank()) MediaCache.byName(nm) else null
                if (c != null && runCatching { MediaCache.serve(call, c) }.getOrDefault(false)) { log.info("proxy served saved copy of $nm (host unreachable)"); return }
            }
            log.warn("proxy error for $url: ${Utils.friendly(t)}")
            if (!call.response.isCommitted) {
                call.respondText(buildJsonObject { put("ok", false); put("error", "Upstream error: " + Utils.friendly(t)) }.toString(),
                    ContentType.Application.Json, HttpStatusCode.BadGateway)
            }
        }
    }
}
