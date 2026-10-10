package com.cloudstreampc.server

import com.cloudstreampc.model.Link
import com.cloudstreampc.model.RawLink
import com.cloudstreampc.net.BROWSER_UA
import com.cloudstreampc.net.Net
import com.cloudstreampc.util.Utils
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

    /** Wrap when: it carries headers, OR is m3u8, OR "proxy all" is on. Otherwise return the direct URL. */
    fun wrap(l: RawLink, proxyAll: Boolean): Link {
        val hls = isHls(l.url)
        val needs = l.headers.isNotEmpty() || hls || proxyAll
        val type = when {
            hls -> "hls"
            pathOf(l.url).endsWith(".mpd") -> "dash"
            else -> "video"
        }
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
        return text.lines().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> if (line.contains("URI=\"")) uriAttr.replace(line) { m -> "URI=\"" + wrapAbs(m.groupValues[1]) + "\"" } else line
                else -> wrapAbs(line)
            }
        }
    }

    suspend fun handle(call: ApplicationCall) {
        val url = call.request.queryParameters["url"]
        if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            call.respondText("""{"ok":false,"error":"missing or invalid url"}""", ContentType.Application.Json, HttpStatusCode.BadRequest); return
        }
        val hParam = call.request.queryParameters["h"].orEmpty()
        val custom = decodeHeaders(hParam)
        val range = call.request.headers[HttpHeaders.Range]
        try {
            Net.streamClient.prepareGet(url) {
                custom.forEach { (k, v) -> if (!k.equals("host", true) && !k.equals("range", true)) header(k, v) }
                if (custom.keys.none { it.equals("user-agent", true) }) header(HttpHeaders.UserAgent, BROWSER_UA)
                if (range != null) header(HttpHeaders.Range, range)
            }.execute { resp ->
                val ct = resp.contentType()
                val finalUrl = resp.request.url.toString()
                val playlist = isHls(url) || isHls(finalUrl) ||
                    (ct?.contentSubtype?.lowercase()?.let { it.contains("mpegurl") } == true)
                if (playlist && resp.status.isSuccess()) {
                    val text = resp.bodyAsText()
                    call.response.header(HttpHeaders.CacheControl, "no-cache")
                    call.respondText(rewriteM3u8(text, finalUrl, hParam), ContentType.parse("application/vnd.apple.mpegurl"), resp.status)
                    return@execute
                }
                passResponseHeaders.forEach { n -> resp.headers[n]?.let { call.response.header(n, it) } }
                if (resp.headers[HttpHeaders.AcceptRanges] == null && resp.status.isSuccess()) call.response.header(HttpHeaders.AcceptRanges, "bytes")
                val len = resp.contentLength()
                call.respondBytesWriter(ct ?: ContentType.Application.OctetStream, resp.status, len) {
                    resp.bodyAsChannel().copyTo(this)
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException || t is ChannelWriteException || t.cause is ChannelWriteException) return // client went away (seek/close)
            log.warn("proxy error for $url: ${Utils.friendly(t)}")
            if (!call.response.isCommitted) {
                call.respondText(buildJsonObject { put("ok", false); put("error", "Upstream error: " + Utils.friendly(t)) }.toString(),
                    ContentType.Application.Json, HttpStatusCode.BadGateway)
            }
        }
    }
}
